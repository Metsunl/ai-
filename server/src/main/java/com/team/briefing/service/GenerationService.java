package com.team.briefing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.team.briefing.config.AsyncConfig;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.team.briefing.summarize.LlmException;
import com.team.briefing.web.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Enqueues and executes manual and automatic generation jobs.
 *
 * <p>The generation lock is represented by the database: a unique index allows at most one
 * row with status {@code queued} or {@code running}. Checking for an active job (and, for
 * automatic jobs, an already-ready {@code (date, slot)} record) and inserting the queued
 * job happen in one transaction guarded by {@code claimMonitor}, so manual requests cannot
 * duplicate each other and the scheduler silently skips when the lock is occupied. The
 * lock is released when the job row leaves the active states in the same transaction that
 * stores a successful snapshot or a failed state.</p>
 *
 * <p>Manual success writes {@code briefing_versions}; automatic ({@code schedule} /
 * {@code catchup}) success inserts or updates the {@code briefings} row for
 * {@code (date, slot)}. Automatic failures mark that row failed unless it is already a
 * ready snapshot (old ready snapshots are never overwritten).</p>
 */
@Service
public class GenerationService {

    private static final Logger log = LoggerFactory.getLogger(GenerationService.class);
    private static final String GENERIC_FAILURE = "生成失败，请稍后重试";
    private static final String EXECUTOR_REJECTED = "生成任务无法调度";

    private final JobRepository jobRepository;
    private final BriefingRepository briefingRepository;
    private final BriefingVersionRepository versionRepository;
    private final ManualBriefingGenerator generator;
    private final TimeService time;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final TaskExecutor generationExecutor;
    private final BriefingRunLogger runLogger;

    /** Serializes claim attempts inside this JVM so SQLite never sees competing claim writers. */
    private final Object claimMonitor = new Object();

    public GenerationService(JobRepository jobRepository,
            BriefingRepository briefingRepository,
            BriefingVersionRepository versionRepository,
            ManualBriefingGenerator generator,
            TimeService time,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate,
            @Qualifier(AsyncConfig.GENERATION_EXECUTOR) TaskExecutor generationExecutor,
            BriefingRunLogger runLogger) {
        this.jobRepository = jobRepository;
        this.briefingRepository = briefingRepository;
        this.versionRepository = versionRepository;
        this.generator = generator;
        this.time = time;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.generationExecutor = generationExecutor;
        this.runLogger = runLogger;
    }

    /**
     * Atomically claims the generation lock and creates a queued manual job, then hands it
     * to the single-thread executor. Throws 409 GENERATION_IN_PROGRESS when a job is
     * already queued/running.
     */
    public GenerationJob enqueueManualJob() {
        Instant now = time.now();
        String createdAt = time.format(now);
        String date = time.businessDate(now);

        GenerationJob job;
        synchronized (claimMonitor) {
            try {
                job = transactionTemplate.execute(status -> {
                    if (jobRepository.existsActive()) {
                        throw ApiException.generationInProgress();
                    }
                    long id = jobRepository.insertQueued(date, null, "manual", createdAt);
                    return jobRepository.findById(id)
                            .orElseThrow(() -> new IllegalStateException("Queued job not found after insert"));
                });
            } catch (DataAccessException e) {
                // The unique active-job index rejected a concurrent claim (for example a
                // second process using the same database file).
                if (jobRepository.existsActive()) {
                    throw ApiException.generationInProgress();
                }
                throw e;
            }
        }
        if (job == null) {
            throw new IllegalStateException("Job claim returned no result");
        }

        if (!submitJob(job, false)) {
            throw new IllegalStateException("Generation executor rejected job");
        }
        return job;
    }

    /**
     * Atomically claims the generation lock for an automatic job if the {@code (date, slot)}
     * record is not already ready and no job is active. Returns empty (never 409) when the
     * scheduler must skip this attempt; a later hourly catch-up check will retry.
     */
    public Optional<GenerationJob> tryEnqueueAuto(String slot, String trigger, Instant now) {
        if (!"morning".equals(slot) && !"evening".equals(slot)) {
            throw new IllegalArgumentException("Invalid slot");
        }
        if (!"schedule".equals(trigger) && !"catchup".equals(trigger)) {
            throw new IllegalArgumentException("Invalid trigger");
        }
        String date = time.businessDate(now);
        String createdAt = time.format(now);

        GenerationJob job;
        synchronized (claimMonitor) {
            try {
                if (briefingRepository.existsReady(date, slot)) {
                    log.debug("Auto generation skipped: {} {} is already ready", date, slot);
                    return Optional.empty();
                }
                if (jobRepository.existsActive()) {
                    log.info("Auto generation skipped: generation lock is occupied");
                    return Optional.empty();
                }
                job = transactionTemplate.execute(status -> {
                    if (briefingRepository.existsReady(date, slot) || jobRepository.existsActive()) {
                        return null;
                    }
                    long id = jobRepository.insertQueued(date, slot, trigger, createdAt);
                    return jobRepository.findById(id)
                            .orElseThrow(() -> new IllegalStateException("Queued job not found after insert"));
                });
            } catch (DataAccessException e) {
                if (briefingRepository.existsReady(date, slot) || jobRepository.existsActive()) {
                    log.info("Auto generation skipped: lock or ready record appeared concurrently");
                    return Optional.empty();
                }
                throw e;
            }
        }
        if (job == null) {
            return Optional.empty();
        }
        if (!submitJob(job, true)) {
            return Optional.empty();
        }
        return Optional.of(job);
    }

    public GenerationJob getJob(long id) {
        return jobRepository.findById(id).orElseThrow(ApiException::notFound);
    }

    private boolean submitJob(GenerationJob job, boolean auto) {
        try {
            generationExecutor.execute(() -> executeJob(job.id()));
        } catch (RejectedExecutionException e) {
            // Log only non-sensitive identifiers, never the exception message or stack trace.
            log.error("Generation executor rejected job {} ({})", job.id(), e.getClass().getName());
            Instant failedAt = time.now();
            String message = EXECUTOR_REJECTED;
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    jobRepository.markFailed(job.id(), time.format(failedAt), message);
                    if (auto) {
                        markAutoFailedUnlessReady(job.date(), job.slot(), message);
                    }
                });
            } catch (RuntimeException markFailure) {
                log.error("Failed to mark generation job {} as failed ({})",
                        job.id(), markFailure.getClass().getName());
            }
            runLogger.log(time.now(), job, "failed", null, 0, 0, 0, List.of(),
                    message, failedAt, 0L);
            return false;
        }
        return true;
    }

    /** Runs one job on the executor thread: queued -> running -> succeeded/failed. */
    void executeJob(long jobId) {
        if (jobRepository.markRunning(jobId) != 1) {
            return;
        }
        Instant runStartedAt = time.now();
        long startNanos = System.nanoTime();
        GenerationJob job = jobRepository.findById(jobId).orElse(null);
        if (job == null) {
            return;
        }
        boolean auto = !"manual".equals(job.trigger());
        try {
            GenerationResult result = generator.generate(runStartedAt, job.slot());
            if (result == null || result.snapshot() == null) {
                throw new IllegalStateException("Generator returned no snapshot");
            }
            String payload = objectMapper.writeValueAsString(result.snapshot());
            Integer tokens = result.tokens();
            String tokenText = tokens == null ? null : String.valueOf(tokens);
            Instant finishedAt = time.now();
            String finishedAtText = time.format(finishedAt);
            transactionTemplate.executeWithoutResult(status -> {
                if (auto) {
                    upsertAutoReady(job.date(), job.slot(), result.snapshot().generatedAt(), payload, tokenText);
                } else {
                    versionRepository.insert(new BriefingVersionRepository.VersionRow(
                            0L, jobId, "ready", result.snapshot().generatedAt(), payload, tokenText, null));
                }
                if (jobRepository.markSucceeded(jobId, finishedAtText) != 1) {
                    throw new IllegalStateException("Job is no longer running");
                }
            });
            long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            runLogger.log(runStartedAt, job, "succeeded", tokens,
                    result.rawItems(), result.dedupedItems(), result.newsCount(), result.sources(),
                    null, finishedAt, durationMs);
        } catch (Exception e) {
            // Privacy: the exception message can contain local paths, tokens or other
            // sensitive details. Log only the job id and exception class name; the API/job
            // error stays a safe message.
            log.error("Generation job {} failed ({})", jobId, e.getClass().getName());
            String failureMessage = safeFailureMessage(e);
            GenerationStats stats = failureStats(e);
            Instant failedAt = time.now();
            String failedAtText = time.format(failedAt);
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    jobRepository.markFailed(jobId, failedAtText, failureMessage);
                    if (auto) {
                        markAutoFailedUnlessReady(job.date(), job.slot(), failureMessage);
                    }
                });
            } catch (Exception markFailure) {
                log.error("Failed to mark generation job {} as failed ({})",
                        jobId, markFailure.getClass().getName());
            }
            long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            int rawItems = stats != null && stats.rawItems() != null ? Math.max(0, stats.rawItems()) : 0;
            int dedupedItems = stats != null && stats.dedupedItems() != null
                    ? Math.max(0, stats.dedupedItems()) : 0;
            int newsCount = stats != null && stats.newsCount() != null
                    ? Math.max(0, stats.newsCount()) : 0;
            List<SourceStatus> sources = stats == null ? List.of() : stats.sources();
            runLogger.log(runStartedAt, job, "failed", null,
                    rawItems, dedupedItems, newsCount, sources,
                    failureMessage, failedAt, durationMs);
        }
    }

    private void upsertAutoReady(String date, String slot, String generatedAt, String payload, String tokens) {
        Optional<BriefingRepository.SnapshotRow> existing = briefingRepository.findByDateAndSlot(date, slot);
        if (existing.isEmpty()) {
            briefingRepository.insert(new BriefingRepository.SnapshotRow(
                    0L, date, slot, "ready", generatedAt, payload, tokens, null));
        } else if (!"ready".equals(existing.get().status())) {
            briefingRepository.markReady(date, slot, generatedAt, payload, tokens);
        }
        // An existing ready snapshot is never overwritten.
    }

    private void markAutoFailedUnlessReady(String date, String slot, String error) {
        Optional<BriefingRepository.SnapshotRow> existing = briefingRepository.findByDateAndSlot(date, slot);
        if (existing.isEmpty()) {
            briefingRepository.insert(new BriefingRepository.SnapshotRow(
                    0L, date, slot, "failed", null, null, null, error));
        } else if (!"ready".equals(existing.get().status())) {
            briefingRepository.markFailed(date, slot, error);
        }
        // An existing ready snapshot is never overwritten by a failed attempt.
    }

    private static String safeFailureMessage(Exception e) {
        String message = null;
        if (e instanceof GenerationException || e instanceof LlmException
                || e instanceof FixtureUnavailableException || e instanceof CollectionUnavailableException) {
            message = e.getMessage();
        }
        if (message == null || message.isBlank()) {
            if (e instanceof LlmException) {
                message = LlmException.GENERATION_FAILED;
            } else {
                message = GENERIC_FAILURE;
            }
        }
        return message;
    }

    private static GenerationStats failureStats(Exception e) {
        if (e instanceof GenerationException generationException) {
            return generationException.stats();
        }
        if (e instanceof CollectionUnavailableException collectionUnavailable) {
            return collectionUnavailable.stats();
        }
        return null;
    }
}
