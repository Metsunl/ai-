package com.team.briefing.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.team.briefing.domain.GenerationJob;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.service.GenerationException;
import com.team.briefing.service.GenerationStats;
import com.team.briefing.service.TimeService;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.team.briefing.support.AutoTestGenerator;
import com.team.briefing.support.ContractFixtures;
import com.team.briefing.support.MutableClock;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
 * Scheduler integration tests with a controllable clock and generator: exact 08:00/18:00
 * triggers, hourly catch-up policy, lock/ready idempotency, failure retry updating the
 * same briefing row and non-competing hourly checks at 08:00/18:00.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(BriefingSchedulerIntegrationTest.TestConfig.class)
class BriefingSchedulerIntegrationTest {

    private static final String TOKEN =
            "9999999999999999999999999999999999999999999999999999999999999999";
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-scheduler-");
    private static final Path LOGS_DIR = ContractFixtures.createTempDir("briefing-scheduler-logs-");
    // 2026-12-29 07:00 Asia/Shanghai: startup catch-up has no due slot.
    private static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-12-28T23:00:00Z"));

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        TimeService timeService(MutableClock clock) {
            return new TimeService(clock);
        }

        @Bean
        @Primary
        AutoTestGenerator autoTestGenerator(TimeService time) {
            return new AutoTestGenerator(time);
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
        registry.add("briefing.scheduler.enabled", () -> "true");
    }

    @Autowired
    private BriefingScheduler scheduler;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private BriefingRepository briefingRepository;
    @Autowired
    private BriefingVersionRepository versionRepository;
    @Autowired
    private AutoTestGenerator generator;
    @Autowired
    private JdbcTemplate jdbc;

    private static Instant shanghai(String timestamp) {
        return java.time.OffsetDateTime.parse(timestamp).toInstant();
    }

    @BeforeEach
    void reset() {
        CLOCK.setInstant(shanghai("2026-12-29T07:00:00+08:00"));
        generator.setFailure(null);
        generator.setTokens(42);
        jdbc.update("DELETE FROM todos");
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        ContractFixtures.deleteRecursively(LOGS_DIR);
    }

    private GenerationJob awaitLatestTerminal() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var latest = jobRepository.findLatest();
            if (latest.isPresent()) {
                GenerationJob job = latest.get();
                if ("succeeded".equals(job.status()) || "failed".equals(job.status())) {
                    return job;
                }
            }
            Thread.sleep(20);
        }
        fail("generation job did not finish in time");
        return null;
    }

    @Test
    void scheduledSlotAt0800EnqueuesMorningScheduleAndSkipsWhenReady() throws Exception {
        CLOCK.setInstant(shanghai("2026-12-29T08:00:00+08:00"));
        scheduler.scheduledSlot();
        GenerationJob job = awaitLatestTerminal();

        assertEquals("schedule", job.trigger());
        assertEquals("morning", job.slot());
        assertEquals("2026-12-29", job.date());
        assertEquals("succeeded", job.status());
        BriefingRepository.SnapshotRow row = briefingRepository
                .findByDateAndSlot("2026-12-29", "morning").orElseThrow();
        assertEquals("ready", row.status());
        assertEquals("42", row.tokens());
        assertNull(row.lastError());
        assertEquals(0L, versionRepository.count());
        assertEquals(1L, jobRepository.count());

        scheduler.scheduledSlot();
        assertEquals(1L, jobRepository.count(), "ready morning slot must not be enqueued again");
        assertEquals(1L, briefingRepository.count());
    }

    @Test
    void scheduledSlotAt1800EnqueuesEveningSchedule() throws Exception {
        CLOCK.setInstant(shanghai("2026-12-29T18:00:00+08:00"));
        scheduler.scheduledSlot();
        GenerationJob job = awaitLatestTerminal();

        assertEquals("schedule", job.trigger());
        assertEquals("evening", job.slot());
        assertEquals("2026-12-29", job.date());
        BriefingRepository.SnapshotRow row = briefingRepository
                .findByDateAndSlot("2026-12-29", "evening").orElseThrow();
        assertEquals("ready", row.status());
        assertTrue(briefingRepository.findByDateAndSlot("2026-12-29", "morning").isEmpty());
        assertEquals(0L, versionRepository.count());
    }

    @Test
    void hourlyCatchupSkipsAt0800And1800LeavingTriggerToSchedule() throws Exception {
        CLOCK.setInstant(shanghai("2026-12-29T08:00:00+08:00"));
        scheduler.hourlyCatchup();
        assertEquals(0L, jobRepository.count());

        CLOCK.setInstant(shanghai("2026-12-29T18:00:00+08:00"));
        scheduler.hourlyCatchup();
        assertEquals(0L, jobRepository.count());

        scheduler.scheduledSlot();
        GenerationJob job = awaitLatestTerminal();
        assertEquals("schedule", job.trigger());
        assertEquals("evening", job.slot());
        assertEquals(1L, jobRepository.count());
    }

    @Test
    void hourlyCatchupEnqueuesMissingMorningAndSkipsAfterReady() throws Exception {
        CLOCK.setInstant(shanghai("2026-12-29T10:00:00+08:00"));
        scheduler.hourlyCatchup();
        GenerationJob job = awaitLatestTerminal();

        assertEquals("catchup", job.trigger());
        assertEquals("morning", job.slot());
        assertEquals("succeeded", job.status());
        BriefingRepository.SnapshotRow row = briefingRepository
                .findByDateAndSlot("2026-12-29", "morning").orElseThrow();
        assertEquals("ready", row.status());
        assertEquals(1L, jobRepository.count());

        CLOCK.setInstant(shanghai("2026-12-29T11:00:00+08:00"));
        scheduler.hourlyCatchup();
        assertEquals(1L, jobRepository.count(), "ready morning must not be enqueued again");
        assertEquals(1L, briefingRepository.count());
    }

    @Test
    void bothSlotsMissedOnlyEnqueuesEveningCatchup() throws Exception {
        CLOCK.setInstant(shanghai("2026-12-29T20:00:00+08:00"));
        scheduler.hourlyCatchup();
        GenerationJob job = awaitLatestTerminal();

        assertEquals("catchup", job.trigger());
        assertEquals("evening", job.slot());
        assertEquals(1L, jobRepository.count());
        assertTrue(briefingRepository.findByDateAndSlot("2026-12-29", "morning").isEmpty());
        BriefingRepository.SnapshotRow evening = briefingRepository
                .findByDateAndSlot("2026-12-29", "evening").orElseThrow();
        assertEquals("ready", evening.status());

        CLOCK.setInstant(shanghai("2026-12-29T21:00:00+08:00"));
        scheduler.hourlyCatchup();
        assertEquals(1L, jobRepository.count());
    }

    @Test
    void activeJobSkipsAutoEnqueueWithoutPreemptingManualJob() {
        CLOCK.setInstant(shanghai("2026-12-29T10:00:00+08:00"));
        long manualId = jobRepository.insertQueued(
                "2026-12-29", null, "manual", "2026-12-29T10:00:00.000+08:00");
        scheduler.hourlyCatchup();

        assertEquals(1L, jobRepository.count());
        GenerationJob manual = jobRepository.findById(manualId).orElseThrow();
        assertEquals("manual", manual.trigger());
        assertEquals("queued", manual.status());
        assertNull(manual.slot());
        assertEquals(0L, briefingRepository.count());
    }

    @Test
    void failedCatchupRowIsUpdatedOnNextHourlyRetry() throws Exception {
        generator.setFailure(new GenerationException("AI 摘要生成失败",
                new GenerationStats(4, 2, 0, List.of(new SourceStatus("来源", "ok", 1, null)))));
        CLOCK.setInstant(shanghai("2026-12-29T10:00:00+08:00"));
        scheduler.hourlyCatchup();
        GenerationJob first = awaitLatestTerminal();

        assertEquals("failed", first.status());
        assertEquals("AI 摘要生成失败", first.error());
        BriefingRepository.SnapshotRow failed = briefingRepository
                .findByDateAndSlot("2026-12-29", "morning").orElseThrow();
        long rowId = failed.id();
        assertEquals("failed", failed.status());
        assertEquals("AI 摘要生成失败", failed.lastError());
        assertNull(failed.generatedAt());
        assertNull(failed.payload());
        assertEquals(0L, versionRepository.count());

        generator.setFailure(null);
        CLOCK.setInstant(shanghai("2026-12-29T11:00:00+08:00"));
        scheduler.hourlyCatchup();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        GenerationJob second = null;
        while (System.nanoTime() < deadline) {
            if (jobRepository.count() == 2) {
                var latest = jobRepository.findLatest();
                if (latest.isPresent() && ("succeeded".equals(latest.get().status())
                        || "failed".equals(latest.get().status()))) {
                    second = latest.get();
                    break;
                }
            }
            Thread.sleep(20);
        }
        assertNotNull(second, "retry job did not finish");
        assertEquals("succeeded", second.status());
        assertEquals("catchup", second.trigger());
        assertEquals("morning", second.slot());
        assertEquals(2L, jobRepository.count());
        assertEquals(1L, briefingRepository.count(), "retry must update the same (date, slot) row");
        BriefingRepository.SnapshotRow ready = briefingRepository
                .findByDateAndSlot("2026-12-29", "morning").orElseThrow();
        assertEquals(rowId, ready.id());
        assertEquals("ready", ready.status());
        assertEquals("42", ready.tokens());
        assertNull(ready.lastError());
        assertNotNull(ready.payload());
        assertEquals(0L, versionRepository.count());
    }
}
