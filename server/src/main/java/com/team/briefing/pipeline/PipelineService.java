package com.team.briefing.pipeline;

import com.team.briefing.collector.CollectedItem;
import com.team.briefing.collector.SourceFetchResult;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.NewsItem;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.domain.Weather;
import com.team.briefing.service.TimeService;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Cleaning pipeline that turns raw feed entries + weather into cleaned candidates for a
 * contract-valid {@link BriefingSnapshot}. The default {@link #buildSnapshot} keeps the
 * 8.3 local headline/summary strategy; {@link #clean} exposes the candidates so online
 * generation can optionally summarize them with the LLM and then call
 * {@link #localSnapshot} or assemble the model-based snapshot.
 * <ol>
 *   <li>Time window: morning/manual (slot null or {@code morning}) keeps the last 12 hours;
 *       evening ({@code evening}) keeps items from 08:00 Asia/Shanghai of the same business
 *       day. Items without a publish time or outside the window are dropped.</li>
 *   <li>Per item: clean title (HTML stripped, control characters removed, must be
 *       non-blank), normalize URL (contract-safe http/https DNS URL, tracking parameters
 *       and fragments removed), clean summary with stable non-empty fallback and truncate
 *       to the configured length (default 300 code points).</li>
 *   <li>Per source: keep only the newest N items (default 5).</li>
 *   <li>Cross-source dedupe: drop duplicate normalized URLs and similar titles (newest
 *       item wins).</li>
 *   <li>Source status in configured order: fetch failure = {@code error} with a safe
 *       reason; fetch success with no kept item = {@code empty} (items 0); otherwise
 *       {@code ok} with the kept item count.</li>
 * </ol>
 */
@Service
public class PipelineService {

    private static final String EMPTY_SOURCE_ERROR = "network error";
    private static final int MAX_ERROR_LENGTH = 120;
    private static final int MAX_HEADLINE_LENGTH = 200;

    private static final Comparator<Candidate> NEWEST_FIRST = Comparator
            .comparing((Candidate candidate) -> candidate.publishedAt).reversed()
            .thenComparingInt(candidate -> candidate.sourceIndex)
            .thenComparingInt(candidate -> candidate.itemOrder);

    private final BriefingProperties properties;
    private final TimeService time;

    public PipelineService(BriefingProperties properties, TimeService time) {
        this.properties = properties;
        this.time = time;
    }

    /**
     * Builds the final snapshot.
     *
     * @param now          generation time (truncated to milliseconds by the caller)
     * @param slot         {@code null} for manual refresh, or {@code morning}/{@code evening}
     * @param fetchResults per-source fetch outcomes, in configured source order
     * @param weather      collected weather block, or {@code null} when unavailable
     */
    public BriefingSnapshot buildSnapshot(Instant now, String slot, List<SourceFetchResult> fetchResults,
            Weather weather) {
        return localSnapshot(clean(now, slot, fetchResults, weather));
    }

    /**
     * Runs cleaning/dedupe and returns the intermediate candidates, source statuses and
     * counts. Does not call any LLM.
     */
    public CleanedBriefing clean(Instant now, String slot, List<SourceFetchResult> fetchResults,
            Weather weather) {
        int maxItemsPerSource = Math.max(1, properties.getCollector().getMaxItemsPerSource());
        int summaryMaxLength = Math.max(1, properties.getCollector().getSummaryMaxLength());
        Instant windowStart = windowStart(now, slot);
        List<SourceFetchResult> results = fetchResults == null ? List.of() : fetchResults;

        int rawItems = 0;
        List<Candidate> candidates = new ArrayList<>();
        for (int sourceIndex = 0; sourceIndex < results.size(); sourceIndex++) {
            SourceFetchResult result = results.get(sourceIndex);
            if (result == null) {
                continue;
            }
            if (result.items() != null) {
                rawItems += result.items().size();
            }
            if (!result.success()) {
                continue;
            }
            List<Candidate> fromSource = new ArrayList<>();
            int itemOrder = 0;
            for (CollectedItem item : result.items()) {
                int order = itemOrder++;
                Candidate candidate = toCandidate(item, sourceIndex, order, windowStart, now, summaryMaxLength);
                if (candidate != null) {
                    fromSource.add(candidate);
                }
            }
            fromSource.sort(NEWEST_FIRST);
            if (fromSource.size() > maxItemsPerSource) {
                fromSource = new ArrayList<>(fromSource.subList(0, maxItemsPerSource));
            }
            candidates.addAll(fromSource);
        }

        candidates.sort(NEWEST_FIRST);
        List<Candidate> kept = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        for (Candidate candidate : candidates) {
            if (!seenUrls.add(candidate.url)) {
                continue;
            }
            boolean duplicateTitle = false;
            for (Candidate existing : kept) {
                if (existing.sourceIndex != candidate.sourceIndex
                        && TitleSimilarity.isSimilar(existing.title, candidate.title)) {
                    duplicateTitle = true;
                    break;
                }
            }
            if (!duplicateTitle) {
                kept.add(candidate);
            }
        }

        int[] keptCounts = new int[results.size()];
        for (Candidate candidate : kept) {
            keptCounts[candidate.sourceIndex]++;
        }
        List<SourceStatus> sources = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            SourceFetchResult result = results.get(i);
            if (result == null) {
                continue;
            }
            if (!result.success()) {
                sources.add(new SourceStatus(result.sourceName(), "error", null, safeError(result.error())));
            } else if (keptCounts[i] > 0) {
                sources.add(new SourceStatus(result.sourceName(), "ok", keptCounts[i], null));
            } else {
                sources.add(new SourceStatus(result.sourceName(), "empty", 0, null));
            }
        }

        List<PipelineCandidate> pipelineCandidates = new ArrayList<>(kept.size());
        for (Candidate candidate : kept) {
            pipelineCandidates.add(new PipelineCandidate(
                    candidate.title,
                    candidate.summary,
                    candidate.sourceName,
                    candidate.url,
                    time.format(candidate.publishedAt)));
        }
        return new CleanedBriefing(
                time.businessDate(now),
                slot,
                time.format(now),
                weather,
                List.copyOf(pipelineCandidates),
                List.copyOf(sources),
                rawItems,
                kept.size());
    }

    /**
     * Builds the 8.3 local snapshot: first kept title as headline, each candidate's cleaned
     * summary as the item summary.
     */
    public BriefingSnapshot localSnapshot(CleanedBriefing cleaned) {
        return localSnapshot(cleaned, cleaned.candidates());
    }

    /**
     * Same local snapshot, but allows the caller to supply a personalized ordering of the
     * cleaned candidates (for example after local preference/click ranking).
     */
    public BriefingSnapshot localSnapshot(CleanedBriefing cleaned, List<PipelineCandidate> candidates) {
        List<PipelineCandidate> ordered = candidates == null ? List.of() : candidates;
        List<NewsItem> news = new ArrayList<>(ordered.size());
        for (PipelineCandidate candidate : ordered) {
            news.add(new NewsItem(candidate.title(), candidate.summary(), candidate.source(),
                    candidate.url(), candidate.publishedAt()));
        }
        String headline;
        if (ordered.isEmpty()) {
            headline = TextSanitizer.EMPTY_HEADLINE;
        } else {
            headline = TextSanitizer.truncate(ordered.get(0).title(), MAX_HEADLINE_LENGTH);
            if (headline.isBlank()) {
                headline = TextSanitizer.EMPTY_HEADLINE;
            }
        }
        return new BriefingSnapshot(
                cleaned.date(),
                cleaned.slot(),
                "ready",
                cleaned.generatedAt(),
                cleaned.weather(),
                headline,
                List.copyOf(news),
                cleaned.sources());
    }

    /** Window start: evening = same business day 08:00; morning/manual = now - 12h. */
    static Instant windowStart(Instant now, String slot) {
        if ("evening".equals(slot)) {
            LocalDate date = LocalDate.ofInstant(now, TimeService.BUSINESS_ZONE);
            return date.atTime(8, 0).atZone(TimeService.BUSINESS_ZONE).toInstant();
        }
        return now.minus(Duration.ofHours(12));
    }

    private Candidate toCandidate(CollectedItem item, int sourceIndex, int itemOrder, Instant windowStart,
            Instant now, int summaryMaxLength) {
        if (item == null || item.publishedAt() == null) {
            return null;
        }
        Instant published = item.publishedAt();
        if (published.isBefore(windowStart) || published.isAfter(now)) {
            return null;
        }
        String title = TextSanitizer.clean(item.title());
        if (title.isEmpty()) {
            return null;
        }
        Optional<String> url = UrlNormalizer.normalize(item.url());
        if (url.isEmpty()) {
            return null;
        }
        String summary = TextSanitizer.summaryOrFallback(TextSanitizer.clean(item.summary()), summaryMaxLength);
        return new Candidate(sourceIndex, item.source(), itemOrder, title, summary, url.get(), published);
    }

    private static String safeError(String error) {
        String cleaned = TextSanitizer.clean(error);
        if (cleaned.isEmpty()) {
            cleaned = EMPTY_SOURCE_ERROR;
        }
        return TextSanitizer.truncate(cleaned, MAX_ERROR_LENGTH);
    }

    private static final class Candidate {
        private final int sourceIndex;
        private final String sourceName;
        private final int itemOrder;
        private final String title;
        private final String summary;
        private final String url;
        private final Instant publishedAt;

        private Candidate(int sourceIndex, String sourceName, int itemOrder, String title,
                String summary, String url, Instant publishedAt) {
            this.sourceIndex = sourceIndex;
            this.sourceName = sourceName == null ? "" : sourceName;
            this.itemOrder = itemOrder;
            this.title = title;
            this.summary = summary;
            this.url = url;
            this.publishedAt = publishedAt;
        }
    }
}
