package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record LastAttempt(
        String status,
        @JsonProperty("finished_at") String finishedAt,
        String error) {
}
