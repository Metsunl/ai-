package com.team.briefing.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TextSanitizerTest {

    @Test
    void cleanStripsHtmlEntitiesAndControlCharacters() {
        assertEquals("Hello World again now",
                TextSanitizer.clean("<p>Hello&nbsp;<b>World</b></p>\u0000\u0007  again\n\tnow"));
        assertEquals("A & B < C", TextSanitizer.clean("A &amp; B &lt; C"));
        assertEquals("", TextSanitizer.clean(null));
        assertEquals("", TextSanitizer.clean(" \u0000\u0007\u200B "));
        assertEquals("标题 文本", TextSanitizer.clean("  标题\u0001\u0002   文本  "));
    }

    @Test
    void truncateLimitsCodePointsAndKeepsValidSurrogates() {
        String longAscii = "a".repeat(350);
        String truncated = TextSanitizer.truncate(longAscii, 300);
        assertEquals(300, truncated.codePointCount(0, truncated.length()));
        assertTrue(truncated.endsWith("…"));

        String chinese = "简报内容".repeat(100);
        String truncatedChinese = TextSanitizer.truncate(chinese, 300);
        assertEquals(300, truncatedChinese.codePointCount(0, truncatedChinese.length()));
        assertTrue(truncatedChinese.endsWith("…"));

        String emoji = "😀".repeat(400);
        String truncatedEmoji = TextSanitizer.truncate(emoji, 300);
        assertEquals(300, truncatedEmoji.codePointCount(0, truncatedEmoji.length()));
        assertTrue(truncatedEmoji.endsWith("…"));
        for (int i = 0; i < truncatedEmoji.length(); i++) {
            char c = truncatedEmoji.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < truncatedEmoji.length() && Character.isLowSurrogate(truncatedEmoji.charAt(i + 1)));
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(c), "unpaired low surrogate");
            }
        }

        assertEquals("short", TextSanitizer.truncate("short", 300));
        assertEquals("…", TextSanitizer.truncate("abc", 1));
        assertEquals("", TextSanitizer.truncate("abc", 0));
        assertEquals("", TextSanitizer.truncate(null, 10));
    }

    @Test
    void summaryFallbackIsStableAndNonBlank() {
        assertEquals(TextSanitizer.SUMMARY_FALLBACK, TextSanitizer.summaryOrFallback("", 300));
        assertEquals(TextSanitizer.SUMMARY_FALLBACK, TextSanitizer.summaryOrFallback(null, 300));
        assertEquals(TextSanitizer.SUMMARY_FALLBACK, TextSanitizer.summaryOrFallback("   ", 300));
        assertFalse(TextSanitizer.SUMMARY_FALLBACK.isBlank());
        assertEquals("摘要", TextSanitizer.summaryOrFallback("摘要", 300));
        String small = TextSanitizer.summaryOrFallback("abcdefghij", 5);
        assertEquals(5, small.codePointCount(0, small.length()));
        assertTrue(small.endsWith("…"));
    }
}
