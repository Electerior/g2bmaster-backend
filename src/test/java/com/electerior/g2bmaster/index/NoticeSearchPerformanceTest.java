package com.electerior.g2bmaster.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class NoticeSearchPerformanceTest {

	private static NoticeSearchRequest request(Map<String, Object> values) {
		return JsonMapper.builder().build().convertValue(values, NoticeSearchRequest.class);
	}

	@Test
	void firstPageDoesNotWaitForCountOrCoverageAndCanNavigateForward() {
		var repository = mock(BidNoticeIndexRepository.class);
		List<Map<String, Object>> rows = IntStream.range(0, 21).mapToObj(i -> Map.<String, Object>of(
				"id", "notice-" + i, "source", "G2B", "category", "사전규격", "notice_name", "GPU 구매")).toList();
		when(repository.searchWithLookahead(any(), anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(rows);
		try (var cache = new NoticeSearchCache()) {
			var service = new NoticeSearchPerformance(new BidNoticeSearchService(repository), repository, cache);
			var page = service.page(request(Map.of("q", "141")), true);
			assertThat(page.items()).hasSize(20);
			assertThat(page.totalCount()).isNull();
			assertThat(page.hasMore()).isTrue();
			verify(repository, never()).count(any());
			verify(repository, never()).attachmentCoverage();
		}
	}

	@Test
	void paginationAndSortingReuseTheSameExactCount() throws Exception {
		var repository = mock(BidNoticeIndexRepository.class);
		when(repository.count(any())).thenReturn(141);
		try (var cache = new NoticeSearchCache()) {
			var service = new NoticeSearchPerformance(new BidNoticeSearchService(repository), repository, cache);
			var first = request(Map.of("q", "GPU", "page", 1, "perPage", 20));
			service.count(first, true);
			long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			Map<String, Object> result;
			do {
				result = service.count(first, true);
				if (Boolean.FALSE.equals(result.get("pending"))) break;
				Thread.sleep(5);
			} while (System.nanoTime() < until);
			assertThat(result.get("totalCount")).isEqualTo(141);
			var next = request(Map.of("q", "GPU", "page", 2, "perPage", 50, "sort", "close", "dir", "asc"));
			assertThat(service.count(next, true).get("totalCount")).isEqualTo(141);
			verify(repository, times(1)).count(any());
		}
	}
}
