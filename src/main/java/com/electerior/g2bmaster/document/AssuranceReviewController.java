package com.electerior.g2bmaster.document;

import com.electerior.g2bmaster.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = OpenApiConfig.TAG_ATTACHMENT)
public class AssuranceReviewController {
	private final NamedParameterJdbcTemplate jdbc;

	public AssuranceReviewController(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	record FileReview(int seq, String url, boolean complete, List<AssuranceClauses.Clause> clauses) {}

	@GetMapping("/api/search/notices/{id}/assurance-review")
	@Operation(summary = "사전규격 첨부의 확약서 관련 조항 검토")
	public List<FileReview> review(@PathVariable String id) {
		// 같은 슬롯의 파일 교체·정정 중에 이전 본문이 검토 근거로 표시되지 않게 한다.
		return jdbc.query("""
				SELECT d.file_seq, d.source_url, d.body_text, d.truncated, d.needs_ocr
				  FROM bid_notice n JOIN bid_notice_document d
				    ON n.id = d.notice_id AND n.source = d.source
				 WHERE n.id = :id AND n.source = 'G2B' AND n.category = '사전규격'
				   AND d.notice_order <=> n.notice_order
				   AND n.documents_indexed_at IS NOT NULL
				   AND d.status = 'done' AND d.body_text IS NOT NULL
				   AND d.source_url = JSON_UNQUOTE(JSON_EXTRACT(n.attachment_urls,
				       CONCAT('$[', d.file_seq - 1, '].url')))
				 ORDER BY d.file_seq
				""", new MapSqlParameterSource("id", id), (rs, row) -> {
			String body = rs.getString("body_text");
			return new FileReview(rs.getInt("file_seq"), rs.getString("source_url"),
					!body.isBlank() && !rs.getBoolean("truncated") && !rs.getBoolean("needs_ocr"),
					AssuranceClauses.find(body));
		});
	}
}
