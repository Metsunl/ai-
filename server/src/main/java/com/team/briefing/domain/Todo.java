package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record Todo(
        long id,
        String text,
        boolean done,
        @JsonProperty("due_date") String dueDate,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("updated_at") String updatedAt) {
}
