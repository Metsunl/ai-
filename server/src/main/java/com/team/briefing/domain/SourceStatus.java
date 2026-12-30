package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Per-source status. Optional fields ({@code items} for error sources, {@code error} for
 * ok/empty sources) are omitted when null, matching the contract schema.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SourceStatus(String name, String status, Integer items, String error) {
}
