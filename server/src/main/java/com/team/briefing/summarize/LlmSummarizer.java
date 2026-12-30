package com.team.briefing.summarize;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.pipeline.TextSanitizer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One-shot structured summarization: sends the fixed prompt plus cleaned candidates to
 * the OpenAI-compatible endpoint, strictly validates the JSON response and retries once
 * on any failure category. Only headline, per-index summaries and token usage are used;
 * final titles, sources, URLs and publish times are always backfilled by the caller from
 * the original pipeline candidates.
 */
@Component
public class LlmSummarizer {

    private static final Logger log = LoggerFactory.getLogger(LlmSummarizer.class);
    private static final int MAX_ATTEMPTS = 2;
    private static final int MAX_HEADLINE_CODE_POINTS = 200;
    private static final int MAX_SUMMARY_CODE_POINTS = 300;
    private static final int MAX_ITEMS = 5;
    private static final String DEFAULT_PROMPT_PATH = "prompts/morning.txt";

    private final BriefingProperties properties;
    private final OpenAiCompatibleClient client;
    private final ObjectMapper objectMapper;
    private final ObjectMapper strictMapper;

    public LlmSummarizer(BriefingProperties properties, OpenAiCompatibleClient client, ObjectMapper objectMapper) {
        this.properties = properties;
        this.client = client;
        this.objectMapper = objectMapper;
        this.strictMapper = objectMapper.copy()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    /** True when the configured LLM switch is on. */
    public boolean isEnabled() {
        return properties.getLlm().isEnabled();
    }

    /**
     * Summarizes cleaned candidates. Empty candidates never call the model and return the
     * canonical empty headline with no token usage.
     */
    public LlmSummary summarize(String date, String slot, List<LlmCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return new LlmSummary(TextSanitizer.EMPTY_HEADLINE, List.of(), null);
        }
        String prompt = loadPrompt();
        String userJson = buildUserJson(date, slot, candidates);
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                OpenAiCompatibleClient.ChatResult result = client.complete(prompt, userJson);
                return parseAndValidate(result, candidates.size());
            } catch (RuntimeException e) {
                if (attempt < MAX_ATTEMPTS) {
                    // No prompt/response/key/URL details are ever logged.
                    log.warn("LLM summary attempt {} failed; retrying once", attempt);
                }
            }
        }
        throw new LlmException();
    }

    private String loadPrompt() {
        Path file = resolvePromptFile();
        if (file == null) {
            log.error("LLM prompt file not found");
            throw new LlmException();
        }
        try {
            String prompt = Files.readString(file, StandardCharsets.UTF_8);
            if (prompt.isBlank()) {
                throw new LlmException();
            }
            return prompt;
        } catch (IOException | RuntimeException e) {
            throw new LlmException();
        }
    }

    /**
     * Default {@code prompts/morning.txt} also tries {@code ../prompts/morning.txt} so the
     * server works from the repository root and from the {@code server/} directory. An
     * explicit override is used as-is.
     */
    private Path resolvePromptFile() {
        String configured = properties.getLlm().getPromptPath();
        List<Path> candidates = new ArrayList<>();
        if (configured == null || configured.isBlank()
                || DEFAULT_PROMPT_PATH.equals(configured)
                || "prompts\\morning.txt".equals(configured)) {
            candidates.add(Path.of("prompts", "morning.txt"));
            candidates.add(Path.of("..", "prompts", "morning.txt"));
        } else {
            candidates.add(Path.of(configured));
        }
        for (Path candidate : candidates) {
            Path absolute = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(absolute)) {
                return absolute;
            }
        }
        return null;
    }

    private String buildUserJson(String date, String slot, List<LlmCandidate> candidates) {
        try {
            ObjectNode root = objectMapper.createObjectNode();
            root.put("date", date);
            if (slot == null) {
                root.putNull("slot");
            } else {
                root.put("slot", slot);
            }
            ArrayNode items = root.putArray("items");
            for (LlmCandidate candidate : candidates) {
                ObjectNode item = items.addObject();
                item.put("index", candidate.index());
                item.put("title", candidate.title());
                item.put("source", candidate.source());
                item.put("snippet", candidate.snippet());
                item.put("published_at", candidate.publishedAt());
            }
            return objectMapper.writeValueAsString(root);
        } catch (IOException | RuntimeException e) {
            throw new LlmException();
        }
    }

    private LlmSummary parseAndValidate(OpenAiCompatibleClient.ChatResult result, int candidateCount) {
        String content = result.content();
        if (content == null || content.isBlank()) {
            throw new LlmException();
        }
        JsonNode root;
        try (JsonParser parser = strictMapper.getFactory().createParser(content)) {
            root = strictMapper.readTree(parser);
            if (root == null || !root.isObject()) {
                throw new LlmException();
            }
            // Strict JSON: reject trailing text or additional values after the root object.
            if (parser.nextToken() != null) {
                throw new LlmException();
            }
        } catch (LlmException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new LlmException();
        }

        JsonNode headlineNode = root.get("headline");
        if (headlineNode == null || !headlineNode.isTextual()) {
            throw new LlmException();
        }
        String headline = TextSanitizer.clean(headlineNode.asText());
        if (headline.isEmpty()) {
            throw new LlmException();
        }
        headline = TextSanitizer.truncate(headline, MAX_HEADLINE_CODE_POINTS);

        JsonNode itemsNode = root.get("items");
        if (itemsNode == null || !itemsNode.isArray()) {
            throw new LlmException();
        }
        int maxItems = Math.min(MAX_ITEMS, candidateCount);
        int count = itemsNode.size();
        if (candidateCount > 0 && (count < 1 || count > maxItems)) {
            throw new LlmException();
        }
        List<LlmSummary.Item> items = new ArrayList<>(count);
        Set<Integer> seen = new HashSet<>();
        for (JsonNode itemNode : itemsNode) {
            if (itemNode == null || !itemNode.isObject()) {
                throw new LlmException();
            }
            JsonNode indexNode = itemNode.get("index");
            if (indexNode == null || !indexNode.isIntegralNumber() || !indexNode.canConvertToInt()) {
                throw new LlmException();
            }
            int index = indexNode.intValue();
            if (index < 0 || index >= candidateCount || !seen.add(index)) {
                throw new LlmException();
            }
            JsonNode summaryNode = itemNode.get("summary");
            if (summaryNode == null || !summaryNode.isTextual()) {
                throw new LlmException();
            }
            String summary = TextSanitizer.clean(summaryNode.asText());
            if (summary.isEmpty()) {
                throw new LlmException();
            }
            summary = TextSanitizer.truncate(summary, MAX_SUMMARY_CODE_POINTS);
            // Any extra item fields (title/source/url) are deliberately ignored.
            items.add(new LlmSummary.Item(index, summary));
        }
        return new LlmSummary(headline, List.copyOf(items), result.tokens());
    }
}
