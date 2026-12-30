package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record NewsItem(
        String title,
        String summary,
        String source,
        String url,
        @JsonProperty("published_at") String publishedAt) {
}
