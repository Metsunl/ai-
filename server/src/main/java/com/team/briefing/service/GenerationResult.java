package com.team.briefing.service;

import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.SourceStatus;
import java.util.List;

/**
 * Structured success result of one generation run: the ready snapshot, optional LLM
 * token usage (null for offline / LLM-disabled / empty-news local generation) and the
 * pipeline/source counts used for run logs.
 */
public record GenerationResult(
        BriefingSnapshot snapshot,
        Integer tokens,
        int rawItems,
        int dedupedItems,
        List<SourceStatus> sources) {

    public GenerationResult {
        sources = sources == null ? List.of() : List.copyOf(sources);
    }

    public int newsCount() {
        return snapshot == null || snapshot.news() == null ? 0 : snapshot.news().size();
    }
}
