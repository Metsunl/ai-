package com.team.briefing.pipeline;

import com.team.briefing.domain.SourceStatus;
import com.team.briefing.domain.Weather;
import java.util.List;

/**
 * Intermediate pipeline output before the headline/summary strategy is chosen (local
 * 8.3 fallback vs. LLM summarization). Counts feed snapshots and JSONL run logs.
 */
public record CleanedBriefing(
        String date,
        String slot,
        String generatedAt,
        Weather weather,
        List<PipelineCandidate> candidates,
        List<SourceStatus> sources,
        int rawItems,
        int dedupedItems) {

    public CleanedBriefing {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        sources = sources == null ? List.of() : List.copyOf(sources);
    }
}
