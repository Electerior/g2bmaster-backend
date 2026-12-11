package com.electerior.g2bmaster.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class NoticeSearchCacheTest {

	private static final Duration TTL = Duration.ofSeconds(30);

	private static Object await(NoticeSearchCache cache, Object key) throws Exception {
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < until) {
			Object result = cache.peek(key, TTL);
			if (result != null) return result;
			Thread.sleep(5);
		}
		throw new AssertionError("aggregate did not finish");
	}

	@Test
	void pollingSharesOneCalculationAndReturnsImmediately() throws Exception {
		try (var cache = new NoticeSearchCache()) {
			var started = new CountDownLatch(1);
			var release = new CountDownLatch(1);
			var calls = new AtomicInteger();
			assertThat(cache.load("query", TTL, () -> {
				calls.incrementAndGet(); started.countDown();
				try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
				return 141;
			})).isNull();
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			for (int i = 0; i < 10; i++) assertThat(cache.load("query", TTL, () -> 0)).isNull();
			release.countDown();
			assertThat(await(cache, "query")).isEqualTo(141);
			assertThat(calls.get()).isEqualTo(1);
		}
	}

	@Test
	void dataChangesInvalidateCompletedResults() throws Exception {
		try (var cache = new NoticeSearchCache()) {
			cache.load("query", TTL, () -> 1);
			assertThat(await(cache, "query")).isEqualTo(1);
			cache.changed(new NoticeSearchCache.DataChanged());
			assertThat(cache.peek("query", TTL)).isNull();
			cache.load("query", TTL, () -> 2);
			assertThat(await(cache, "query")).isEqualTo(2);
		}
	}

	@Test
	void failedCalculationCanBeRetriedInsteadOfCachingZero() throws Exception {
		try (var cache = new NoticeSearchCache()) {
			cache.load("query", TTL, () -> { throw new IllegalStateException("DB unavailable"); });
			assertThatThrownBy(() -> await(cache, "query")).hasCauseInstanceOf(IllegalStateException.class);
			cache.load("query", TTL, () -> 9);
			assertThat(await(cache, "query")).isEqualTo(9);
		}
	}

	@Test
	void expirationDoesNotReturnAnOldAggregate() throws Exception {
		try (var cache = new NoticeSearchCache()) {
			cache.load("query", TTL, () -> 3);
			assertThat(await(cache, "query")).isEqualTo(3);
			assertThat(cache.peek("query", Duration.ZERO)).isNull();
		}
	}
}
