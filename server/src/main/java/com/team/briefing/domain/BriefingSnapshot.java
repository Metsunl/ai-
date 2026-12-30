package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Successful briefing snapshot as returned inside {@code GET /api/briefing/latest}.
 * Time fields are ISO-8601 strings with a +08:00 offset.
 */
public record BriefingSnapshot(
        String date,
        String slot,
        String status,
        @JsonProperty("generated_at") String generatedAt,
        Weather weather,
        String headline,
        List<NewsItem> news,
        List<SourceStatus> sources) {
}
