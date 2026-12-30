package com.team.briefing.scheduler;

import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.service.GenerationService;
import com.team.briefing.service.TimeService;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Automatic generation scheduling, catch-up and idempotency entry point.
 *
 * <ul>
 *   <li>Exact slots: 08:00 morning and 18:00 evening Asia/Shanghai ({@code trigger=schedule}).</li>
 *   <li>Hourly catch-up: every hour on the hour Asia/Shanghai, skipped at 08:00/18:00 so the
 *       exact-slot trigger is never contested ({@code trigger=catchup}).</li>
 *   <li>Startup: checks once immediately after startup ({@code trigger=catchup}).</li>
 * </ul>
 *
 * <p>Catch-up only considers the most recent slot due at the current time: 00:00–07:59 none,
 * 08:00–17:59 morning, 18:00–23:59 evening. If both slots were missed, only evening is
 * enqueued. {@link GenerationService#tryEnqueueAuto} atomically skips when the slot already
 * has a ready record or when any generation job holds the lock; the next hourly check
 * retries.</p>
 */
@Component
@ConditionalOnProperty(prefix = "briefing.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
public class BriefingScheduler implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BriefingScheduler.class);

    private final BriefingProperties properties;
    private final TimeService time;
    private final GenerationService generationService;

    public BriefingScheduler(BriefingProperties properties, TimeService time,
            GenerationService generationService) {
        this.properties = properties;
        this.time = time;
        this.generationService = generationService;
    }

    /**
     * Most recent slot due at {@code instant} in Asia/Shanghai: 00:00–07:59 none,
     * 08:00–17:59 morning, 18:00–23:59 evening.
     */
    public static String dueSlot(Instant instant) {
        int hour = ZonedDateTime.ofInstant(instant, TimeService.BUSINESS_ZONE).getHour();
        if (hour < 8) {
            return null;
        }
        if (hour < 18) {
            return "morning";
        }
        return "evening";
    }

    /** 08:00 morning and 18:00 evening exact-slot trigger. */
    @Scheduled(cron = "0 0 8,18 * * *", zone = "Asia/Shanghai")
    public void scheduledSlot() {
        if (!properties.getScheduler().isEnabled()) {
            return;
        }
        Instant now = time.now();
        String slot = dueSlot(now);
        if (slot == null) {
            return;
        }
        enqueue(slot, "schedule", now, "scheduled");
    }

    /** Hourly catch-up check; skipped at 08:00 and 18:00 to leave those to the exact trigger. */
    @Scheduled(cron = "0 0 * * * *", zone = "Asia/Shanghai")
    public void hourlyCatchup() {
        if (!properties.getScheduler().isEnabled()) {
            return;
        }
        Instant now = time.now();
        int hour = ZonedDateTime.ofInstant(now, TimeService.BUSINESS_ZONE).getHour();
        if (hour == 8 || hour == 18) {
            return;
        }
        checkCatchup(now, "hourly catch-up");
    }

    /** Immediate startup catch-up check (runs after StartupInitializer). */
    @Override
    public void run(ApplicationArguments args) {
        if (!properties.getScheduler().isEnabled()) {
            return;
        }
        checkCatchup(time.now(), "startup catch-up");
    }

    /** Runs the catch-up rule against the scheduler clock; exposed for direct tests. */
    public void checkCatchup() {
        checkCatchup(time.now(), "catch-up");
    }

    public void checkCatchup(Instant now, String source) {
        String slot = dueSlot(now);
        if (slot == null) {
            return;
        }
        enqueue(slot, "catchup", now, source);
    }

    private void enqueue(String slot, String trigger, Instant now, String source) {
        Optional<GenerationJob> job = generationService.tryEnqueueAuto(slot, trigger, now);
        if (job.isPresent()) {
            log.info("{} enqueued {} {} job {}", source, trigger, slot, job.get().id());
        } else {
            log.info("{} skipped {} {} (already ready or generation in progress)",
                    source, trigger, slot);
        }
    }
}
