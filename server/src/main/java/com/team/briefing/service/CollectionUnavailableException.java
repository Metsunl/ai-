package com.team.briefing.service;

/**
 * Raised when online collection has no usable data source at all (every RSS source failed
 * and weather is unavailable). The message is safe to expose as the job failure summary;
 * optional statistics describe the failed sources for the run log.
 */
public class CollectionUnavailableException extends RuntimeException {

    private final GenerationStats stats;

    public CollectionUnavailableException(String message) {
        this(message, null);
    }

    public CollectionUnavailableException(String message, GenerationStats stats) {
        super(message);
        this.stats = stats;
    }

    public GenerationStats stats() {
        return stats;
    }
}
