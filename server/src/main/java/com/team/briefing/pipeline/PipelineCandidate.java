package com.team.briefing.pipeline;

/**
 * Cleaned, normalized, deduplicated candidate produced by the pipeline. The URL and
 * published timestamp are already final and are the only source used for backfilling.
 */
public record PipelineCandidate(
        String title,
        String summary,
        String source,
        String url,
        String publishedAt) {
}
