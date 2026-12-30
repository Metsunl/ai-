package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record BriefingLatestData(
        BriefingSnapshot briefing,
        @JsonProperty("is_stale") boolean isStale,
        @JsonProperty("last_attempt") LastAttempt lastAttempt) {
}
