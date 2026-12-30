package com.team.briefing.pipeline;

import org.jsoup.Jsoup;

/**
 * Text cleaning helpers for untrusted feed content: strips HTML, decodes entities, removes
 * control/zero-width characters, collapses whitespace and truncates by Unicode code points.
 */
public final class TextSanitizer {

    public static final String SUMMARY_FALLBACK = "暂无摘要，请点击查看原文";
    public static final String EMPTY_HEADLINE = "今日暂无新资讯";

    private TextSanitizer() {
    }

    /** Converts HTML/plain text to single-line plain text without control characters. */
    public static String clean(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String plain = Jsoup.parse(raw).text();
        StringBuilder builder = new StringBuilder(plain.length());
        boolean lastSpace = false;
        for (int i = 0; i < plain.length(); ) {
            int codePoint = plain.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isISOControl(codePoint) || codePoint == 0xFEFF || codePoint == 0x200B) {
                continue;
            }
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                if (builder.length() > 0 && !lastSpace) {
                    builder.append(' ');
                    lastSpace = true;
                }
            } else {
                builder.appendCodePoint(codePoint);
                lastSpace = false;
            }
        }
        int length = builder.length();
        while (length > 0 && builder.charAt(length - 1) == ' ') {
            length--;
        }
        return builder.substring(0, length);
    }

    /**
     * Truncates to at most {@code maxCodePoints} Unicode code points. When truncation
     * occurs the last character is an ellipsis (the result length still fits the limit).
     */
    public static String truncate(String text, int maxCodePoints) {
        if (text == null) {
            return "";
        }
        if (maxCodePoints <= 0) {
            return "";
        }
        int codePoints = text.codePointCount(0, text.length());
        if (codePoints <= maxCodePoints) {
            return text;
        }
        if (maxCodePoints == 1) {
            return "…";
        }
        int endIndex = text.offsetByCodePoints(0, maxCodePoints - 1);
        return text.substring(0, endIndex) + "…";
    }

    /** Uses a stable non-empty fallback for blank summaries, then truncates. */
    public static String summaryOrFallback(String cleanedSummary, int maxCodePoints) {
        String base = (cleanedSummary == null || cleanedSummary.isBlank())
                ? SUMMARY_FALLBACK : cleanedSummary;
        return truncate(base, maxCodePoints);
    }
}
