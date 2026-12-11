package com.electerior.g2bmaster.index;

import com.electerior.g2bmaster.common.ApiException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class NoticeSearchPerformance {

	private static final Duration TTL = Duration.ofSeconds(30);
	private final BidNoticeSearchService search;
	private final BidNoticeIndexRepository repository;
	private final NoticeSearchCache cache;

	public NoticeSearchPerformance(BidNoticeSearchService search, BidNoticeIndexRepository repository,
			NoticeSearchCache cache) {
		this.search = search;
		this.repository = repository;
		this.cache = cache;
	}

	private record Key(String operation, BidNoticeQueryBuilder.Where where,
			BidNoticeQueryBuilder.Where stageWhere, String axis) {}

	public record Page(List<Map<String, Object>> items, Integer totalCount, int pageNo, int numOfRows,
			boolean hasMore, Map<String, Object> meta) {}

	/** Fetch one extra row so next-page navigation does not need COUNT first. */
	public Page page(NoticeSearchRequest request, boolean attachments) {
		var where = search.buildWhere(request, attachments);
		String sort = BidNoticeSearchService.effectiveSortKey(request, where.fullText());
		int size = request.perPageValue();
		var rows = repository.searchWithLookahead(where, BidNoticeSearchService.orderBy(request, sort),
				size, request.offset(), "relevance".equals(sort));
		LocalDateTime now = LocalDateTime.now();
		var items = rows.stream().limit(size).map(row -> search.shape(row, now)).toList();
		Integer total = (Integer) cache.peek(new Key("count", where, null, null), TTL);
		return new Page(items, total, request.pageValue(), size, rows.size() > size,
				search.searchMeta(where, attachments, false));
	}

	public Map<String, Object> count(NoticeSearchRequest request, boolean attachments) {
		var where = search.buildWhere(request, attachments);
		Object value = cache.load(new Key("count", where, null, null), TTL, () -> repository.count(where));
		return value == null ? Map.of("pending", true) : Map.of("pending", false, "totalCount", value);
	}

	public Map<String, Object> facets(NoticeSearchRequest request, boolean attachments, String axis) {
		if (axis != null && !List.of("category", "division", "region", "state", "source").contains(axis)) {
			throw ApiException.badRequest("지원하지 않는 필터입니다.");
		}
		var where = search.buildWhere(request, attachments);
		var stageWhere = search.buildBuilder(request, attachments).withoutActiveStageScope().build();
		Object value = cache.load(new Key("facets", where, stageWhere, axis), TTL,
				() -> repository.facetBundle(where, stageWhere, axis));
		if (value == null) return Map.of("pending", true);
		@SuppressWarnings("unchecked")
		Map<String, Object> facets = (Map<String, Object>) value;
		return facets;
	}

	public Map<String, Object> status(SupplierStatus supplier) {
		Object value = cache.load("status", Duration.ofMinutes(5), supplier::get);
		if (value == null) return Map.of("pending", true);
		@SuppressWarnings("unchecked")
		Map<String, Object> result = (Map<String, Object>) value;
		return result;
	}

	@FunctionalInterface
	public interface SupplierStatus { Map<String, Object> get(); }
}
