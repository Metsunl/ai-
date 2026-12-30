package com.team.briefing.collector;

import java.time.Instant;

/**
 * One raw feed entry as extracted from RSS/Atom before the cleaning pipeline runs.
 * {@code publishedAt} is {@code null} when the feed entry has no parseable publish time.
 */
public record CollectedItem(
        String source,
        String title,
        String url,
        String summary,
        Instant publishedAt) {
}
