package com.team.briefing.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Business time helpers. The business time zone is always Asia/Shanghai, independent of
 * the machine default time zone. Timestamps are emitted as ISO-8601 with a +08:00 offset.
 */
@Component
public class TimeService {

    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private static final Pattern TIMESTAMP_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?\\+08:00$");
    private static final Pattern DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    private static final DateTimeFormatter TIMESTAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").withZone(BUSINESS_ZONE);

    private final Clock clock;

    public TimeService() {
        this(Clock.systemUTC());
    }

    /** Visible for tests that need a fixed clock. */
    public TimeService(Clock clock) {
        this.clock = clock;
    }

    /** Current instant truncated to milliseconds (the precision used by all emitted timestamps). */
    public Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    /** Formats an instant as {@code yyyy-MM-dd'T'HH:mm:ss.SSS+08:00}. */
    public String format(Instant instant) {
        return TIMESTAMP_FORMATTER.format(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    /** Business date (Asia/Shanghai) of an instant as {@code YYYY-MM-DD}. */
    public String businessDate(Instant instant) {
        return LocalDate.ofInstant(instant, BUSINESS_ZONE).toString();
    }

    /** Parses a strict +08:00 timestamp; rejects Z, other offsets and invalid calendar values. */
    public Instant parseTimestamp(String value) {
        if (value == null || !TIMESTAMP_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("时间戳必须为带 +08:00 偏移的 ISO-8601 格式");
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("时间戳不是有效的日期时间", e);
        }
    }

    public boolean isValidDate(String value) {
        if (value == null || !DATE_PATTERN.matcher(value).matches()) {
            return false;
        }
        try {
            LocalDate.parse(value);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }
}
