package com.electerior.g2bmaster.document;

import com.electerior.g2bmaster.attachment.AttachmentFetcher;
import com.electerior.g2bmaster.attachment.DocumentTextExtractor;
import com.electerior.g2bmaster.attachment.ParsedDocument;
import com.electerior.g2bmaster.attachment.SpecFileSelector;
import com.electerior.g2bmaster.config.G2bProperties;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 첨부 본문 추출 워커 — {@code bid_notice_document} 를 채우는 유일한 주체.
 *
 * <p><b>이 클래스가 존재하는 이유.</b> 원본 모놀리스는 사용자가 "파일 내" 검색을 누를 때마다
 * 수백 개의 PDF·HWPX 를 그 자리에서 내려받아 열었다. 사용자는 기다리고, 나라장터는 검색량에
 * 비례해 두들겨 맞았다. 여기서는 같은 일을 <b>적재 시점</b>으로 옮긴다 — 상류 호출량이
 * 검색량이 아니라 공고 발생량에만 비례하게 된다(색인 계통이 애초에 세워진 이유와 같다).
 *
 * <p><b>경계.</b> 이 워커는 나라장터 파일 서버를 두드린다. 그래서 <b>적재 계통에 둔다</b> —
 * 검색 계층에는 절대 주입하지 않는다. 검색이 상류를 치지 않는다는 규칙
 * (notice-search-index.md §3)이 무너지면 "색인에 없으면 실시간으로 받아오기" 같은 폴백이
 * 슬그머니 검색 경로로 새고, 그 순간 원본 모놀리스의 느림을 그대로 물려받는다.
 *
 * <p><b>한 회차가 하는 일.</b>
 * <ol>
 *   <li>씨뿌리기 — 첨부는 있는데 색인이 안 끝난 공고에서 슬롯대로 문서 행을 만든다</li>
 *   <li>청구 — {@code pending}/{@code failed}(3회 미만)/추출기 버전이 낡은 행을 집는다</li>
 *   <li>추출 — 받아서 뽑고 저장한다. 여기만 동시 실행한다</li>
 *   <li>마무리 — 남은 일감이 없는 공고에 {@code documents_indexed_at} 을 찍는다</li>
 * </ol>
 */
@Service
public class DocumentExtractionWorker {

	private static final Logger log = LoggerFactory.getLogger(DocumentExtractionWorker.class);

	/**
	 * 스캔본 판정 — PDF 인데 페이지당 글자가 이보다 적으면 이미지만 있는 문서로 본다.
	 * 원본 {@code lib/files.js} 의 {@code OCR_CHARS_PER_PAGE} 와 같은 값이다.
	 */
	private static final int OCR_CHARS_PER_PAGE = 20;

	private final DocumentIndexRepository repository;
	private final AttachmentFetcher fetcher;
	private final DocumentTextExtractor extractor;
	private final HwpSubprocessExtractor hwpExtractor;
	private final G2bProperties.Documents config;

	/**
	 * 겹침 방지.
	 *
	 * <p>주기 실행과 수동 백필이 같은 서비스를 부른다. 겹치면 같은 파일을 두 번 내려받아
	 * 대역폭만 태운다 — 뒤에 온 쪽이 그냥 물러난다. {@code BidNoticeSyncScheduler} 와 같은 규칙이다.
	 */
	private final AtomicBoolean running = new AtomicBoolean(false);

	public DocumentExtractionWorker(DocumentIndexRepository repository, AttachmentFetcher fetcher,
			DocumentTextExtractor extractor, HwpSubprocessExtractor hwpExtractor, G2bProperties properties) {
		this.repository = repository;
		this.fetcher = fetcher;
		this.extractor = extractor;
		this.hwpExtractor = hwpExtractor;
		this.config = properties.documents();
	}

	/** 한 회차. 이미 돌고 있으면 {@code null} 을 준다. */
	public Result runOnce() {
		if (!running.compareAndSet(false, true)) {
			log.debug("첨부 추출이 이미 돌고 있어 이번 호출은 건너뜁니다");
			return null;
		}
		try {
			return extract(seed());
		} finally {
			running.set(false);
		}
	}

	/** 첨부 목록대로 문서 행을 세운다. 상류 호출이 없는 순수 DB 작업이다. */
	private int seed() {
		List<DocumentIndexRepository.PendingNotice> notices =
				repository.findNoticesNeedingSeed(config.seedBatch());
		int seeded = 0;
		for (DocumentIndexRepository.PendingNotice notice : notices) {
			try {
				seeded += repository.seed(notice);
			} catch (RuntimeException e) {
				// 한 공고의 첨부 JSON 이 이상해도 회차 전체를 죽이지 않는다.
				log.warn("첨부 슬롯 생성 실패 — {}/{}: {}", notice.source(), notice.id(), e.toString());
			}
		}
		return seeded;
	}

	private Result extract(int seeded) {
		// 청구도 씨뿌리기와 같은 순서(최신 공고 먼저)로 집는다. 두 단계가 순서를 달리 보면
		// 씨는 최신부터 뿌리면서 내려받기는 가장 오래된 것부터 하게 된다.
		List<DocumentJob> jobs = repository.claim(config.batchSize(), ExtractorVersion.CURRENT);
		if (jobs.isEmpty()) {
			return new Result(seeded, 0, 0, 0);
		}

		AtomicInteger done = new AtomicInteger();
		AtomicInteger failed = new AtomicInteger();
		// 회차마다 새로 만든다. 스케줄러가 드물게 도는 배경 작업이라 풀을 들고 있을 이유가 없고,
		// 들고 있으면 워커가 놀 때도 스레드가 남는다.
		try (ExecutorService pool = Executors.newFixedThreadPool(config.concurrency())) {
			List<Future<?>> futures = new ArrayList<>();
			for (DocumentJob job : jobs) {
				futures.add(pool.submit(() -> {
					if (handle(job)) {
						done.incrementAndGet();
					} else {
						failed.incrementAndGet();
					}
				}));
			}
			for (Future<?> future : futures) {
				try {
					future.get();
				} catch (Exception e) {
					Thread.currentThread().interrupt();
					log.warn("추출 작업 대기 중 중단: {}", e.toString());
					break;
				}
			}
		}

		// 이 회차에서 건드린 공고만 확인한다. 전체를 훑으면 회차마다 45,000행 스캔이 된다.
		Set<String> touched = new LinkedHashSet<>();
		int completed = 0;
		for (DocumentJob job : jobs) {
			if (touched.add(job.source() + "\0" + job.noticeId())) {
				completed += repository.markNoticeIndexedIfDone(job.noticeId(), job.source());
			}
		}
		Result result = new Result(seeded, done.get(), failed.get(), completed);
		if (result.extracted() > 0) repository.notifySearchIndexChanged();
		log.info("첨부 추출 회차 — 슬롯 {}개 생성, 성공 {}건, 실패 {}건, 공고 {}건 색인 완료",
				result.seeded(), result.extracted(), result.failed(), result.noticesCompleted());
		return result;
	}

	/** 파일 한 개. 예외는 여기서 닫는다 — 한 파일의 실패가 회차를 죽이면 안 된다. */
	private boolean handle(DocumentJob job) {
		try {
			byte[] bytes = fetcher.fetchBytes(job.sourceUrl());
			String sha256 = sha256(bytes);

			// 사전규격은 API 가 파일명을 안 줘서 매퍼가 '첨부1' 처럼 지어낸다 — 확장자가 없으니
			// 추출기가 형식을 못 고른다. 바이트로 판정해 이름을 보정한다(DocumentSniffer 주석 참고).
			String name = DocumentSniffer.resolveName(job.fileName(), bytes);
			if (name == null) {
				// 바이트가 그대로면 판정도 그대로다 — 다시 받아 볼 이유가 없다.
				repository.skipPermanent(job.id(), "형식 미지원: 확장자도 매직 넘버도 알 수 없습니다");
				return false;
			}

			// HWP 만 별도 프로세스로 보낸다 — hwplib 이 안 끝나는 파일이 있고, 같은 JVM 안에서는
			// 그것을 끊을 방법이 없다(HwpTextMain 주석 참고).
			ParsedDocument parsed;
			if (extractor.isArchive(name)) {
				parsed = fromArchive(name, bytes);
			}
			else if (name.toLowerCase().endsWith(".hwp")) {
				parsed = hwpExtractor.extract(name, bytes);
			}
			else {
				parsed = extractor.extract(name, bytes);
			}
			String text = parsed.text() == null ? "" : parsed.text();
			boolean truncated = parsed.truncated() || text.length() > DocumentIndexRepository.MAX_BODY_CHARS;
			String body = truncated
					? text.substring(0, Math.min(text.length(), DocumentIndexRepository.MAX_BODY_CHARS))
					: text;

			repository.complete(job, new DocumentIndexRepository.ExtractionResult(
					sha256, bytes.length, body, text.length(), truncated,
					needsOcr(parsed), SpecFileSelector.isSpecFile(job.fileName())));
			return true;
		} catch (DocumentTextExtractor.UnsupportedDocumentException e) {
			// 이미지·한글 아닌 포맷 등. 재시도해도 같은 결과이므로 조용히 닫는다.
			repository.skipPermanent(job.id(), "형식 미지원: " + e.getMessage());
			return false;
		} catch (DocumentTextExtractor.DocumentParseException e) {
			// **파싱 실패는 결정적이다.** 같은 바이트를 같은 파서에 넣으면 같은 자리에서 깨지므로,
			// 재시도는 결과가 뻔한 실패에 파일을 두 번 더 내려받는 일일 뿐이다. 파서를 고치면
			// 추출기 버전이 달라져 청구가 다시 집어 간다(skipPermanent 주석).
			log.debug("첨부 파싱 실패 — {}/{} #{}: {}", job.source(), job.noticeId(), job.fileSeq(), e.getMessage());
			repository.skipPermanent(job.id(), e.getMessage());
			return false;
		} catch (RuntimeException e) {
			// 여기 오는 것은 대개 상류 사정(다운로드 실패·타임아웃)이다 — 그것은 다시 해 볼 값이 있다.
			log.debug("첨부 추출 실패 — {}/{} #{}: {}", job.source(), job.noticeId(), job.fileSeq(), e.toString());
			repository.fail(job.id(), e.toString());
			return false;
		}
	}

	/**
	 * zip 첨부 하나를 문서 하나로 접는다.
	 *
	 * <p>나라장터는 규격서를 도면·내역서와 묶어 zip 으로 올리는 일이 흔하다. 검색 관점에서는
	 * <b>그 묶음 전체가 이 슬롯의 내용</b>이므로 안의 문서들을 이어 붙인다. 파일명을 사이에
	 * 끼워 두면 발췌에서 어느 문서의 대목인지 읽힌다.
	 *
	 * <p>규격서 <b>선택</b>은 다른 문제다 — {@code SpecFileSelector} 가 zip 안에서 진짜
	 * 규격서를 다시 고르는 경로는 단가 분석 쪽에 그대로 남아 있고, 여기서 접는 것은
	 * 키워드 검색용 본문이다.
	 */
	private ParsedDocument fromArchive(String name, byte[] bytes) {
		// zip 안의 HWP 도 별도 프로세스로 보낸다. 최상위 .hwp 만 막아 두면 구멍이 남는다 —
		// 실측에서 백필을 20시간 멈춰 세운 파일이 바로 zip 안의 HWP 였다.
		List<ParsedDocument> inner = extractor.expandArchive(name, bytes, hwpExtractor::extract);
		StringBuilder text = new StringBuilder();
		boolean truncated = false;
		int pages = 0;
		// zip 자체를 가리키는 형식 값이 없다. 안에서 가장 먼저 나온 문서의 형식을 쓴다 —
		// needs_ocr 판정이 'PDF 인가' 를 보므로 이 값이 사실과 달라지면 안 된다.
		ParsedDocument.DocumentFormat format = ParsedDocument.DocumentFormat.HWPX;
		for (ParsedDocument document : inner) {
			if (document.isEmpty()) {
				continue;
			}
			if (text.length() == 0) {
				format = document.format();
			} else {
				text.append("\n\n");
			}
			text.append('[').append(document.filename()).append("]\n").append(document.text());
			truncated |= document.truncated();
			pages += document.pageCount();
		}
		return new ParsedDocument(name, format, text.toString(), pages, truncated);
	}

	/**
	 * 텍스트를 못 뽑았는가.
	 *
	 * <p>구멍 자체보다 구멍이 안 보이는 것이 문제다 — 이 플래그가 없으면 화면에서 "그 키워드가
	 * 없는 공고" 와 "애초에 읽지 못한 공고" 가 똑같이 보이고, 규격서가 스캔본인 공고를
	 * 사용자가 조용히 놓친다. 실측 2,078건 중 30건(1.4%)이 여기 해당했다.
	 */
	static boolean needsOcr(ParsedDocument parsed) {
		if (parsed.isEmpty()) {
			return true;
		}
		if (parsed.format() != ParsedDocument.DocumentFormat.PDF || parsed.pageCount() <= 0) {
			return false;
		}
		return parsed.length() / parsed.pageCount() < OCR_CHARS_PER_PAGE;
	}

	private static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 을 쓸 수 없습니다", e);
		}
	}

	/** 한 회차의 결과. 운영 화면과 수동 백필이 그대로 돌려준다. */
	public record Result(int seeded, int extracted, int failed, int noticesCompleted) {}
}
