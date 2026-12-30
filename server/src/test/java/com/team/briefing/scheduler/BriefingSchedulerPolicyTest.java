package com.team.briefing.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

class BriefingSchedulerPolicyTest {

    private static Instant shanghai(String timestamp) {
        return OffsetDateTime.parse(timestamp).toInstant();
    }

    @Test
    void dueSlotFollowsShanghaiBoundaries() {
        assertNull(BriefingScheduler.dueSlot(shanghai("2026-12-29T07:59:59+08:00")));
        assertEquals("morning", BriefingScheduler.dueSlot(shanghai("2026-12-29T08:00:00+08:00")));
        assertEquals("morning", BriefingScheduler.dueSlot(shanghai("2026-12-29T17:59:59+08:00")));
        assertEquals("evening", BriefingScheduler.dueSlot(shanghai("2026-12-29T18:00:00+08:00")));
        assertEquals("evening", BriefingScheduler.dueSlot(shanghai("2026-12-29T23:59:59+08:00")));
        assertNull(BriefingScheduler.dueSlot(shanghai("2026-12-29T00:00:00+08:00")));
    }

    @Test
    void scheduledAnnotationsUseShanghaiCronRules() throws Exception {
        Method slotMethod = BriefingScheduler.class.getMethod("scheduledSlot");
        Scheduled slot = slotMethod.getAnnotation(Scheduled.class);
        assertNotNull(slot);
        assertEquals("0 0 8,18 * * *", slot.cron());
        assertEquals("Asia/Shanghai", slot.zone());

        Method catchupMethod = BriefingScheduler.class.getMethod("hourlyCatchup");
        Scheduled catchup = catchupMethod.getAnnotation(Scheduled.class);
        assertNotNull(catchup);
        assertEquals("0 0 * * * *", catchup.cron());
        assertEquals("Asia/Shanghai", catchup.zone());
    }
}
