package com.team.briefing.service;

import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.NewsItem;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.domain.Weather;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Loads the shared offline fixture ({@code data/fixtures/briefing-latest.json}) and turns
 * it into fresh snapshots for the manual refresh demo.
 */
@Component
public class OfflineFixtureStore {

    public static final String FIXTURE_FILE = "briefing-latest.json";

    private static final Logger log = LoggerFactory.getLogger(OfflineFixtureStore.class);
    private static final String UNAVAILABLE_MESSAGE = "离线示例数据不可用";

    private final BriefingProperties properties;
    private final ObjectMapper objectMapper;
    private final TimeService time;

    public OfflineFixtureStore(BriefingProperties properties, ObjectMapper objectMapper, TimeService time) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.time = time;
    }

    /**
     * Resolves the fixture file. The default {@code data/fixtures} also tries
     * {@code ../data/fixtures} so the server works when launched from the {@code server/}
     * directory. An explicit override via {@code briefing.fixtures-dir} /
     * {@code BRIEFING_FIXTURES_DIR} is used as-is without fallback.
     */
    public Path resolveFixtureFile() {
        List<Path> candidates = new ArrayList<>();
        String configured = properties.getFixturesDir();
        if (configured == null || configured.isBlank() || "data/fixtures".equals(configured)
                || "data\\fixtures".equals(configured)) {
            candidates.add(Path.of("data", "fixtures"));
            candidates.add(Path.of("..", "data", "fixtures"));
        } else {
            candidates.add(Path.of(configured));
        }
        for (Path dir : candidates) {
            Path file = dir.resolve(FIXTURE_FILE).toAbsolutePath().normalize();
            if (Files.isRegularFile(file)) {
                return file;
            }
        }
        return null;
    }

    /**
     * Reads and validates {@code data.briefing} from the fixture envelope.
     * Privacy: logs never include the fixture path or raw exception messages, and
     * exceptions are raised without path-bearing causes.
     */
    public BriefingSnapshot loadFixtureBriefing() {
        Path fixture = resolveFixtureFile();
        if (fixture == null) {
            log.error("Offline fixture not found");
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(Files.readAllBytes(fixture));
        } catch (IOException e) {
            log.error("Failed to read offline fixture ({})", e.getClass().getSimpleName());
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
        if (root == null || root.path("schema_version").asInt(-1) != 1) {
            log.error("Offline fixture has an unsupported schema_version");
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
        JsonNode briefingNode = root.path("data").path("briefing");
        if (!briefingNode.isObject()) {
            log.error("Offline fixture has no data.briefing object");
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
        BriefingSnapshot snapshot;
        try {
            snapshot = objectMapper.treeToValue(briefingNode, BriefingSnapshot.class);
        } catch (JsonProcessingException e) {
            log.error("Offline fixture does not match the briefing shape ({})", e.getClass().getSimpleName());
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
        validateReadySnapshot(snapshot);
        return snapshot;
    }

    /**
     * Builds a snapshot from the fixture at {@code now}: the requested slot is applied
     * ({@code null} for manual, {@code morning}/{@code evening} for automatic slots),
     * date and generated_at follow the current Asia/Shanghai time, and all content
     * timestamps are shifted by the same delta so the content time window stays valid.
     * Offline generation never calls the LLM; token usage is null.
     */
    public GenerationResult generate(Instant now, String slot) {
        if (slot != null && !"morning".equals(slot) && !"evening".equals(slot)) {
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
        BriefingSnapshot snapshot = buildSnapshot(now, slot);
        int count = snapshot.news().size();
        return new GenerationResult(snapshot, null, count, count, snapshot.sources());
    }

    public BriefingSnapshot buildManualSnapshot(Instant now) {
        return buildSnapshot(now, null);
    }

    public BriefingSnapshot buildSnapshot(Instant now, String slot) {
        BriefingSnapshot base = loadFixtureBriefing();
        Instant baseGeneratedAt = time.parseTimestamp(base.generatedAt());
        Duration shift = Duration.between(baseGeneratedAt, now);

        Weather weather = null;
        if (base.weather() != null) {
            Weather w = base.weather();
            weather = new Weather(
                    w.city(), w.temp(), w.high(), w.low(), w.precip(),
                    shiftTimestamp(w.updatedAt(), shift),
                    w.aqi(), w.aqiStatus(),
                    w.aqiUpdatedAt() == null ? null : shiftTimestamp(w.aqiUpdatedAt(), shift));
        }

        List<NewsItem> news = new ArrayList<>();
        Instant windowStart = now.minus(Duration.ofHours(12));
        for (NewsItem item : base.news()) {
            String publishedAt = shiftTimestamp(item.publishedAt(), shift);
            Instant published = time.parseTimestamp(publishedAt);
            if (published.isBefore(windowStart) || published.isAfter(now)) {
                throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
            }
            news.add(new NewsItem(item.title(), item.summary(), item.source(), item.url(), publishedAt));
        }

        return new BriefingSnapshot(
                time.businessDate(now),
                slot,
                "ready",
                time.format(now),
                weather,
                base.headline(),
                List.copyOf(news),
                base.sources());
    }

    private String shiftTimestamp(String timestamp, Duration shift) {
        return time.format(time.parseTimestamp(timestamp).plus(shift));
    }

    private void validateReadySnapshot(BriefingSnapshot snapshot) {
        try {
            if (!"ready".equals(snapshot.status())) {
                throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
            }
            if (!"morning".equals(snapshot.slot()) && !"evening".equals(snapshot.slot())) {
                throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
            }
            if (!time.isValidDate(snapshot.date())) {
                throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
            }
            time.parseTimestamp(snapshot.generatedAt());
            if (snapshot.headline() == null || snapshot.headline().isBlank()) {
                throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
            }
            if (snapshot.news() == null || snapshot.sources() == null) {
                throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
            }
            for (NewsItem item : snapshot.news()) {
                if (item == null || isBlank(item.title()) || isBlank(item.summary()) || isBlank(item.source())
                        || isBlank(item.url())) {
                    throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
                }
                time.parseTimestamp(item.publishedAt());
            }
            if (snapshot.weather() != null) {
                Weather w = snapshot.weather();
                time.parseTimestamp(w.updatedAt());
                if (w.aqiUpdatedAt() != null) {
                    time.parseTimestamp(w.aqiUpdatedAt());
                }
            }
            for (SourceStatus source : snapshot.sources()) {
                if (source == null || isBlank(source.name()) || source.status() == null) {
                    throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
                }
            }
        } catch (IllegalArgumentException e) {
            // Do not chain the cause: keep fixture failures free of raw parsing details.
            throw new FixtureUnavailableException(UNAVAILABLE_MESSAGE);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
