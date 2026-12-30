package com.team.briefing.support;

import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.NewsItem;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.service.GenerationResult;
import com.team.briefing.service.ManualBriefingGenerator;
import com.team.briefing.service.TimeService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Controllable success/failure generator for scheduler and GenerationService tests. */
public class AutoTestGenerator implements ManualBriefingGenerator {

    private final TimeService time;
    private volatile RuntimeException failure;
    private volatile Integer tokens = 42;

    public AutoTestGenerator(TimeService time) {
        this.time = time;
    }

    @Override
    public GenerationResult generate(Instant now, String slot) {
        if (failure != null) {
            throw failure;
        }
        String suffix = slot == null ? "manual" : slot;
        List<NewsItem> news = List.of(new NewsItem(
                "标题-" + suffix,
                "摘要",
                "来源",
                "https://example.com/news/" + suffix,
                time.format(now.minus(5, ChronoUnit.MINUTES))));
        List<SourceStatus> sources = List.of(new SourceStatus("来源", "ok", 1, null));
        BriefingSnapshot snapshot = new BriefingSnapshot(
                time.businessDate(now),
                slot,
                "ready",
                time.format(now),
                null,
                "自动标题-" + suffix,
                news,
                sources);
        return new GenerationResult(snapshot, tokens, 4, 2, sources);
    }

    public void setFailure(RuntimeException failure) {
        this.failure = failure;
    }

    public void setTokens(Integer tokens) {
        this.tokens = tokens;
    }
}
