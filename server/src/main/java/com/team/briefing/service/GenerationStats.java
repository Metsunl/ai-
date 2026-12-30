package com.team.briefing.service;

import com.team.briefing.domain.SourceStatus;
import java.util.List;

/** Truthful partial statistics available when a generation fails after the pipeline. */
public record GenerationStats(
        Integer rawItems,
        Integer dedupedItems,
        Integer newsCount,
        List<SourceStatus> sources) {

    public GenerationStats {
        sources = sources == null ? List.of() : List.copyOf(sources);
    }
}
