package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GenerationJob(
        long id,
        String date,
        String slot,
        String trigger,
        String status,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("finished_at") String finishedAt,
        String error) {
}
