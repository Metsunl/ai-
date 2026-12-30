package com.team.briefing.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.domain.NewsItem;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.team.briefing.support.ContractFixtures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Direct GenerationService tests for automatic vs manual persistence, tokens, failure
 * preservation, idempotent retry rows and JSONL run log fields/privacy.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(GenerationServiceTest.TestConfig.class)
class GenerationServiceTest {

    private static final String TOKEN =
            "8888888888888888888888888888888888888888888888888888888888888888";
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-gen-service-");
    private static final Path LOGS_DIR = ContractFixtures.createTempDir("briefing-gen-service-logs-");

    static class TestGenerator implements ManualBriefingGenerator {
        private final TimeService time;
        private volatile RuntimeException failure;
        private volatile Integer tokens = 42;

        TestGenerator(TimeService time) {
            this.time = time;
        }

        @Override
        public GenerationResult generate(Instant now, String slot) {
            if (failure != null) {
                throw failure;
            }
            String suffix = slot == null ? "manual" : slot;
            List<NewsItem> news = List.of(new NewsItem(
                    "标题-" + suffix,
                    "摘要",
                    "来源",
                    "https://example.com/news",
                    time.format(now.minus(60, ChronoUnit.SECONDS))));
            List<SourceStatus> sources = List.of(new SourceStatus("来源", "ok", 1, null));
            BriefingSnapshot snapshot = new BriefingSnapshot(
                    time.businessDate(now),
                    slot,
                    "ready",
                    time.format(now),
                    null,
                    "头条-" + suffix,
                    news,
                    sources);
            return new GenerationResult(snapshot, tokens, 3, 2, sources);
        }

        void setFailure(RuntimeException failure) {
            this.failure = failure;
        }

        void setTokens(Integer tokens) {
            this.tokens = tokens;
        }
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        TestGenerator testGenerator(TimeService time) {
            return new TestGenerator(time);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("briefing.data-dir", DATA_DIR::toString);
        registry.add("briefing.logs-dir", LOGS_DIR::toString);
        registry.add("briefing.fixtures-dir", () -> ContractFixtures.dataFixturesDir().toString());
        registry.add("BRIEFING_LOCAL_TOKEN", () -> TOKEN);
        registry.add("briefing.offline", () -> "false");
        registry.add("briefing.llm.enabled", () -> "false");
        registry.add("briefing.scheduler.enabled", () -> "false");
    }

    @Autowired
    private GenerationService generationService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private BriefingRepository briefingRepository;
    @Autowired
    private BriefingVersionRepository versionRepository;
    @Autowired
    private TestGenerator generator;
    @Autowired
    private TimeService time;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        generator.setFailure(null);
        generator.setTokens(42);
        jdbc.update("DELETE FROM todos");
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        ContractFixtures.deleteRecursively(LOGS_DIR);
    }

    private String today() {
        return time.businessDate(time.now());
    }

    private String nowText() {
        return time.format(time.now());
    }

    private long queueManual() {
        return jobRepository.insertQueued(today(), null, "manual", nowText());
    }

    private long queueAuto(String slot, String trigger) {
        return jobRepository.insertQueued(today(), slot, trigger, nowText());
    }

    private List<JsonNode> logLines() throws IOException {
        List<JsonNode> lines = new ArrayList<>();
        if (!Files.isDirectory(LOGS_DIR)) {
            return lines;
        }
        try (var stream = Files.list(LOGS_DIR)) {
            for (Path file : stream.filter(p -> p.getFileName().toString().startsWith("run-")).sorted().toList()) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) {
                        lines.add(ContractFixtures.parse(line));
                    }
                }
            }
        }
        return lines;
    }

    @Test
    void autoSuccessWritesBriefingReadyWithTokensAndNoVersion() throws Exception {
        long jobId = queueAuto("morning", "schedule");
        generationService.executeJob(jobId);

        GenerationJob job = jobRepository.findById(jobId).orElseThrow();
        assertEquals("succeeded", job.status());
        assertEquals("schedule", job.trigger());
        assertEquals("morning", job.slot());
        assertNotNull(job.finishedAt());

        BriefingRepository.SnapshotRow row = briefingRepository
                .findByDateAndSlot(today(), "morning").orElseThrow();
        assertEquals("ready", row.status());
        assertEquals("42", row.tokens());
        assertNull(row.lastError());
        assertNotNull(row.generatedAt());
        assertTrue(row.payload().contains("头条-morning"));
        assertEquals(1L, briefingRepository.count());
        assertEquals(0L, versionRepository.count());

        List<JsonNode> lines = logLines();
        assertEquals(1, lines.size());
        JsonNode line = lines.get(0);
        assertEquals("succeeded", line.get("status").asText());
        assertEquals("schedule", line.get("trigger").asText());
        assertEquals("morning", line.get("slot").asText());
        assertEquals(42, line.get("tokens").asInt());
        assertEquals(3, line.get("raw_items").asInt());
        assertEquals(2, line.get("deduped_items").asInt());
        assertEquals(1, line.get("news_count").asInt());
        assertEquals("来源", line.get("sources").get(0).get("name").asText());
        assertEquals("ok", line.get("sources").get(0).get("status").asText());
        assertEquals(1, line.get("sources").get(0).get("items").asInt());
        assertTrue(line.get("sources").get(0).get("error").isNull());
        assertTrue(line.get("duration_ms").asLong() >= 0);
        assertTrue(line.get("error").isNull());
    }

    @Test
    void manualSuccessWritesVersionWithTokensAndNoBriefingRow() {
        long jobId = queueManual();
        generationService.executeJob(jobId);

        assertEquals("succeeded", jobRepository.findById(jobId).orElseThrow().status());
        assertEquals(0L, briefingRepository.count());
        assertEquals(1L, versionRepository.count());
        long versionId = jdbc.queryForObject(
                "SELECT id FROM briefing_versions ORDER BY id DESC LIMIT 1", Long.class);
        BriefingVersionRepository.VersionRow row = versionRepository.findById(versionId).orElseThrow();
        assertEquals(jobId, row.jobId());
        assertEquals("ready", row.status());
        assertEquals("42", row.tokens());
        assertNull(row.lastError());
        assertTrue(row.payload().contains("头条-manual"));
        assertTrue(row.payload().contains("\"slot\":null"));
    }

    @Test
    void autoFailureMarksBriefingFailedWithSafeErrorAndStats() throws Exception {
        generator.setFailure(new GenerationException("AI 摘要生成失败", new GenerationStats(
                5, 3, 0, List.of(new SourceStatus("A", "ok", 2, null),
                        new SourceStatus("B", "error", null, "timeout")))));
        long jobId = queueAuto("evening", "catchup");
        generationService.executeJob(jobId);

        GenerationJob job = jobRepository.findById(jobId).orElseThrow();
        assertEquals("failed", job.status());
        assertEquals("AI 摘要生成失败", job.error());
        assertNotNull(job.finishedAt());

        BriefingRepository.SnapshotRow row = briefingRepository
                .findByDateAndSlot(today(), "evening").orElseThrow();
        assertEquals("failed", row.status());
        assertEquals("AI 摘要生成失败", row.lastError());
        assertNull(row.generatedAt());
        assertNull(row.payload());
        assertNull(row.tokens());
        assertEquals(0L, versionRepository.count());
        assertEquals(1L, briefingRepository.count());
        Long generating = jdbc.queryForObject(
                "SELECT COUNT(*) FROM briefings WHERE status = 'generating'", Long.class);
        assertEquals(0L, generating);

        List<JsonNode> lines = logLines();
        assertEquals(1, lines.size());
        JsonNode line = lines.get(0);
        assertEquals("failed", line.get("status").asText());
        assertEquals("catchup", line.get("trigger").asText());
        assertEquals("evening", line.get("slot").asText());
        assertTrue(line.get("tokens").isNull());
        assertEquals(5, line.get("raw_items").asInt());
        assertEquals(3, line.get("deduped_items").asInt());
        assertEquals(0, line.get("news_count").asInt());
        assertEquals(2, line.get("sources").size());
        assertEquals("AI 摘要生成失败", line.get("error").asText());
    }

    @Test
    void autoFailurePreservesExistingReadySnapshot() {
        long first = queueAuto("morning", "schedule");
        generationService.executeJob(first);
        BriefingRepository.SnapshotRow before = briefingRepository
                .findByDateAndSlot(today(), "morning").orElseThrow();
        assertEquals("ready", before.status());

        generator.setFailure(new GenerationException("AI 摘要生成失败",
                new GenerationStats(1, 1, 0, List.of())));
        long second = queueAuto("morning", "catchup");
        generationService.executeJob(second);

        assertEquals("failed", jobRepository.findById(second).orElseThrow().status());
        assertEquals(1L, briefingRepository.count());
        BriefingRepository.SnapshotRow after = briefingRepository
                .findByDateAndSlot(today(), "morning").orElseThrow();
        assertEquals(before.id(), after.id());
        assertEquals("ready", after.status());
        assertEquals(before.payload(), after.payload());
        assertEquals(before.generatedAt(), after.generatedAt());
        assertEquals("42", after.tokens());
        assertNull(after.lastError());
        assertEquals(0L, versionRepository.count());
    }

    @Test
    void autoRetryAfterFailureUpdatesSameBriefingRow() throws Exception {
        generator.setFailure(new GenerationException("AI 摘要生成失败",
                new GenerationStats(3, 2, 0, List.of())));
        long first = queueAuto("morning", "catchup");
        generationService.executeJob(first);
        BriefingRepository.SnapshotRow failed = briefingRepository
                .findByDateAndSlot(today(), "morning").orElseThrow();
        assertEquals("failed", failed.status());
        long rowId = failed.id();

        Thread.sleep(5);
        generator.setFailure(null);
        long second = queueAuto("morning", "catchup");
        generationService.executeJob(second);

        assertEquals("succeeded", jobRepository.findById(second).orElseThrow().status());
        assertEquals(1L, briefingRepository.count());
        BriefingRepository.SnapshotRow ready = briefingRepository
                .findByDateAndSlot(today(), "morning").orElseThrow();
        assertEquals(rowId, ready.id());
        assertEquals("ready", ready.status());
        assertEquals("42", ready.tokens());
        assertNull(ready.lastError());
        assertNotNull(ready.payload());
        assertEquals(2L, jobRepository.count());
    }

    @Test
    void autoEnqueueSkipsReadyRecordAndActiveManualJob() {
        long autoJob = queueAuto("morning", "schedule");
        generationService.executeJob(autoJob);
        long jobsAfterReady = jobRepository.count();

        Optional<GenerationJob> skippedReady = generationService.tryEnqueueAuto(
                "morning", "catchup", time.now());
        assertTrue(skippedReady.isEmpty());
        assertEquals(jobsAfterReady, jobRepository.count());

        jdbc.update("DELETE FROM briefings");
        jdbc.update("DELETE FROM generation_jobs");
        long activeManual = jobRepository.insertQueued(today(), null, "manual", nowText());
        long countBefore = jobRepository.count();
        Optional<GenerationJob> skippedActive = generationService.tryEnqueueAuto(
                "evening", "schedule", time.now());
        assertTrue(skippedActive.isEmpty());
        assertEquals(countBefore, jobRepository.count());
        assertEquals("queued", jobRepository.findById(activeManual).orElseThrow().status());
    }

    @Test
    void failureLogIsAppendedAndNeverLeaksSensitiveDetails() throws Exception {
        long first = queueManual();
        generationService.executeJob(first);

        generator.setFailure(new IllegalStateException(
                "C:\\secret\\path token=SECRET_TOKEN_VALUE https://example.com/leak 标题"));
        long second = queueAuto("morning", "schedule");
        generationService.executeJob(second);

        GenerationJob failedJob = jobRepository.findById(second).orElseThrow();
        assertEquals("failed", failedJob.status());
        assertEquals("生成失败，请稍后重试", failedJob.error());
        assertFalse(failedJob.error().contains("secret"));
        assertFalse(failedJob.error().contains("SECRET_TOKEN_VALUE"));
        BriefingRepository.SnapshotRow failedRow = briefingRepository
                .findByDateAndSlot(today(), "morning").orElseThrow();
        assertEquals("failed", failedRow.status());
        assertEquals("生成失败，请稍后重试", failedRow.lastError());

        String expectedFile = "run-" + time.businessDate(time.now()) + ".jsonl";
        try (var stream = Files.list(LOGS_DIR)) {
            List<String> names = stream.map(p -> p.getFileName().toString()).toList();
            assertTrue(names.contains(expectedFile), "expected " + expectedFile + " in " + names);
        }
        List<String> rawLines = new ArrayList<>();
        try (var stream = Files.list(LOGS_DIR)) {
            for (Path file : stream.sorted().toList()) {
                rawLines.addAll(Files.readAllLines(file, StandardCharsets.UTF_8));
            }
        }
        assertEquals(2, rawLines.size(), "success and failure must append two JSONL lines");
        String raw = String.join("\n", rawLines);
        for (String secret : List.of("C:\\secret", "SECRET_TOKEN_VALUE", "https://example.com",
                "标题-manual", "标题-morning", "摘要", "头条")) {
            assertFalse(raw.contains(secret), "run log must not contain: " + secret);
        }
        List<JsonNode> lines = logLines();
        assertEquals("succeeded", lines.get(0).get("status").asText());
        assertEquals(42, lines.get(0).get("tokens").asInt());
        assertEquals("failed", lines.get(1).get("status").asText());
        assertEquals("生成失败，请稍后重试", lines.get(1).get("error").asText());
        assertTrue(lines.get(1).get("tokens").isNull());
        assertTrue(lines.get(1).get("duration_ms").asLong() >= 0);
        // Token from the first line comes from the generator result, not from the log file.
        assertFalse(raw.contains(TOKEN), "local API token must never be logged");
    }
}
