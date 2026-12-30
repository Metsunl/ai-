package com.team.briefing.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Validates the local API token from {@code BRIEFING_LOCAL_TOKEN}.
 *
 * <p>The token must be exactly 64 lowercase hexadecimal characters (32 random bytes).
 * A missing or malformed token fails application startup. Comparisons use
 * {@link MessageDigest#isEqual(byte[], byte[])} which is constant-time for equal-length
 * inputs. The token value is never logged or included in error messages.</p>
 */
@Component
public class LocalTokenValidator {

    private static final Pattern TOKEN_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    private final byte[] expected;

    public LocalTokenValidator(@Value("${BRIEFING_LOCAL_TOKEN:}") String token) {
        if (token == null || !TOKEN_PATTERN.matcher(token).matches()) {
            throw new IllegalStateException(
                    "BRIEFING_LOCAL_TOKEN 缺失或格式非法：必须为 64 位小写十六进制字符串");
        }
        this.expected = token.getBytes(StandardCharsets.US_ASCII);
    }

    public boolean matches(String candidate) {
        if (candidate == null || !TOKEN_PATTERN.matcher(candidate).matches()) {
            return false;
        }
        byte[] actual = candidate.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, actual);
    }
}
