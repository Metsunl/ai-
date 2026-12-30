package com.team.briefing.service;

import com.team.briefing.collector.RssCollector;
import com.team.briefing.collector.SourceFetchResult;
import com.team.briefing.collector.WeatherCollector;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.NewsItem;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.domain.Weather;
import com.team.briefing.personalize.PersonalizationService;
import com.team.briefing.pipeline.CleanedBriefing;
import com.team.briefing.pipeline.PipelineCandidate;
import com.team.briefing.pipeline.PipelineService;
import com.team.briefing.summarize.LlmCandidate;
import com.team.briefing.summarize.LlmException;
import com.team.briefing.summarize.LlmSummarizer;
import com.team.briefing.summarize.LlmSummary;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Online generation (8.3 + 8.4): collects weather/AQI and all RSS/Atom feeds concurrently,
 * runs the cleaning pipeline, then either calls the LLM once (when enabled and candidates
 * are non-empty) or keeps the 8.3 local headline/summary strategy. Model output is only
 * used for headline and summaries; title/source/url/published_at are always backfilled
 * from the original cleaned candidates by index. Weather and todos are never sent to the
 * LLM.
 *
 * <p>Failure rule: only when every RSS source failed <em>and</em> weather is unavailable is
 * the collection considered unavailable ({@link CollectionUnavailableException}). If at
 * least one RSS source succeeded (even with zero items) or weather is available, a snapshot
 * is produced; if LLM summarization still fails after its one retry a safe
 * {@link GenerationException} (message {@code AI 摘要生成失败}) is thrown and the old
 * snapshot is preserved by {@code GenerationService}.</p>
 *
 * <p>Logging is limited to counts, statuses, token totals and elapsed time; feed bodies,
 * URLs, prompts, model responses, local paths and API keys are never logged.</p>
 */
@Component
public class OnlineBriefingGenerator {

    private static final Logger log = LoggerFactory.getLogger(OnlineBriefingGenerator.class);
    private static final String NO_SOURCE_MESSAGE = "暂无可用的数据源";

    private final BriefingProperties properties;
    private final WeatherCollector weatherCollector;
    private final RssCollector rssCollector;
    private final PipelineService pipelineService;
    private final LlmSummarizer llmSummarizer;
    private final PersonalizationService personalizationService;
    private final ExecutorService weatherOrchestrator;

    public OnlineBriefingGenerator(BriefingProperties properties, WeatherCollector weatherCollector,
            RssCollector rssCollector, PipelineService pipelineService, LlmSummarizer llmSummarizer,
            PersonalizationService personalizationService) {
        this.properties = properties;
        this.weatherCollector = weatherCollector;
        this.rssCollector = rssCollector;
        this.pipelineService = pipelineService;
        this.llmSummarizer = llmSummarizer;
        this.personalizationService = personalizationService;
        this.weatherOrchestrator = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "briefing-weather-orchestrator");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        weatherOrchestrator.shutdownNow();
    }

    public GenerationResult generate(Instant now, String slot) {
        long startedNanos = System.nanoTime();
        BriefingProperties.Collector config = properties.getCollector();

        // Weather (forecast + AQI) runs concurrently with all RSS sources; each side uses
        // its own executor so slow weather can never block RSS and vice versa.
        CompletableFuture<Weather> weatherFuture = CompletableFuture.supplyAsync(() -> {
            if (!config.getWeather().isEnabled()) {
                return null;
            }
            try {
                return weatherCollector.collect(now);
            } catch (RuntimeException e) {
                return null;
            }
        }, weatherOrchestrator);

        List<SourceFetchResult> fetchResults = rssCollector.collectAll(config.getRss().getSources());

        Weather weather;
        try {
            weather = weatherFuture.join();
        } catch (RuntimeException e) {
            weather = null;
        }

        boolean anyRssSuccess = fetchResults.stream().anyMatch(SourceFetchResult::success);
        if (!anyRssSuccess && weather == null) {
            log.info("Online collection finished with no usable data source: weather=unavailable rss=0/{}",
                    fetchResults.size());
            CleanedBriefing failed = pipelineService.clean(now, slot, fetchResults, null);
            throw new CollectionUnavailableException(NO_SOURCE_MESSAGE,
                    new GenerationStats(failed.rawItems(), failed.dedupedItems(), 0, failed.sources()));
        }

        CleanedBriefing cleaned = pipelineService.clean(now, slot, fetchResults, weather);
        List<PipelineCandidate> candidates = personalizationService.rank(cleaned.candidates());
        Integer tokens = null;
        BriefingSnapshot snapshot;
        if (properties.getLlm().isEnabled() && !candidates.isEmpty()) {
            try {
                List<LlmCandidate> llmCandidates = new ArrayList<>(candidates.size());
                for (int i = 0; i < candidates.size(); i++) {
                    PipelineCandidate candidate = candidates.get(i);
                    llmCandidates.add(new LlmCandidate(
                            i, candidate.title(), candidate.source(), candidate.summary(), candidate.publishedAt()));
                }
                LlmSummary summary = llmSummarizer.summarize(cleaned.date(), cleaned.slot(), llmCandidates);
                List<NewsItem> news = new ArrayList<>(summary.items().size());
                for (LlmSummary.Item item : summary.items()) {
                    PipelineCandidate candidate = candidates.get(item.index());
                    news.add(new NewsItem(
                            candidate.title(),
                            item.summary(),
                            candidate.source(),
                            candidate.url(),
                            candidate.publishedAt()));
                }
                snapshot = new BriefingSnapshot(
                        cleaned.date(),
                        cleaned.slot(),
                        "ready",
                        cleaned.generatedAt(),
                        cleaned.weather(),
                        summary.headline(),
                        List.copyOf(news),
                        cleaned.sources());
                tokens = summary.tokens();
            } catch (LlmException e) {
                log.warn("LLM summarization failed after retry");
                throw new GenerationException(e.getMessage(),
                        new GenerationStats(cleaned.rawItems(), cleaned.dedupedItems(), 0, cleaned.sources()));
            }
        } else {
            // llm.enabled=false or no candidates: keep the 8.3 local strategy (no LLM call).
            snapshot = pipelineService.localSnapshot(cleaned, candidates);
        }

        long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;

        // Observability without sensitive data: source names, statuses, counts, tokens, duration.
        StringBuilder sourceSummary = new StringBuilder();
        for (SourceStatus source : snapshot.sources()) {
            if (sourceSummary.length() > 0) {
                sourceSummary.append(", ");
            }
            sourceSummary.append(source.name())
                    .append(':').append(source.status())
                    .append('(').append(source.items() == null ? 0 : source.items()).append(')');
        }
        log.info("Online generation finished in {} ms: weather={} news={} tokens={} sources=[{}]",
                elapsedMs, weather != null ? "ok" : "unavailable", snapshot.news().size(), tokens, sourceSummary);
        return new GenerationResult(snapshot, tokens, cleaned.rawItems(), cleaned.dedupedItems(),
                cleaned.sources());
    }
}
