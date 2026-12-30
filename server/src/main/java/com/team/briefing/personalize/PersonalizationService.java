package com.team.briefing.personalize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.pipeline.PipelineCandidate;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Local personalization for generated briefings.
 *
 * <p>Reads the same {@code preferences.json} and {@code interactions.jsonl} files that the
 * Electron main process maintains in the data directory. Selected topics get a preference
 * weight; recent click frequency for a topic or source adds a smaller bonus. No preference
 * or click data is sent to an external recommendation service, and the LLM (when enabled)
 * only sees the already-ordered candidate list.</p>
 */
@Service
public class PersonalizationService {

    private static final double SELECTED_TOPIC_WEIGHT = 1.5;
    private static final double TOPIC_CLICK_WEIGHT = 0.5;
    private static final double SOURCE_CLICK_WEIGHT = 0.2;
    private static final int MAX_BONUS_UNITS = 10;
    private static final int MAX_CLICK_EVENTS = 1000;

    private final BriefingProperties properties;
    private final TopicClassifier classifier;
    private final ObjectMapper objectMapper;

    public PersonalizationService(BriefingProperties properties, TopicClassifier classifier,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.classifier = classifier;
        this.objectMapper = objectMapper;
    }

    /**
     * Returns candidates sorted by local preference/click score. When neither preferences
     * nor click records exist, the original order is preserved.
     */
    public List<PipelineCandidate> rank(List<PipelineCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        Profile profile = loadProfile();
        if (!profile.hasSignal()) {
            return candidates;
        }
        List<Scored> scored = new ArrayList<>(candidates.size());
        for (int index = 0; index < candidates.size(); index++) {
            PipelineCandidate candidate = candidates.get(index);
            Set<String> topics = classifier.classify(candidate.title(), candidate.summary(), candidate.source());
            scored.add(new Scored(candidate, score(candidate, topics, profile), index));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed()
                .thenComparingInt(Scored::index));
        List<PipelineCandidate> ranked = new ArrayList<>(scored.size());
        for (Scored item : scored) {
            ranked.add(item.candidate());
        }
        return ranked;
    }

    private Profile loadProfile() {
        Set<String> selectedTopics = readSelectedTopics();
        ClickStats clicks = readClickStats();
        return new Profile(selectedTopics, clicks.topicClicks(), clicks.sourceClicks());
    }

    private Set<String> readSelectedTopics() {
        Path history = properties.resolveDataDir().resolve("preferences.json");
        if (!Files.isRegularFile(history)) {
            return Set.of();
        }
        try {
            JsonNode root = objectMapper.readTree(Files.readString(history, StandardCharsets.UTF_8));
            if (root == null || !root.path("onboarded").asBoolean(false)) {
                return Set.of();
            }
            JsonNode topics = root.get("topics");
            if (topics == null || !topics.isArray()) {
                return Set.of();
            }
            Set<String> valid = new HashSet<>(classifier.topicIds());
            Set<String> selected = new LinkedHashSet<>();
            for (JsonNode topic : topics) {
                if (topic != null && topic.isTextual() && valid.contains(topic.asText())) {
                    selected.add(topic.asText());
                }
            }
            return Collections.unmodifiableSet(selected);
        } catch (IOException | RuntimeException e) {
            return Set.of();
        }
    }

    private ClickStats readClickStats() {
        Path history = properties.resolveDataDir().resolve("interactions.jsonl");
        if (!Files.isRegularFile(history)) {
            return ClickStats.empty();
        }
        Map<String, Integer> topicClicks = new HashMap<>();
        Map<String, Integer> sourceClicks = new HashMap<>();
        for (String line : readTailLines(history)) {
            if (line.isBlank()) {
                continue;
            }
            try {
                JsonNode root = objectMapper.readTree(line);
                String title = text(root, "title");
                String summary = text(root, "summary");
                String source = text(root, "source");
                if (title.isBlank()) {
                    continue;
                }
                for (String topic : classifier.classify(title, summary, source)) {
                    topicClicks.merge(topic, 1, Integer::sum);
                }
                if (!source.isBlank()) {
                    sourceClicks.merge(source.toLowerCase(Locale.ROOT), 1, Integer::sum);
                }
            } catch (IOException | RuntimeException e) {
                // A damaged local line should not block a briefing generation.
            }
        }
        return new ClickStats(Map.copyOf(topicClicks), Map.copyOf(sourceClicks));
    }

    private List<String> readTailLines(Path file) {
        Deque<String> tail = new ArrayDeque<>(MAX_CLICK_EVENTS);
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (tail.size() == MAX_CLICK_EVENTS) {
                    tail.removeFirst();
                }
                tail.addLast(line);
            }
        } catch (IOException e) {
            return List.of();
        }
        return new ArrayList<>(tail);
    }

    private static String text(JsonNode root, String field) {
        if (root == null) {
            return "";
        }
        JsonNode node = root.get(field);
        return node != null && node.isTextual() ? node.asText() : "";
    }

    private static double score(PipelineCandidate candidate, Set<String> topics, Profile profile) {
        double score = 0.0;
        for (String topic : topics) {
            if (profile.selectedTopics().contains(topic)) {
                score += SELECTED_TOPIC_WEIGHT;
            }
            Integer clicks = profile.topicClicks().get(topic);
            if (clicks != null && clicks > 0) {
                score += Math.min(clicks, MAX_BONUS_UNITS) * TOPIC_CLICK_WEIGHT;
            }
        }
        String source = candidate.source() == null ? "" : candidate.source();
        Integer sourceClicks = profile.sourceClicks().get(source.toLowerCase(Locale.ROOT));
        if (sourceClicks != null && sourceClicks > 0) {
            score += Math.min(sourceClicks, MAX_BONUS_UNITS) * SOURCE_CLICK_WEIGHT;
        }
        return score;
    }

    private record Scored(PipelineCandidate candidate, double score, int index) {
    }

    private record ClickStats(Map<String, Integer> topicClicks, Map<String, Integer> sourceClicks) {
        static ClickStats empty() {
            return new ClickStats(Map.of(), Map.of());
        }
    }

    private record Profile(Set<String> selectedTopics, Map<String, Integer> topicClicks,
            Map<String, Integer> sourceClicks) {
        boolean hasSignal() {
            return !selectedTopics.isEmpty() || !topicClicks.isEmpty() || !sourceClicks.isEmpty();
        }
    }
}
