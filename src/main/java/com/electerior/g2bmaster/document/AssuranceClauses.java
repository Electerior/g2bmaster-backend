package com.electerior.g2bmaster.document;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 첨부의 표·평가항목까지 검토 후보로 남긴다. 제출 의무 여부는 원문에서 확인한다. */
final class AssuranceClauses {
	private static final Pattern TERM = Pattern.compile(
			"(?:정\\s*품|공\\s*급|기\\s*술\\s*지\\s*원|제\\s*조\\s*사|총\\s*판)"
			+ "[\\s·ㆍ및/]*[“\"‘']?확\\s*약(?:\\s*서)?"
			+ "|(?:제조사|총판)[^\\r\\n.!?]{0,50}?확\\s*약\\s*서");
	private static final Pattern SECTION = Pattern.compile("^\\s*(?:[Ⅰ-Ⅻ]+[.]?\\s+|\\d+\\.\\s+)\\S.*");
	private static final Pattern SUBSECTION = Pattern.compile("^[가-하]\\.\\s+.{1,55}(?:제출\\)|제출 시|착수 시)$");
	private static final int CONTEXT = 220;

	record Clause(String section, int line, String quote) {}

	static List<Clause> find(String body) {
		List<Clause> results = new ArrayList<>();
		if (body == null || body.isBlank()) return results;
		String text = body.replace("\r\n", "\n").replace('\r', '\n');
		String section = "";
		String subsection = "";
		int line = 1;
		int cursor = 0;
		int previousEnd = -1;
		Matcher matches = TERM.matcher(text);
		while (matches.find()) {
			int start = text.lastIndexOf('\n', matches.start() - 1) + 1;
			int newline;
			while ((newline = text.indexOf('\n', cursor)) >= 0 && newline < start) {
				String header = text.substring(cursor, newline).strip();
				if (header.length() < 80 && SECTION.matcher(header).matches()) {
					section = header;
					subsection = "";
				} else if (SUBSECTION.matcher(header).matches()) {
					subsection = header;
				}
				cursor = newline + 1;
				line++;
			}
			int end = text.indexOf('\n', matches.end());
			if (end < 0) end = text.length();
			start = Math.max(start, matches.start() - CONTEXT);
			end = Math.min(end, matches.end() + CONTEXT);
			if (end <= previousEnd) continue;
			String location = subsection.isEmpty() ? section : section + " / " + subsection;
			results.add(new Clause(location, line, text.substring(start, end).strip()));
			previousEnd = end;
		}
		return results;
	}
}
