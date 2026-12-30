package com.team.briefing.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class TimeServiceTest {

    private final TimeService time = new TimeService(
            Clock.fixed(Instant.parse("2026-12-29T06:30:08.123456Z"), ZoneOffset.UTC));

    @Test
    void formatsTimestampsWithShanghaiOffsetAndMillisecondPrecision() {
        Instant now = time.now();
        assertEquals("2026-12-29T14:30:08.123+08:00", time.format(now));
        assertEquals("2026-12-29", time.businessDate(now));
    }

    @Test
    void businessDateUsesShanghaiDayNotUtcDay() {
        assertEquals("2026-12-30", time.businessDate(Instant.parse("2026-12-29T16:30:00Z")));
        assertEquals("2026-12-29", time.businessDate(Instant.parse("2026-12-29T15:59:59Z")));
    }

    @Test
    void parsesStrictPlusEightTimestamps() {
        assertEquals(Instant.parse("2026-12-29T00:00:31Z"), time.parseTimestamp("2026-12-29T08:00:31+08:00"));
        assertEquals(Instant.parse("2026-12-29T06:30:08.123Z"),
                time.parseTimestamp("2026-12-29T14:30:08.123+08:00"));
        assertEquals(Instant.parse("2026-12-29T06:30:08.123456Z"),
                time.parseTimestamp("2026-12-29T14:30:08.123456+08:00"));

        for (String invalid : new String[] {
                null, "", "2026-12-29T00:00:31Z", "2026-12-29T08:00:31+00:00", "2026-12-29T08:00:31-05:00",
                "2026-12-29 08:00:31+08:00", "2026-12-29T08:00:31", "2026-02-30T08:00:31+08:00",
                "2026-12-29T24:00:00+08:00", "2026-12-29T08:00:31.1234567890+08:00"}) {
            assertThrows(IllegalArgumentException.class, () -> time.parseTimestamp(invalid), String.valueOf(invalid));
        }
    }

    @Test
    void validatesBusinessDatesStrictly() {
        assertTrue(time.isValidDate("2026-12-29"));
        assertTrue(time.isValidDate("2024-02-29"));
        assertFalse(time.isValidDate("2026-02-29"));
        assertFalse(time.isValidDate("2026-02-30"));
        assertFalse(time.isValidDate("2026-13-01"));
        assertFalse(time.isValidDate("2026-00-10"));
        assertFalse(time.isValidDate("2026-1-1"));
        assertFalse(time.isValidDate("2026/12/29"));
        assertFalse(time.isValidDate("2026-12-29T00:00:00+08:00"));
        assertFalse(time.isValidDate(null));
    }
}
