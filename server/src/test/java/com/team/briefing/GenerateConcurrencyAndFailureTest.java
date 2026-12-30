package com.team.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.team.briefing.service.FixtureUnavailableException;
import com.team.briefing.service.GenerationResult;
import com.team.briefing.service.ManualBriefingGenerator;
import com.team.briefing.service.OfflineFixtureStore;
import com.team.briefing.service.StartupInitializer;
import com.team.briefing.support.ContractFixtures;
import com.team.briefing.support.TestApiClient;
import com.team.briefing.support.TestApiClient.Response;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(GenerateConcurrencyAndFailureTest.TestGeneratorConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class GenerateConcurrencyAndFailureTest {

    private static final String TOKEN =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-gen-it-");

    enum Mode {
        PASS_THROUGH,
        BLOCK,
        FAIL_FIXTURE,
        FAIL_UNEXPECTED
    }

    static class ControllableGenerator implements ManualBriefingGenerator {

        private final OfflineFixtureStore delegate;
        private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.PASS_THROUGH);
        private volatile CountDownLatch entered = new CountDownLatch(0);
        private volatile CountDownLatch release = new CountDownLatch(0);

        ControllableGenerator(OfflineFixtureStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public GenerationResult generate(Instant now, String slot) {
            Mode current = mode.get();
            if (current == Mode.FAIL_FIXTURE) {
                throw new FixtureUnavailableException("离线示例数据不可用");
            }
            if (current == Mode.FAIL_UNEXPECTED) {
                throw new IllegalStateException("boom at C:\\secret\\path token=" + TOKEN);
            }
            if (current == Mode.BLOCK) {
                entered.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test release latch timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("generation interrupted", e);
                }
            }
            return delegate.generate(now, slot);
        }

        void armBlock() {
            entered = new CountDownLatch(1);
            release = new CountDownLatch(1);
            mode.set(Mode.BLOCK);
        }

        void failWithFixtureError() {
            release.countDown();
            mode.set(Mode.FAIL_FIXTURE);
        }

        void failUnexpectedly() {
            release.countDown();
            mode.set(Mode.FAIL_UNEXPECTED);
        }

        void passThrough() {
            release.countDown();
            mode.set(Mode.PASS_THROUGH);
        }

        CountDownLatch enteredLatch() {
            return entered;
        }
    }

    @TestConfiguration
    static class TestGeneratorConfig {

        @Bean
        @Primary
        ControllableGenerator controllableGenerator(OfflineFixtureStore delegate) {
            return new ControllableGenerator(delegate);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("briefing.data-dir", DATA_DIR::toString);
        registry.add("briefing.fixtures-dir", () -> ContractFixtures.dataFixturesDir().toString());
        registry.add("BRIEFING_LOCAL_TOKEN", () -> TOKEN);
        registry.add("briefing.scheduler.enabled", () -> "false");
        registry.add("briefing.llm.enabled", () -> "false");
    }

    @LocalServerPort
    private int port;
    private TestApiClient api;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StartupInitializer startupInitializer;
    @Autowired
    private ControllableGenerator generator;

    @BeforeEach
    void reset() {
        api = new TestApiClient(port);
        generator.passThrough();
        jdbc.update("DELETE FROM todos");
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        startupInitializer.afterPropertiesSet();
    }

    @AfterEach
    void releaseBlockedGenerator() {
        generator.passThrough();
    }

    private static void assertErrorEnvelope(Response response, int status, String code) {
        assertEquals(status, response.status(), "body: " + response.body());
        JsonNode body = response.json();
        ContractFixtures.assertValid("errorResponse", body);
        assertTrue(body.get("data").isNull());
        assertEquals(code, body.get("error").get("code").asText());
        assertFalse(body.get("error").get("message").asText().isBlank());
    }

    private JsonNode awaitJobStatus(long jobId, java.util.Set<String> wanted) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            Response response = api.get("/api/briefing/jobs/" + jobId, TOKEN);
            assertEquals(200, response.status(), "body: " + response.body());
            JsonNode envelope = response.json();
            ContractFixtures.assertValid("briefingJobResponse", envelope);
            last = envelope.get("data");
            if (wanted.contains(last.get("status").asText())) {
                return envelope;
            }
            Thread.sleep(20);
        }
        fail("Job " + jobId + " never reached " + wanted + ", last=" + last);
        return null;
    }

    @Test
    void concurrentGenerateAcceptsExactlyOneAndRejectsOthersWhileActive() throws Exception {
        generator.armBlock();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Response>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!go.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start latch timed out");
                    }
                    return api.post("/api/briefing/generate", TOKEN, null, null);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "request threads did not start");
            go.countDown();

            List<Response> responses = new ArrayList<>();
            for (Future<Response> future : futures) {
                responses.add(future.get(20, TimeUnit.SECONDS));
            }
            int accepted = 0;
            int conflicts = 0;
            long acceptedJobId = -1;
            for (Response response : responses) {
                if (response.status() == 202) {
                    accepted++;
                    JsonNode body = response.json();
                    ContractFixtures.assertValid("briefingGenerateAcceptedResponse", body);
                    assertEquals("queued", body.get("data").get("status").asText());
                    acceptedJobId = body.get("data").get("job_id").asLong();
                } else {
                    conflicts++;
                    assertErrorEnvelope(response, 409, "GENERATION_IN_PROGRESS");
                }
            }
            assertEquals(1, accepted, "exactly one concurrent generate must be accepted");
            assertEquals(threads - 1, conflicts, "all other concurrent generates must be rejected with 409");
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM generation_jobs WHERE status IN ('queued', 'running')", Long.class));
            assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class));

            // The winning job is blocked inside the generator, so it is actively running.
            assertTrue(generator.enteredLatch().await(10, TimeUnit.SECONDS), "generator was never entered");
            JsonNode runningEnvelope = awaitJobStatus(acceptedJobId, java.util.Set.of("running", "succeeded", "failed"));
            assertEquals("running", runningEnvelope.get("data").get("status").asText());
            JsonNode runningJob = runningEnvelope.get("data");
            assertEquals("manual", runningJob.get("trigger").asText());
            assertTrue(runningJob.get("slot").isNull());
            assertTrue(runningJob.get("finished_at").isNull());
            assertTrue(runningJob.get("error").isNull());

            // While the job is running the lock is still occupied.
            assertErrorEnvelope(api.post("/api/briefing/generate", TOKEN, "{}", "application/json"),
                    409, "GENERATION_IN_PROGRESS");
            assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class));

            // Release the generator: the job must finish and release the lock.
            generator.passThrough();
            JsonNode succeeded = awaitJobStatus(acceptedJobId, java.util.Set.of("succeeded", "failed")).get("data");
            assertEquals("succeeded", succeeded.get("status").asText());
            assertNotNull(succeeded.get("finished_at").textValue());
            assertTrue(succeeded.get("error").isNull());
            assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));

            // A new request is accepted after completion.
            Response next = api.post("/api/briefing/generate", TOKEN, null, null);
            assertEquals(202, next.status(), "body: " + next.body());
            long nextId = next.json().get("data").get("job_id").asLong();
            assertTrue(nextId > acceptedJobId);
            JsonNode nextFinished = awaitJobStatus(nextId, java.util.Set.of("succeeded", "failed")).get("data");
            assertEquals("succeeded", nextFinished.get("status").asText());
        } finally {
            generator.passThrough();
            pool.shutdownNow();
        }
    }

    @Test
    void failedFixtureGenerationKeepsOldSnapshotMarksStaleAndAllowsRetry() throws Exception {
        JsonNode seededBriefing = ContractFixtures.fixture("briefing-latest.ready.json").get("data").get("briefing");
        String seededGeneratedAt = seededBriefing.get("generated_at").asText();

        generator.failWithFixtureError();
        Response accepted = api.post("/api/briefing/generate", TOKEN, "{}", "application/json");
        assertEquals(202, accepted.status(), "body: " + accepted.body());
        ContractFixtures.assertValid("briefingGenerateAcceptedResponse", accepted.json());
        long jobId = accepted.json().get("data").get("job_id").asLong();

        JsonNode failedJob = awaitJobStatus(jobId, java.util.Set.of("succeeded", "failed")).get("data");
        assertEquals("failed", failedJob.get("status").asText());
        assertEquals("离线示例数据不可用", failedJob.get("error").asText());
        assertEquals("manual", failedJob.get("trigger").asText());
        assertTrue(failedJob.get("slot").isNull());
        assertNotNull(failedJob.get("finished_at").textValue());
        assertTrue(ContractFixtures.instant(failedJob.get("finished_at").asText())
                .isAfter(ContractFixtures.instant(seededGeneratedAt)));

        // Old snapshot untouched, latest attempt failed => is_stale true.
        Response latestResponse = api.get("/api/briefing/latest", TOKEN);
        assertEquals(200, latestResponse.status());
        JsonNode latest = latestResponse.json();
        ContractFixtures.assertValid("briefingLatestResponse", latest);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(latest.get("data")));
        JsonNode data = latest.get("data");
        assertEquals(seededBriefing, data.get("briefing"));
        assertTrue(data.get("is_stale").asBoolean());
        assertEquals("failed", data.get("last_attempt").get("status").asText());
        assertEquals("离线示例数据不可用", data.get("last_attempt").get("error").asText());
        assertEquals(failedJob.get("finished_at"), data.get("last_attempt").get("finished_at"));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM briefings", Long.class));

        // Retry after failure succeeds and clears staleness.
        generator.passThrough();
        Response retry = api.post("/api/briefing/generate", TOKEN, null, null);
        assertEquals(202, retry.status(), "body: " + retry.body());
        long retryId = retry.json().get("data").get("job_id").asLong();
        assertTrue(retryId > jobId);
        JsonNode retryJob = awaitJobStatus(retryId, java.util.Set.of("succeeded", "failed")).get("data");
        assertEquals("succeeded", retryJob.get("status").asText());
        assertTrue(retryJob.get("error").isNull());

        JsonNode afterRetry = api.get("/api/briefing/latest", TOKEN).json();
        ContractFixtures.assertValid("briefingLatestResponse", afterRetry);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(afterRetry.get("data")));
        JsonNode afterData = afterRetry.get("data");
        assertFalse(afterData.get("is_stale").asBoolean());
        assertEquals("succeeded", afterData.get("last_attempt").get("status").asText());
        assertTrue(afterData.get("briefing").get("slot").isNull());
        assertTrue(ContractFixtures.instant(afterData.get("briefing").get("generated_at").asText())
                .isAfter(ContractFixtures.instant(seededGeneratedAt)));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));
    }

    @Test
    void unexpectedGeneratorFailureDoesNotLeakDetailsAndKeepsOldSnapshot(CapturedOutput output) throws Exception {
        JsonNode seededBriefing = ContractFixtures.fixture("briefing-latest.ready.json").get("data").get("briefing");

        generator.failUnexpectedly();
        Response accepted = api.post("/api/briefing/generate", TOKEN, null, null);
        assertEquals(202, accepted.status());
        long jobId = accepted.json().get("data").get("job_id").asLong();

        JsonNode failedJob = awaitJobStatus(jobId, java.util.Set.of("succeeded", "failed")).get("data");
        assertEquals("failed", failedJob.get("status").asText());
        String error = failedJob.get("error").asText();
        assertFalse(error.isBlank());
        assertFalse(error.contains("secret"), "job error must not leak internal details: " + error);
        assertFalse(error.contains("token"), "job error must not leak tokens: " + error);
        assertFalse(error.contains(TOKEN), "job error must not leak tokens: " + error);
        assertFalse(error.contains("C:\\"), "job error must not leak local paths: " + error);

        // Privacy: the raw exception message (with the injected secret path/token) must not
        // reach application logs either; only non-sensitive identifiers may be logged.
        String logs = output.getAll();
        assertFalse(logs.contains("secret"), "application logs must not contain raw exception messages");
        assertFalse(logs.contains("C:\\secret"), "application logs must not contain injected local paths");
        assertFalse(logs.contains(TOKEN), "application logs must not contain tokens");
        assertTrue(logs.contains("Generation job " + jobId + " failed"), "failure should still be logged by job id");
        assertTrue(logs.contains("java.lang.IllegalStateException"), "exception class name may be logged");

        JsonNode latest = api.get("/api/briefing/latest", TOKEN).json();
        ContractFixtures.assertValid("briefingLatestResponse", latest);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(latest.get("data")));
        assertEquals(seededBriefing, latest.get("data").get("briefing"));
        assertTrue(latest.get("data").get("is_stale").asBoolean());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));
    }
}
