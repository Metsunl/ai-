package com.team.briefing.summarize;

/**
 * One cleaned news candidate sent to the model. Deliberately has no URL field: links are
 * always backfilled locally from the original feed entry by index.
 */
public record LlmCandidate(int index, String title, String source, String snippet, String publishedAt) {
}
