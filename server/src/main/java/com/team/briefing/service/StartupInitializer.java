package com.team.briefing.service;

import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.store.BriefingRepository;
import com.team.briefing.store.BriefingVersionRepository;
import com.team.briefing.store.JobRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Startup work executed before the web connector accepts traffic (Flyway has already run
 * because this bean depends on the repositories / JdbcTemplate):
 * <ol>
 *   <li>Jobs left {@code queued}/{@code running} by a previous process are marked failed so
 *       the generation lock cannot stay stuck forever; old snapshots are untouched.</li>
 *   <li>In offline mode ({@code briefing.offline=true}, default), a fresh database (no
 *       briefings, versions or jobs) imports the shared offline fixture as a ready
 *       {@code morning} briefing plus a succeeded {@code schedule} job, so
 *       {@code GET /api/briefing/latest} immediately matches the ready fixture. Online
 *       mode ({@code briefing.offline=false}) never seeds demo data.</li>
 * </ol>
 */
@Component
public class StartupInitializer implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(StartupInitializer.class);
    private static final String INTERRUPTED_MESSAGE = "服务重启，任务已中断";

    private final BriefingRepository briefingRepository;
    private final BriefingVersionRepository versionRepository;
    private final JobRepository jobRepository;
    private final OfflineFixtureStore fixtureStore;
    private final BriefingProperties properties;
    private final TimeService time;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public StartupInitializer(BriefingRepository briefingRepository,
            BriefingVersionRepository versionRepository,
            JobRepository jobRepository,
            OfflineFixtureStore fixtureStore,
            BriefingProperties properties,
            TimeService time,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate) {
        this.briefingRepository = briefingRepository;
        this.versionRepository = versionRepository;
        this.jobRepository = jobRepository;
        this.fixtureStore = fixtureStore;
        this.properties = properties;
        this.time = time;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public void afterPropertiesSet() {
        recoverInterruptedJobs();
        seedFixtureIfEmpty();
    }

    private void recoverInterruptedJobs() {
        int recovered = jobRepository.failActive(time.format(time.now()), INTERRUPTED_MESSAGE);
        if (recovered > 0) {
            log.warn("Marked {} interrupted generation job(s) as failed", recovered);
        }
        int recoveredBriefings = briefingRepository.failGenerating(INTERRUPTED_MESSAGE);
        if (recoveredBriefings > 0) {
            log.warn("Marked {} interrupted automatic briefing row(s) as failed", recoveredBriefings);
        }
    }

    private void seedFixtureIfEmpty() {
        // Online mode starts with an empty briefing history; demo data is offline-only.
        if (!properties.isOffline()) {
            return;
        }
        if (briefingRepository.count() > 0 || versionRepository.count() > 0 || jobRepository.count() > 0) {
            return;
        }
        BriefingSnapshot fixture;
        try {
            fixture = fixtureStore.loadFixtureBriefing();
        } catch (FixtureUnavailableException e) {
            throw new IllegalStateException("数据库为空且无法加载离线示例数据，启动中止：" + e.getMessage(), e);
        }
        String payload;
        try {
            payload = objectMapper.writeValueAsString(fixture);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化离线示例简报");
        }
        String generatedAt = fixture.generatedAt();
        try {
            transactionTemplate.executeWithoutResult(status -> {
                briefingRepository.insert(new BriefingRepository.SnapshotRow(
                        0L, fixture.date(), fixture.slot(), "ready", generatedAt, payload, null, null));
                jobRepository.insert(new GenerationJob(
                        0L, fixture.date(), fixture.slot(), "schedule", "succeeded",
                        generatedAt, generatedAt, null));
            });
            log.info("Seeded offline fixture briefing: date={} slot={} generated_at={}",
                    fixture.date(), fixture.slot(), generatedAt);
        } catch (DataAccessException e) {
            // Another process may have seeded the same database first; keep its rows.
            if (briefingRepository.count() == 0 && jobRepository.count() == 0) {
                throw e;
            }
            log.info("Offline fixture seed skipped because the database was already seeded");
        }
    }
}
