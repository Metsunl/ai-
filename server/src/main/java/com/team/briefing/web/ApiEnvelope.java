package com.team.briefing.web;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Unified response envelope: {@code {schema_version, data, error}}.
 * Success responses carry non-null data and a null error; error responses the opposite.
 */
public record ApiEnvelope<T>(
        @JsonProperty("schema_version") int schemaVersion,
        T data,
        ApiError error) {

    public static final int SCHEMA_VERSION = 1;

    public static <T> ApiEnvelope<T> ok(T data) {
        return new ApiEnvelope<>(SCHEMA_VERSION, data, null);
    }

    public static ApiEnvelope<Void> error(String code, String message) {
        return new ApiEnvelope<>(SCHEMA_VERSION, null, new ApiError(code, message));
    }
}
