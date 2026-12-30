package com.team.briefing.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

import com.team.briefing.domain.GenerationJob;
import com.team.briefing.service.TimeService;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.team.briefing.support.AutoTestGenerator;
import com.team.briefing.support.ContractFixtures;
import com.team.briefing.support.MutableClock;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots the context in online mode with an empty database at 16:00 Asia/Shanghai: the
 * ApplicationRunner startup check must immediately enqueue and run one morning catch-up
 * job, and subsequent checks must skip once the slot is ready.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(SchedulerStartupCatchupTest.TestConfig.class)
class SchedulerStartupCatchupTest {

    private static final String TOKEN =
            "abababababababababababababababababababababababababababababababab";
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-startup-catchup-");
    private static final Path LOGS_DIR = ContractFixtures.createTempDir("briefing-startup-catchup-logs-");
    // 2026-12-29 16:00 Asia/Shanghai: the most recent due slot is morning.
    private static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-12-29T08:00:00Z"));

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

    @Test
    void applicationStartupRunsCatchupOnceAndSkipsWhenReady() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        GenerationJob job = null;
        while (System.nanoTime() < deadline) {
            var latest = jobRepository.findLatest();
            if (latest.isPresent()) {
                GenerationJob candidate = latest.get();
                if ("succeeded".equals(candidate.status()) || "failed".equals(candidate.status())) {
                    job = candidate;
                    break;
                }
            }
            Thread.sleep(20);
        }
        assertNotNull(job, "startup catch-up job did not finish");
        assertEquals("catchup", job.trigger());
        assertEquals("morning", job.slot());
        assertEquals("2026-12-29", job.date());
        assertEquals("succeeded", job.status());
        assertEquals(1L, jobRepository.count());

        BriefingRepository.SnapshotRow row = briefingRepository
                .findByDateAndSlot("2026-12-29", "morning").orElseThrow();
        assertEquals("ready", row.status());
        assertEquals("42", row.tokens());
        assertEquals(0L, versionRepository.count());

        // A subsequent check at the same time must not enqueue again.
        CLOCK.setInstant(Instant.parse("2026-12-29T08:05:00Z")); // 16:05 Asia/Shanghai
        scheduler.checkCatchup();
        assertEquals(1L, jobRepository.count());
        assertEquals(1L, briefingRepository.count());
    }
}
