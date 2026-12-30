package com.team.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.team.briefing.domain.BriefingLatestData;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.team.briefing.store.TodoRepository;
import com.team.briefing.service.BriefingQueryService;
import com.team.briefing.support.ContractFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Repository/service level tests for the latest-snapshot selection rules and the
 * generating/failed/running state matrix, without going through HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class BriefingLatestRulesTest {

    private static final String TOKEN =
            "2222222222222222222222222222222222222222222222222222222222222222";
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-latest-rules-");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("briefing.data-dir", DATA_DIR::toString);
        registry.add("briefing.fixtures-dir", () -> ContractFixtures.dataFixturesDir().toString());
        registry.add("BRIEFING_LOCAL_TOKEN", () -> TOKEN);
        registry.add("briefing.scheduler.enabled", () -> "false");
    }

    @Autowired
    private BriefingRepository briefingRepository;
    @Autowired
    private BriefingVersionRepository versionRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TodoRepository todoRepository;
    @Autowired
    private BriefingQueryService queryService;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void clearTables() {
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        jdbc.update("DELETE FROM todos");
    }

    // ------------------------------------------------------------------ helpers

    private static Instant ts(String value) {
        return ContractFixtures.instant(value);
    }

    /**
     * Builds a contract-valid snapshot derived from the shared fixtures, with all content
     * timestamps anchored to the requested generated_at so the time-window checks hold.
     */
    private JsonNode snapshotNode(String slot, String generatedAt, String headline) {
        JsonNode template = (slot == null
                ? ContractFixtures.fixture("briefing-latest.manual.json")
                : ContractFixtures.fixture("briefing-latest.ready.json")).get("data").get("briefing");
        ObjectNode node = (ObjectNode) template.deepCopy();
        if (slot == null) {
            node.putNull("slot");
        } else {
            node.put("slot", slot);
        }
        node.put("status", "ready");
        node.put("generated_at", generatedAt);
        node.put("date", generatedAt.substring(0, 10));
        node.put("headline", headline);
        Instant generated = ts(generatedAt);
        String publishedAt = ContractFixtures.formatInstant(generated.minus(Duration.ofHours(1)));
        for (JsonNode item : node.get("news")) {
            ((ObjectNode) item).put("published_at", publishedAt);
        }
        JsonNode weather = node.get("weather");
        if (weather != null && weather.isObject()) {
            ((ObjectNode) weather).put("updated_at", ContractFixtures.formatInstant(generated.minus(Duration.ofMinutes(5))));
            ((ObjectNode) weather).put("aqi_updated_at",
                    ContractFixtures.formatInstant(generated.minus(Duration.ofMinutes(3))));
        }
        return node;
    }

    private long insertAuto(String slot, String generatedAt, String headline) {
        JsonNode snapshot = snapshotNode(slot, generatedAt, headline);
        return briefingRepository.insert(new BriefingRepository.SnapshotRow(
                0L, snapshot.get("date").asText(), slot, "ready", generatedAt, snapshot.toString(),
                null, null));
    }

    private long insertManual(String generatedAt, String headline, Long jobId) {
        JsonNode snapshot = snapshotNode(null, generatedAt, headline);
        return versionRepository.insert(new BriefingVersionRepository.VersionRow(
                0L, jobId, "ready", generatedAt, snapshot.toString(), null, null));
    }

    private long insertSucceededJob(String createdAt, String finishedAt, String trigger, String slot) {
        return jobRepository.insert(new GenerationJob(
                0L, createdAt.substring(0, 10), slot, trigger, "succeeded", createdAt, finishedAt, null));
    }

    private JsonNode latestEnvelope() {
        BriefingLatestData data = queryService.getLatest();
        try {
            // Round-trip through JSON text, exactly like the HTTP layer, so assertions
            // compare the wire representation (numbers, nulls, omitted fields).
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.put("schema_version", 1);
            envelope.set("data", objectMapper.readTree(objectMapper.writeValueAsString(data)));
            envelope.putNull("error");
            return envelope;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Asserts schema + cross-field semantics and returns the data node. */
    private JsonNode assertLatestValid() {
        JsonNode envelope = latestEnvelope();
        ContractFixtures.assertValid("briefingLatestResponse", envelope);
        List<String> errors = ContractFixtures.latestSemanticErrors(envelope.get("data"));
        assertEquals(List.of(), errors, "latest semantic errors for " + envelope);
        return envelope.get("data");
    }

    private void assertLatestHeadline(String expectedHeadline) {
        JsonNode data = assertLatestValid();
        assertFalse(data.get("briefing").isNull(), "expected a briefing snapshot");
        assertEquals(expectedHeadline, data.get("briefing").get("headline").asText());
    }

    // ------------------------------------------------------------------ tests

    @Test
    void emptyDatabaseReturnsEmptyFixture() {
        JsonNode envelope = latestEnvelope();
        ContractFixtures.assertValid("briefingLatestResponse", envelope);
        assertEquals(ContractFixtures.fixture("briefing-latest.empty.json"), envelope);
    }

    @Test
    void selectionFollowsAutoThenManualThenAutoTimeline() {
        String morning = "2026-12-29T08:00:31+08:00";
        String manual = "2026-12-29T14:30:08+08:00";
        String evening = "2026-12-29T18:00:27+08:00";

        insertAuto("morning", morning, "自动晨报");
        insertSucceededJob(morning, morning, "schedule", "morning");
        JsonNode afterMorning = assertLatestValid();
        assertEquals("morning", afterMorning.get("briefing").get("slot").asText());
        assertEquals("自动晨报", afterMorning.get("briefing").get("headline").asText());
        assertEquals("2026-12-29", afterMorning.get("briefing").get("date").asText());
        assertFalse(afterMorning.get("is_stale").asBoolean());
        assertEquals("succeeded", afterMorning.get("last_attempt").get("status").asText());

        insertManual(manual, "手动刷新", null);
        insertSucceededJob(manual, manual, "manual", null);
        JsonNode afterManual = assertLatestValid();
        assertTrue(afterManual.get("briefing").get("slot").isNull());
        assertEquals("手动刷新", afterManual.get("briefing").get("headline").asText());
        assertEquals(manual, afterManual.get("briefing").get("generated_at").asText());
        assertEquals("succeeded", afterManual.get("last_attempt").get("status").asText());

        insertAuto("evening", evening, "自动晚报");
        insertSucceededJob(evening, evening, "schedule", "evening");
        JsonNode afterEvening = assertLatestValid();
        assertEquals("evening", afterEvening.get("briefing").get("slot").asText());
        assertEquals("自动晚报", afterEvening.get("briefing").get("headline").asText());
        assertEquals(evening, afterEvening.get("briefing").get("generated_at").asText());
        assertEquals("2026-12-29", afterEvening.get("briefing").get("date").asText());
        assertEquals("succeeded", afterEvening.get("last_attempt").get("status").asText());
    }

    @Test
    void tieBreaksPreferManualThenHigherIdWithinSameKind() {
        String noon = "2026-12-29T12:00:00+08:00";
        insertAuto("morning", noon, "auto-1");
        insertAuto("evening", noon, "auto-2");
        insertSucceededJob("2026-12-29T11:00:00+08:00", noon, "schedule", "morning");

        // Same generated_at, both automatic: higher id wins.
        assertLatestHeadline("auto-2");

        // Same generated_at, manual wins over automatic even though its id is smaller.
        insertManual(noon, "manual-1", null);
        assertLatestHeadline("manual-1");

        // Same kind, same generated_at: higher id wins.
        insertManual(noon, "manual-2", null);
        assertLatestHeadline("manual-2");

        // A later automatic snapshot beats the older manual one.
        String nextMorning = "2026-12-30T08:00:00+08:00";
        insertAuto("morning", nextMorning, "auto-next");
        assertLatestHeadline("auto-next");

        // At the later instant, a manual snapshot wins the tie again.
        insertManual(nextMorning, "manual-next", null);
        assertLatestHeadline("manual-next");

        // Millisecond precision is respected: one millisecond later wins.
        insertManual("2026-12-30T08:00:00.001+08:00", "manual-next-1ms", null);
        assertLatestHeadline("manual-next-1ms");
    }

    @Test
    void failedLatestAttemptKeepsOldSnapshotAndMarksStale() {
        String morning = "2026-12-29T08:00:31+08:00";
        long briefingId = insertAuto("morning", morning, "早报");
        String storedSnapshot = briefingRepository.findById(briefingId).orElseThrow().payload();
        insertSucceededJob(morning, morning, "schedule", "morning");

        String errorText = "LLM 返回无法解析，重试 1 次后失败";
        long failedJobId = jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "failed",
                "2026-12-29T18:30:00+08:00", "2026-12-29T18:35:02+08:00", errorText));

        JsonNode data = assertLatestValid();
        assertEquals(ContractFixtures.parse(storedSnapshot), data.get("briefing"));
        assertEquals(morning, data.get("briefing").get("generated_at").asText());
        assertTrue(data.get("is_stale").asBoolean());
        assertEquals("failed", data.get("last_attempt").get("status").asText());
        assertEquals("2026-12-29T18:35:02+08:00", data.get("last_attempt").get("finished_at").asText());
        assertEquals(errorText, data.get("last_attempt").get("error").asText());
        // The failed attempt did not add or overwrite snapshots.
        assertEquals(1L, briefingRepository.count());
        assertEquals(0L, versionRepository.count());
        assertTrue(jobRepository.findById(failedJobId).isPresent());

        // Tie on created_at: the higher job id wins, so a later-id success hides staleness.
        insertSucceededJob("2026-12-29T18:30:00+08:00", "2026-12-29T18:40:00+08:00", "manual", null);
        JsonNode afterTie = assertLatestValid();
        assertFalse(afterTie.get("is_stale").asBoolean());
        assertEquals("succeeded", afterTie.get("last_attempt").get("status").asText());
        assertEquals("2026-12-29T18:40:00+08:00", afterTie.get("last_attempt").get("finished_at").asText());
        assertTrue(afterTie.get("last_attempt").get("error").isNull());

        // A newer failed attempt flips staleness back on without touching the snapshot.
        jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "failed",
                "2026-12-29T19:00:00+08:00", "2026-12-29T19:00:05+08:00", "timeout"));
        JsonNode staleAgain = assertLatestValid();
        assertTrue(staleAgain.get("is_stale").asBoolean());
        assertEquals(ContractFixtures.parse(storedSnapshot), staleAgain.get("briefing"));
    }

    @Test
    void runningAttemptWithOldSnapshotIsNotStale() {
        String morning = "2026-12-29T08:00:31+08:00";
        insertAuto("morning", morning, "早报");
        insertSucceededJob(morning, morning, "schedule", "morning");
        jobRepository.insertQueued("2026-12-29", null, "manual", "2026-12-29T14:30:00+08:00");

        JsonNode data = assertLatestValid();
        assertEquals("早报", data.get("briefing").get("headline").asText());
        assertEquals(morning, data.get("briefing").get("generated_at").asText());
        assertFalse(data.get("is_stale").asBoolean());
        assertEquals("queued", data.get("last_attempt").get("status").asText());
        assertTrue(data.get("last_attempt").get("finished_at").isNull());
        assertTrue(data.get("last_attempt").get("error").isNull());

        long activeId = jobRepository.findLatest().orElseThrow().id();
        assertEquals(1, jobRepository.markRunning(activeId));
        JsonNode running = assertLatestValid();
        assertEquals("running", running.get("last_attempt").get("status").asText());
        assertFalse(running.get("is_stale").asBoolean());
        assertTrue(running.get("last_attempt").get("finished_at").isNull());
        assertTrue(running.get("last_attempt").get("error").isNull());
        assertEquals(morning, running.get("briefing").get("generated_at").asText());
    }

    @Test
    void failedAttemptWithoutSnapshotMatchesFixture() {
        jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "failed",
                "2026-12-29T08:00:00+08:00", "2026-12-29T08:05:02+08:00",
                "LLM 返回无法解析，重试 1 次后失败"));
        JsonNode envelope = latestEnvelope();
        ContractFixtures.assertValid("briefingLatestResponse", envelope);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
        assertEquals(ContractFixtures.fixture("briefing-latest.failed-no-snapshot.json"), envelope);
    }

    @Test
    void runningAttemptWithoutSnapshotMatchesFixture() {
        jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "running",
                "2026-12-29T14:30:00+08:00", null, null));
        JsonNode envelope = latestEnvelope();
        ContractFixtures.assertValid("briefingLatestResponse", envelope);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
        assertEquals(ContractFixtures.fixture("briefing-latest.running-no-snapshot.json"), envelope);
    }

    @Test
    void queuedAttemptWithoutSnapshotReturnsNullBriefing() {
        jobRepository.insertQueued("2026-12-29", null, "manual", "2026-12-29T14:31:00+08:00");
        JsonNode data = assertLatestValid();
        assertTrue(data.get("briefing").isNull());
        assertFalse(data.get("is_stale").asBoolean());
        assertEquals("queued", data.get("last_attempt").get("status").asText());
        assertTrue(data.get("last_attempt").get("finished_at").isNull());
        assertTrue(data.get("last_attempt").get("error").isNull());
    }

    @Test
    void nonReadyRowsAreNeverReturnedAsLatestSnapshot() {
        briefingRepository.insert(new BriefingRepository.SnapshotRow(
                0L, "2026-12-29", "evening", "failed", null, null, null, "boom"));
        versionRepository.insert(new BriefingVersionRepository.VersionRow(
                0L, null, "generating", null, null, null, null));
        // A ready row with no generated_at cannot occur through the app; storage CHECK blocks it.
        jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "failed",
                "2026-12-29T18:10:00+08:00", "2026-12-29T18:10:05+08:00", "boom"));

        JsonNode data = assertLatestValid();
        assertTrue(data.get("briefing").isNull());
        assertFalse(data.get("is_stale").asBoolean());
        assertEquals("failed", data.get("last_attempt").get("status").asText());
        assertEquals("boom", data.get("last_attempt").get("error").asText());
    }

    @Test
    void databaseConstraintsProtectStorageInvariants() {
        String t = "2026-12-29T12:00:00+08:00";
        insertAuto("morning", t, "a");
        // (date, slot) is unique for automatic briefings.
        assertThrows(DataAccessException.class, () -> insertAuto("morning", "2026-12-29T13:00:00+08:00", "b"));
        insertAuto("evening", t, "c");

        // Only one queued/running job may exist at a time.
        long queued1 = jobRepository.insertQueued("2026-12-29", null, "manual", t);
        assertThrows(DataAccessException.class,
                () -> jobRepository.insertQueued("2026-12-29", null, "manual", t));
        assertThrows(DataAccessException.class, () -> jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", "evening", "schedule", "running", t, null, null)));

        // Once the active job finishes, another one can be queued.
        assertEquals(1, jobRepository.markRunning(queued1));
        assertEquals(1, jobRepository.markSucceeded(queued1, "2026-12-29T12:00:05+08:00"));
        assertFalse(jobRepository.existsActive());
        long queued2 = jobRepository.insertQueued("2026-12-29", null, "manual", "2026-12-29T12:01:00+08:00");
        assertEquals(1, jobRepository.markFailed(queued2, "2026-12-29T12:01:05+08:00", "fail"));
        assertFalse(jobRepository.existsActive());

        // trigger/slot and status field combinations are enforced.
        assertThrows(DataAccessException.class, () -> jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", "morning", "manual", "queued", t, null, null)));
        assertThrows(DataAccessException.class, () -> jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "schedule", "queued", t, null, null)));
        assertThrows(DataAccessException.class, () -> jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", "morning", "schedule", "succeeded", t, null, null)));
        assertThrows(DataAccessException.class, () -> jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "failed", t, "2026-12-29T12:05:00+08:00", "  ")));
        assertThrows(DataAccessException.class, () -> jobRepository.insert(new GenerationJob(
                0L, "2026-12-29", null, "manual", "queued", t, "2026-12-29T12:05:00+08:00", null)));

        // Briefings / versions require ready rows to carry generated_at + payload and failed
        // rows to carry a non-blank last_error.
        assertThrows(DataAccessException.class, () -> briefingRepository.insert(
                new BriefingRepository.SnapshotRow(0L, "2026-12-30", "morning", "failed", null, null, null, "  ")));
        assertThrows(DataAccessException.class, () -> briefingRepository.insert(
                new BriefingRepository.SnapshotRow(0L, "2026-12-30", "evening", "ready", t, null, null, null)));
        String manualPayload = snapshotNode(null, t, "x").toString();
        assertThrows(DataAccessException.class, () -> versionRepository.insert(
                new BriefingVersionRepository.VersionRow(0L, null, "ready", null, manualPayload, null, null)));
        assertThrows(DataAccessException.class, () -> versionRepository.insert(
                new BriefingVersionRepository.VersionRow(0L, null, "ready", t, null, null, null)));
        assertThrows(DataAccessException.class, () -> versionRepository.insert(
                new BriefingVersionRepository.VersionRow(0L, null, "failed", t, null, null, " ")));
        long versionId = versionRepository.insert(
                new BriefingVersionRepository.VersionRow(0L, null, "ready", t, manualPayload, null, null));
        assertTrue(versionRepository.findById(versionId).isPresent());
        // A populated job reference must exist (foreign keys are enforced).
        assertThrows(DataAccessException.class, () -> versionRepository.insert(
                new BriefingVersionRepository.VersionRow(0L, 999_999L, "ready", t, manualPayload, null, null)));

        // Todos reject blank text at the storage layer as well.
        assertThrows(DataAccessException.class, () -> todoRepository.insert("   ", null, t));
        long todoId = todoRepository.insert("有效待办", "2026-12-29", t);
        assertNotNull(todoRepository.findById(todoId).orElse(null));
    }

    @Test
    void schemaMatchesFinalTableLayout() {
        assertEquals(List.of("id", "date", "slot", "status", "generated_at", "payload", "tokens", "last_error"),
                columnsOf("briefings"));
        assertEquals(List.of("id", "job_id", "status", "generated_at", "payload", "tokens", "last_error"),
                columnsOf("briefing_versions"));
        assertEquals(List.of("id", "date", "slot", "trigger", "status", "created_at", "finished_at", "error"),
                columnsOf("generation_jobs"));
        assertEquals(List.of("id", "text", "done", "due_date", "created_at", "updated_at"),
                columnsOf("todos"));

        // payload stores the serialized snapshot; tokens is NULL in 8.2 (no LLM call).
        String t = "2026-12-29T08:00:31+08:00";
        JsonNode snapshot = snapshotNode("morning", t, "布局校验");
        long id = briefingRepository.insert(new BriefingRepository.SnapshotRow(
                0L, "2026-12-29", "morning", "ready", t, snapshot.toString(), null, null));
        BriefingRepository.SnapshotRow row = briefingRepository.findById(id).orElseThrow();
        assertEquals("2026-12-29", row.date());
        assertEquals("morning", row.slot());
        assertEquals("ready", row.status());
        assertEquals(t, row.generatedAt());
        assertEquals(snapshot, ContractFixtures.parse(row.payload()));
        assertNull(row.tokens());
        assertNull(row.lastError());

        long jobId = insertSucceededJob(t, t, "manual", null);
        long versionId = versionRepository.insert(new BriefingVersionRepository.VersionRow(
                0L, jobId, "ready", t, snapshot.toString(), null, null));
        BriefingVersionRepository.VersionRow version = versionRepository.findById(versionId).orElseThrow();
        assertEquals(jobId, version.jobId());
        assertEquals("ready", version.status());
        assertEquals(t, version.generatedAt());
        assertEquals(snapshot, ContractFixtures.parse(version.payload()));
        assertNull(version.tokens());
        assertNull(version.lastError());
    }

    private List<String> columnsOf(String table) {
        return jdbc.query("PRAGMA table_info(" + table + ")", (rs, rowNum) -> rs.getString("name"));
    }
}
