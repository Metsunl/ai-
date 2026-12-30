package com.team.briefing.collector;

import java.util.List;

/**
 * Fetch outcome for one configured feed. {@code success} means the feed was retrieved and
 * parsed (it may still contain zero entries); failures carry a safe error category.
 */
public record SourceFetchResult(String sourceName, boolean success, List<CollectedItem> items, String error) {

    public SourceFetchResult {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static SourceFetchResult ok(String sourceName, List<CollectedItem> items) {
        return new SourceFetchResult(sourceName, true, items, null);
    }

    public static SourceFetchResult error(String sourceName, String error) {
        return new SourceFetchResult(sourceName, false, List.of(), error);
    }
}
