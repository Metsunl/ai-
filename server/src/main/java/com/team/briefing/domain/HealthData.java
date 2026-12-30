package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record HealthData(String status, @JsonProperty("api_version") int apiVersion) {
}
