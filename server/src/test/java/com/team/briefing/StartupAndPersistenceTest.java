package com.team.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.team.briefing.domain.BriefingLatestData;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.domain.Todo;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.team.briefing.store.TodoRepository;
import com.team.briefing.service.BriefingQueryService;
import com.team.briefing.support.ContractFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Boots the real application (without the web server) to verify data directory creation,
 * Flyway migration, fixture seeding, restart persistence and fail-fast startup rules.
 */
class StartupAndPersistenceTest {

    private static final String TOKEN =
            "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

    @TempDir
    Path tempDir;

    private ConfigurableApplicationContext start(Path dataDir, String token, String... extraArgs) {
        List<String> args = new ArrayList<>();
        args.add("--briefing.data-dir=" + dataDir);
        args.add("--briefing.fixtures-dir=" + ContractFixtures.dataFixturesDir());
        args.add("--BRIEFING_LOCAL_TOKEN=" + (token == null ? "" : token));
        args.add("--briefing.scheduler.enabled=false");
        args.add("--spring.main.banner-mode=off");
        args.addAll(Arrays.asList(extraArgs));
        return new SpringApplicationBuilder(BriefingApplication.class)
                .web(WebApplicationType.NONE)
                .run(args.toArray(String[]::new));
    }

    private static String allMessages(Throwable throwable) {
        StringBuilder builder = new StringBuilder();
        Throwable current = throwable;
        while (current != null) {
            builder.append(current.getClass().getName()).append(": ").append(current.getMessage()).append('\n');
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return builder.toString();
    }

    private static JsonNode latestEnvelope(ConfigurableApplicationContext context) {
        BriefingLatestData data = context.getBean(BriefingQueryService.class).getLatest();
        ObjectMapper mapper = context.getBean(ObjectMapper.class);
        try {
            // Serialize and re-parse to inspect the JSON wire representation.
            ObjectNode envelope = mapper.createObjectNode();
            envelope.put("schema_version", 1);
            envelope.set("data", mapper.readTree(mapper.writeValueAsString(data)));
            envelope.putNull("error");
            return envelope;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void freshStartupCreatesDataDirMigratesAndSeedsFixture() throws Exception {
        Path dataDir = tempDir.resolve("nested").resolve("briefing-state");
        assertFalse(Files.exists(dataDir));

        try (ConfigurableApplicationContext context = start(dataDir, TOKEN)) {
            assertTrue(Files.isDirectory(dataDir), "data dir must be created on startup");
            assertTrue(Files.isRegularFile(dataDir.resolve("data.db")), "SQLite database file must exist");
            assertTrue(Files.size(dataDir.resolve("data.db")) > 0);

            assertEquals(1L, context.getBean(BriefingRepository.class).count());
            assertEquals(0L, context.getBean(BriefingVersionRepository.class).count());
            assertEquals(1L, context.getBean(JobRepository.class).count());

            GenerationJob seededJob = context.getBean(JobRepository.class).findLatest().orElseThrow();
            assertEquals("2026-12-29", seededJob.date());
            assertEquals("morning", seededJob.slot());
            assertEquals("schedule", seededJob.trigger());
            assertEquals("succeeded", seededJob.status());
            assertEquals("2026-12-29T08:00:31+08:00", seededJob.createdAt());
            assertEquals("2026-12-29T08:00:31+08:00", seededJob.finishedAt());
            assertNull(seededJob.error());

            JsonNode envelope = latestEnvelope(context);
            ContractFixtures.assertValid("briefingLatestResponse", envelope);
            assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
            assertEquals(ContractFixtures.fixture("briefing-latest.ready.json"), envelope);

            // Schema history table exists and has V1 applied.
            Integer applied = context.getBean(org.springframework.jdbc.core.JdbcTemplate.class).queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1", Integer.class);
            assertEquals(1, applied);
        }
    }

    @Test
    void todosAndBriefingSurviveRestartAndInterruptedJobsAreRecovered() {
        Path dataDir = tempDir.resolve("state");

        Todo created;
        long orphanJobId;
        try (ConfigurableApplicationContext context = start(dataDir, TOKEN)) {
            TodoRepository todos = context.getBean(TodoRepository.class);
            long id = todos.insert("持久化待办", "2026-12-30", "2026-12-29T10:00:00.000+08:00");
            created = todos.findById(id).orElseThrow();

            // Simulate a job left active by an abrupt shutdown.
            orphanJobId = context.getBean(JobRepository.class)
                    .insertQueued("2026-12-29", null, "manual", "2026-12-29T23:00:00.000+08:00");
        }

        try (ConfigurableApplicationContext context = start(dataDir, TOKEN)) {
            TodoRepository todos = context.getBean(TodoRepository.class);
            List<Todo> all = todos.findAll();
            assertEquals(1, all.size());
            assertEquals(created, all.get(0));

            BriefingRepository briefings = context.getBean(BriefingRepository.class);
            assertEquals(1L, briefings.count(), "existing database must not be re-seeded");

            JobRepository jobs = context.getBean(JobRepository.class);
            assertEquals(2L, jobs.count());
            assertFalse(jobs.existsActive(), "restart must release any stale generation lock");
            GenerationJob recovered = jobs.findById(orphanJobId).orElseThrow();
            assertEquals("failed", recovered.status());
            assertNotNull(recovered.finishedAt());
            assertFalse(recovered.error().isBlank());

            JsonNode envelope = latestEnvelope(context);
            ContractFixtures.assertValid("briefingLatestResponse", envelope);
            assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
            JsonNode data = envelope.get("data");
            assertEquals(ContractFixtures.fixture("briefing-latest.ready.json").get("data").get("briefing"),
                    data.get("briefing"));
            assertTrue(data.get("is_stale").asBoolean());
            assertEquals("failed", data.get("last_attempt").get("status").asText());

            // Data written after the restart also persists.
            todos.insert("重启后的待办", null, "2026-12-29T11:00:00.000+08:00");
        }

        try (ConfigurableApplicationContext context = start(dataDir, TOKEN)) {
            List<Todo> all = context.getBean(TodoRepository.class).findAll();
            assertEquals(2, all.size());
            assertEquals("持久化待办", all.get(0).text());
            assertEquals("重启后的待办", all.get(1).text());
            assertEquals(1L, context.getBean(BriefingRepository.class).count());
        }
    }

    @Test
    void databaseWithOnlyJobsIsNotEmptyAndIsNotSeeded() {
        Path dataDir = tempDir.resolve("only-jobs");
        try (ConfigurableApplicationContext context = start(dataDir, TOKEN)) {
            org.springframework.jdbc.core.JdbcTemplate jdbc =
                    context.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            jdbc.update("DELETE FROM briefing_versions");
            jdbc.update("DELETE FROM generation_jobs");
            jdbc.update("DELETE FROM briefings");
            context.getBean(JobRepository.class).insert(new GenerationJob(
                    0L, "2026-12-29", "morning", "catchup", "failed",
                    "2026-12-29T08:00:00+08:00", "2026-12-29T08:05:02+08:00", "boom"));
        }
        try (ConfigurableApplicationContext context = start(dataDir, TOKEN)) {
            assertEquals(0L, context.getBean(BriefingRepository.class).count());
            assertEquals(1L, context.getBean(JobRepository.class).count());
            JsonNode envelope = latestEnvelope(context);
            ContractFixtures.assertValid("briefingLatestResponse", envelope);
            assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
            assertTrue(envelope.get("data").get("briefing").isNull());
            assertFalse(envelope.get("data").get("is_stale").asBoolean());
            assertEquals("failed", envelope.get("data").get("last_attempt").get("status").asText());
        }
    }

    @Test
    void startupFailsWhenTokenIsMissingOrMalformed() {
        Path dataDirMissing = tempDir.resolve("missing-token");
        Exception missing = assertThrows(Exception.class, () -> start(dataDirMissing, null));
        assertTrue(allMessages(missing).contains("BRIEFING_LOCAL_TOKEN"),
                "startup failure must mention BRIEFING_LOCAL_TOKEN: " + allMessages(missing));

        Path dataDirMalformed = tempDir.resolve("bad-token");
        String malformed = "Not-A-Valid-Token-12345";
        Exception bad = assertThrows(Exception.class, () -> start(dataDirMalformed, malformed));
        String messages = allMessages(bad);
        assertTrue(messages.contains("BRIEFING_LOCAL_TOKEN"), messages);
        assertFalse(messages.contains(malformed), "startup error must not echo the token value");

        String uppercase = TOKEN.toUpperCase();
        Exception upper = assertThrows(Exception.class, () -> start(tempDir.resolve("upper-token"), uppercase));
        assertFalse(allMessages(upper).contains(uppercase), "startup error must not echo the token value");
    }

    @Test
    void onlineModeStartsWithoutSeedingFixture() {
        Path dataDir = tempDir.resolve("online-mode");
        try (ConfigurableApplicationContext context = start(dataDir, TOKEN, "--briefing.offline=false")) {
            assertFalse(context.getBean(com.team.briefing.config.BriefingProperties.class).isOffline(),
                    "online mode must be active");
            // Fresh online database: no fixture seeding, even though a fixture file exists.
            assertEquals(0L, context.getBean(BriefingRepository.class).count());
            assertEquals(0L, context.getBean(BriefingVersionRepository.class).count());
            assertEquals(0L, context.getBean(JobRepository.class).count());

            JsonNode envelope = latestEnvelope(context);
            ContractFixtures.assertValid("briefingLatestResponse", envelope);
            assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
            assertEquals(ContractFixtures.fixture("briefing-latest.empty.json"), envelope);
        }
    }

    @Test
    void startupFailsWhenFreshDatabaseHasNoFixture() {
        Path emptyFixtures = tempDir.resolve("empty-fixtures");
        try {
            Files.createDirectories(emptyFixtures);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        Exception error = assertThrows(Exception.class, () -> {
            List<String> args = new ArrayList<>();
            args.add("--briefing.data-dir=" + tempDir.resolve("no-fixture-data"));
            args.add("--briefing.fixtures-dir=" + emptyFixtures);
            args.add("--BRIEFING_LOCAL_TOKEN=" + TOKEN);
            args.add("--briefing.scheduler.enabled=false");
            args.add("--spring.main.banner-mode=off");
            new SpringApplicationBuilder(BriefingApplication.class)
                    .web(WebApplicationType.NONE)
                    .run(args.toArray(String[]::new));
        });
        String messages = allMessages(error);
        assertTrue(messages.contains("离线示例数据"), messages);
        assertFalse(messages.contains(TOKEN), "startup error must not contain the token");
    }
}
