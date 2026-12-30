package com.team.briefing.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Shared test support: loads the frozen contract schema and fixtures from
 * {@code contract/} and validates JSON responses against {@code $defs/*} with
 * Draft 2020-12 and format assertions enabled.
 */
public final class ContractFixtures {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIMESTAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").withZone(BUSINESS_ZONE);

    private static final Path REPO_ROOT = locateRepoRoot();
    private static final JsonNode SCHEMA_ROOT = readJson(REPO_ROOT.resolve("contract/schemas/v1.schema.json"));
    private static final JsonSchemaFactory SCHEMA_FACTORY =
            JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    private static final SchemaValidatorsConfig VALIDATOR_CONFIG =
            SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
    private static final Map<String, JsonSchema> VALIDATORS = new ConcurrentHashMap<>();

    private ContractFixtures() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static Path repoRoot() {
        return REPO_ROOT;
    }

    public static Path contractFixturesDir() {
        return REPO_ROOT.resolve("contract").resolve("fixtures");
    }

    public static Path dataFixturesDir() {
        return REPO_ROOT.resolve("data").resolve("fixtures");
    }

    public static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON: " + json, e);
        }
    }

    public static JsonNode fixture(String name) {
        return readJson(contractFixturesDir().resolve(name));
    }

    public static JsonNode readJson(Path file) {
        try {
            return MAPPER.readTree(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + file, e);
        }
    }

    public static Path createTempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // Best-effort cleanup of temp directories.
        }
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("contract/schemas/v1.schema.json"))
                    && Files.isRegularFile(current.resolve("data/fixtures/briefing-latest.json"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Cannot locate repository root containing contract/schemas/v1.schema.json");
    }

    private static JsonSchema validator(String definition) {
        return VALIDATORS.computeIfAbsent(definition, def -> {
            ObjectNode wrapper = MAPPER.createObjectNode();
            wrapper.put("$schema", "https://json-schema.org/draft/2020-12/schema");
            wrapper.put("$ref", "#/$defs/" + def);
            wrapper.set("$defs", SCHEMA_ROOT.get("$defs"));
            return SCHEMA_FACTORY.getSchema(wrapper, VALIDATOR_CONFIG);
        });
    }

    public static void assertValid(String definition, JsonNode node) {
        Set<ValidationMessage> errors = validator(definition).validate(node);
        if (!errors.isEmpty()) {
            String message = errors.stream().map(ValidationMessage::getMessage).collect(Collectors.joining("\n"));
            throw new AssertionError("JSON does not satisfy $defs/" + definition + ":\n" + message + "\nvalue: " + node);
        }
    }

    public static void assertValid(String definition, String json) {
        assertValid(definition, parse(json));
    }

    public static void assertInvalid(String definition, JsonNode node) {
        Set<ValidationMessage> errors = validator(definition).validate(node);
        if (errors.isEmpty()) {
            throw new AssertionError("JSON unexpectedly satisfies $defs/" + definition + ": " + node);
        }
    }

    public static Instant instant(String timestamp) {
        return OffsetDateTime.parse(timestamp).toInstant();
    }

    public static String formatInstant(Instant instant) {
        return TIMESTAMP_FORMATTER.format(instant);
    }

    /** Mirrors the cross-field latest semantics checked by contract/test/contract.test.mjs. */
    public static List<String> latestSemanticErrors(JsonNode data) {
        List<String> errors = new ArrayList<>();
        JsonNode briefing = data.get("briefing");
        boolean stale = data.get("is_stale").asBoolean();
        JsonNode lastAttempt = data.get("last_attempt");
        boolean hasBriefing = briefing != null && !briefing.isNull();
        boolean hasAttempt = lastAttempt != null && !lastAttempt.isNull();

        if (!hasBriefing && hasAttempt && "succeeded".equals(lastAttempt.get("status").asText())) {
            errors.add("没有成功快照但最近尝试为 succeeded");
        }
        if (hasBriefing && !hasAttempt) {
            errors.add("存在成功快照但缺少 last_attempt");
        }
        if (stale) {
            if (!hasBriefing) {
                errors.add("is_stale=true 但没有成功快照");
            } else if (!hasAttempt || !"failed".equals(lastAttempt.get("status").asText())) {
                errors.add("is_stale=true 但最近尝试不是 failed");
            } else if (!instant(briefing.get("generated_at").asText())
                    .isBefore(instant(lastAttempt.get("finished_at").asText()))) {
                errors.add("is_stale=true 但旧快照 generated_at 不早于失败尝试 finished_at");
            }
        }
        if (hasBriefing && hasAttempt && "failed".equals(lastAttempt.get("status").asText())) {
            if (!stale) {
                errors.add("旧快照 + 最近尝试失败时必须 is_stale=true");
            }
            if (!instant(lastAttempt.get("finished_at").asText())
                    .isAfter(instant(briefing.get("generated_at").asText()))) {
                errors.add("失败尝试 finished_at 必须晚于旧快照 generated_at");
            }
        }
        if (hasBriefing) {
            errors.addAll(snapshotTimeWindowErrors(briefing));
        }
        return errors;
    }

    /** Mirrors the content time window rule from contract README 3.3. */
    public static List<String> snapshotTimeWindowErrors(JsonNode briefing) {
        List<String> errors = new ArrayList<>();
        if (briefing == null || briefing.isNull()) {
            return errors;
        }
        Instant generated = instant(briefing.get("generated_at").asText());
        Instant start;
        if ("evening".equals(briefing.get("slot").asText())) {
            start = LocalDate.parse(briefing.get("date").asText())
                    .atTime(8, 0).atZone(BUSINESS_ZONE).toInstant();
        } else {
            start = generated.minus(Duration.ofHours(12));
        }
        for (JsonNode item : briefing.get("news")) {
            Instant published = instant(item.get("published_at").asText());
            if (published.isBefore(start) || published.isAfter(generated)) {
                errors.add(item.get("title").asText() + " 的 published_at 超出时间窗");
            }
        }
        return errors;
    }

    /** True when the string is a contract timestamp: +08:00 offset, ISO-8601. */
    public static boolean isOffsetTimestamp(String value) {
        return value != null
                && value.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?\\+08:00$")
                && !value.isEmpty();
    }

    @SuppressWarnings("unused")
    private static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
