package com.team.briefing.collector;

/**
 * Outcome of a single remote fetch/collection attempt. Failures carry a short, safe
 * category (for example {@code timeout}, {@code http 503}, {@code parse error},
 * {@code network error}) that never contains URLs, local paths or response bodies.
 */
public record CollectorResult<T>(boolean success, T value, String error) {

    public static <T> CollectorResult<T> ok(T value) {
        return new CollectorResult<>(true, value, null);
    }

    public static <T> CollectorResult<T> error(String error) {
        return new CollectorResult<>(false, null, error);
    }
}
