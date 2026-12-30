package com.team.briefing.pipeline;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Title similarity for cross-source duplicate detection.
 *
 * <p>The comparison is deliberately conservative to avoid merging different products,
 * versions or models:</p>
 * <ol>
 *   <li>A short source/site suffix after a common separator ({@code |}, {@code -},
 *       {@code —}, {@code ·}, {@code ::}, ...) is stripped before comparing, so
 *       "Headline | Site" and "Headline - 站点" still match "Headline".</li>
 *   <li>If the remaining normalized strings (NFKC, lowercase, letters/digits only) are
 *       equal, or consist of the same multiset of word tokens, the titles are similar.</li>
 *   <li>Version/model tokens containing digits (for example {@code 11} vs {@code 10},
 *       {@code m5} vs {@code m4}, {@code 5} vs {@code 5.1}) must be identical on both
 *       sides; otherwise the titles are not similar.</li>
 *   <li>When one title is a strict prefix of the other and the shorter one ends with a
 *       digit (for example "OpenAI releases GPT-5" vs "OpenAI releases GPT-5 mini"), the
 *       longer title is treated as a distinct variant, not a duplicate.</li>
 *   <li>Everything else falls back to character-bigram Jaccard similarity on the
 *       normalized primary titles with a raised threshold (default 0.75).</li>
 * </ol>
 */
public final class TitleSimilarity {

    public static final double DEFAULT_THRESHOLD = 0.75;

    private static final String[] SUFFIX_SEPARATORS = {" :: ", " | ", " - ", " – ", " — ", " · ", "|", "｜"};
    private static final int MAX_SUFFIX_TOKENS = 4;
    private static final int MAX_SUFFIX_CODE_POINTS = 40;
    private static final int MAX_SUFFIX_STRIP_PASSES = 3;
    private static final Pattern TOKEN_SPLIT = Pattern.compile("[^\\p{L}\\p{Nd}]+");

    private TitleSimilarity() {
    }

    /** Normalizes a title for comparison: NFKC, lowercase, letters/digits only. */
    public static String normalize(String title) {
        return lettersAndDigits(title);
    }

    public static boolean isSimilar(String first, String second) {
        return isSimilar(first, second, DEFAULT_THRESHOLD);
    }

    public static boolean isSimilar(String first, String second, double threshold) {
        String primaryA = stripSiteSuffix(first);
        String primaryB = stripSiteSuffix(second);
        String normalizedA = lettersAndDigits(primaryA);
        String normalizedB = lettersAndDigits(primaryB);
        if (normalizedA.isEmpty() || normalizedB.isEmpty()) {
            return false;
        }
        if (normalizedA.equals(normalizedB)) {
            return true;
        }

        // Version/model tokens that contain digits must match exactly on both sides.
        if (!digitTokens(primaryA).equals(digitTokens(primaryB))) {
            return false;
        }

        List<String> tokensA = orderedTokens(primaryA);
        List<String> tokensB = orderedTokens(primaryB);
        if (!tokensA.isEmpty() && sameTokenMultiset(tokensA, tokensB)) {
            return true;
        }

        // "GPT-5" vs "GPT-5 mini", "iPhone 16" vs "iPhone 16 Pro": a trailing variant
        // qualifier after a version/model token marks a different product.
        if (endsWithDigit(normalizedA) && normalizedB.startsWith(normalizedA)) {
            return false;
        }
        if (endsWithDigit(normalizedB) && normalizedA.startsWith(normalizedB)) {
            return false;
        }
        if (isDigitEndingPrefix(tokensA, tokensB) || isDigitEndingPrefix(tokensB, tokensA)) {
            return false;
        }

        Set<String> bigramsA = bigrams(normalizedA);
        Set<String> bigramsB = bigrams(normalizedB);
        if (bigramsA.isEmpty() || bigramsB.isEmpty()) {
            return false;
        }
        int intersection = 0;
        for (String bigram : bigramsA) {
            if (bigramsB.contains(bigram)) {
                intersection++;
            }
        }
        int union = bigramsA.size() + bigramsB.size() - intersection;
        return union > 0 && (double) intersection / union >= threshold;
    }

    /** Removes a short trailing site/source suffix such as {@code | TechCrunch} or {@code - 少数派}. */
    static String stripSiteSuffix(String raw) {
        if (raw == null) {
            return "";
        }
        String value = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip();
        for (int pass = 0; pass < MAX_SUFFIX_STRIP_PASSES; pass++) {
            int bestCut = -1;
            for (String separator : SUFFIX_SEPARATORS) {
                int index = value.lastIndexOf(separator);
                while (index > 0) {
                    String prefix = value.substring(0, index).strip();
                    String suffix = value.substring(index + separator.length()).strip();
                    if (!prefix.isEmpty() && !suffix.isEmpty()
                            && suffix.codePointCount(0, suffix.length()) <= MAX_SUFFIX_CODE_POINTS
                            && orderedTokens(suffix).size() <= MAX_SUFFIX_TOKENS) {
                        if (index > bestCut) {
                            bestCut = index;
                        }
                        break;
                    }
                    index = value.lastIndexOf(separator, index - 1);
                }
            }
            if (bestCut <= 0) {
                break;
            }
            value = value.substring(0, bestCut).strip();
        }
        return value;
    }

    private static String lettersAndDigits(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder(nfkc.length());
        for (int i = 0; i < nfkc.length(); ) {
            int codePoint = nfkc.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isLetterOrDigit(codePoint)) {
                builder.appendCodePoint(codePoint);
            }
        }
        return builder.toString();
    }

    private static List<String> orderedTokens(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        List<String> tokens = new ArrayList<>();
        for (String token : TOKEN_SPLIT.split(nfkc)) {
            if (!token.isEmpty()) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    /** Tokens that contain at least one digit (version, model, year or numeric identifiers). */
    private static Set<String> digitTokens(String raw) {
        Set<String> result = new HashSet<>();
        for (String token : orderedTokens(raw)) {
            for (int i = 0; i < token.length(); ) {
                int codePoint = token.codePointAt(i);
                i += Character.charCount(codePoint);
                if (Character.isDigit(codePoint)) {
                    result.add(token);
                    break;
                }
            }
        }
        return result;
    }

    private static boolean sameTokenMultiset(List<String> first, List<String> second) {
        if (first.size() != second.size()) {
            return false;
        }
        List<String> sortedFirst = new ArrayList<>(first);
        List<String> sortedSecond = new ArrayList<>(second);
        Collections.sort(sortedFirst);
        Collections.sort(sortedSecond);
        return sortedFirst.equals(sortedSecond);
    }

    /** True when {@code shorter} is a strict prefix of {@code longer} and ends with a digit token. */
    private static boolean isDigitEndingPrefix(List<String> shorter, List<String> longer) {
        if (shorter.isEmpty() || shorter.size() >= longer.size()) {
            return false;
        }
        if (!longer.subList(0, shorter.size()).equals(shorter)) {
            return false;
        }
        return containsDigit(shorter.get(shorter.size() - 1));
    }

    private static boolean endsWithDigit(String normalized) {
        if (normalized.isEmpty()) {
            return false;
        }
        int last = normalized.codePointBefore(normalized.length());
        return Character.isDigit(last);
    }

    private static boolean containsDigit(String token) {
        for (int i = 0; i < token.length(); ) {
            int codePoint = token.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isDigit(codePoint)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> bigrams(String value) {
        int[] codePoints = value.codePoints().toArray();
        Set<String> result = new HashSet<>();
        for (int i = 0; i + 1 < codePoints.length; i++) {
            result.add(new String(codePoints, i, 2));
        }
        return result;
    }
}
