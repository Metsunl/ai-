package com.team.briefing.web;

import java.util.regex.Pattern;

public final class Ids {

    private static final Pattern POSITIVE_ID = Pattern.compile("^[1-9][0-9]{0,17}$");

    private Ids() {
    }

    /** Parses a contract entity id (positive integer). Malformed ids are a 400 INVALID_REQUEST. */
    public static long parsePositiveId(String raw) {
        if (raw == null || !POSITIVE_ID.matcher(raw).matches()) {
            throw ApiException.invalid("ID 必须为正整数");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw ApiException.invalid("ID 必须为正整数");
        }
    }
}
