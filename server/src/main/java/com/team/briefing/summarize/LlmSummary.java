package com.team.briefing.summarize;

import java.util.List;

/**
 * Validated model output. Only the headline, per-item summaries and token usage are
 * kept; any title/source/url fields a model might return are ignored by the parser.
 */
public record LlmSummary(String headline, List<Item> items, Integer tokens) {

    public LlmSummary {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public record Item(int index, String summary) {
    }
}
