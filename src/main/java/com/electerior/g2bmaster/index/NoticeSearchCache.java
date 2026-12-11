package com.electerior.g2bmaster.index;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Exact aggregates are computed once per condition, outside the page request. */
@Component
public class NoticeSearchCache implements AutoCloseable {

	private static final int MAX_ENTRIES = 256;
	private final ConcurrentHashMap<Object, Task> tasks = new ConcurrentHashMap<>();
	private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
			new LinkedBlockingQueue<>(32), runnable -> {
				Thread thread = new Thread(runnable, "notice-search-stats");
				thread.setDaemon(true);
				return thread;
			});

	private static final class Task {
		final CompletableFuture<Object> result = new CompletableFuture<>();
		volatile long completedAt;
		volatile boolean changedWhileRunning;
	}

	public Object peek(Object key, Duration ttl) {
		Task task = tasks.get(key);
		if (task == null || !task.result.isDone()) return null;
		long lifetime = task.changedWhileRunning ? Math.min(ttl.toMillis(), 5_000) : ttl.toMillis();
		if (System.currentTimeMillis() - task.completedAt >= lifetime) {
			tasks.remove(key, task);
			return null;
		}
		try {
			return task.result.join();
		} catch (java.util.concurrent.CompletionException failed) {
			tasks.remove(key, task);
			throw failed;
		}
	}

	public Object load(Object key, Duration ttl, Supplier<?> supplier) {
		Object cached = peek(key, ttl);
		if (cached != null) return cached;
		if (tasks.size() >= MAX_ENTRIES) {
			tasks.entrySet().stream().filter(entry -> entry.getValue().result.isDone())
					.limit(MAX_ENTRIES / 4).forEach(entry -> tasks.remove(entry.getKey(), entry.getValue()));
		}
		Task fresh = new Task();
		if (tasks.putIfAbsent(key, fresh) != null) return null;
		try {
			executor.execute(() -> {
				try {
					Object value = supplier.get();
					fresh.completedAt = System.currentTimeMillis();
					fresh.result.complete(value);
				} catch (Throwable error) {
					fresh.completedAt = System.currentTimeMillis();
					fresh.result.completeExceptionally(error);
				}
			});
		} catch (java.util.concurrent.RejectedExecutionException busy) {
			tasks.remove(key, fresh);
		}
		return null;
	}

	@EventListener
	public void changed(DataChanged event) {
		tasks.forEach((key, task) -> {
			if (task.result.isDone()) tasks.remove(key, task);
			else task.changedWhileRunning = true;
		});
	}

	public record DataChanged() {}

	@jakarta.annotation.PreDestroy
	@Override
	public void close() {
		executor.shutdownNow();
	}
}
