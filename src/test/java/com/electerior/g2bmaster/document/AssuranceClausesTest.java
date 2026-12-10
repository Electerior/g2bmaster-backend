package com.electerior.g2bmaster.document;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AssuranceClausesTest {
	@Test
	void keepsDifferentOccurrencesAndTheExactOriginalSpelling() {
		var clauses = AssuranceClauses.find("""
				2. 입찰 참가자격
				바. 제조사 정품공급확약서를 착수계와 제출한다.
				3. 제출 서류
				나. 계약 체결 및 착수 시 (낙찰자 제출)
				2) Apple Korea 또는 공인총판 발행 정품공급확약서 및 기술지원확약서 각 1부
				Ⅲ. 평가 기준
				제조사 정품 공급 확약 및 증빙 방안
				기술지원 계획서 및 업체 보안 확약서""");
		assertThat(clauses).hasSize(3);
		assertThat(clauses.get(1).section()).contains("3. 제출 서류", "나. 계약 체결");
		assertThat(clauses.get(1).line()).isEqualTo(5);
		assertThat(clauses.get(2).quote()).isEqualTo("제조사 정품 공급 확약 및 증빙 방안");
	}

	@Test
	void preservesSoftBreaksAndConditionalLanguage() {
		var clauses = AssuranceClauses.find("기술 지원 확\n약서 또는 동등 자료 제출 가능");
		assertThat(clauses).hasSize(1);
		assertThat(clauses.getFirst().quote()).contains("또는 동등 자료");
	}
}
