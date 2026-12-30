package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GenerationAccepted(@JsonProperty("job_id") long jobId, String status) {
}
