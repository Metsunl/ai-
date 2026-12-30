package com.team.briefing.service;

/**
 * Safe generation failure that may carry pipeline statistics collected before the
 * failure (for example when LLM summarization fails after cleaning). The message is safe
 * to expose as the job failure summary.
 */
public class GenerationException extends RuntimeException {

    private final GenerationStats stats;

    public GenerationException(String message, GenerationStats stats) {
        super(message);
        this.stats = stats;
    }

    public GenerationStats stats() {
        return stats;
    }
}
