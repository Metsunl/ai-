package com.team.briefing.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class LocalTokenValidatorTest {

    private static final String VALID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String OTHER = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    @Test
    void acceptsOnlyTheConfiguredLowercaseHexToken() {
        LocalTokenValidator validator = new LocalTokenValidator(VALID);
        assertTrue(validator.matches(VALID));
        assertFalse(validator.matches(OTHER));
        assertFalse(validator.matches(null));
        assertFalse(validator.matches(""));
        assertFalse(validator.matches("   "));
        assertFalse(validator.matches(VALID.toUpperCase()));
        assertFalse(validator.matches(VALID.substring(0, 63)));
        assertFalse(validator.matches(VALID + "0"));
        assertFalse(validator.matches("g" + VALID.substring(1)));
        assertFalse(validator.matches(" " + VALID));
        assertFalse(validator.matches(VALID + "\n"));
        // A token differing only in the final character must still be rejected.
        char last = VALID.charAt(63);
        String almost = VALID.substring(0, 63) + (last == '0' ? '1' : '0');
        assertFalse(validator.matches(almost));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "abc",
            "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef0",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdeg",
            " 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    })
    void constructorRejectsMissingOrMalformedConfiguration(String configured) {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new LocalTokenValidator(configured));
        assertTrue(error.getMessage().contains("BRIEFING_LOCAL_TOKEN"));
        if (configured != null && !configured.isBlank()) {
            assertFalse(error.getMessage().contains(configured), "error message must not echo the token");
        }
    }

    @Test
    void acceptsValidTokenAtConstruction() {
        // Must not throw.
        new LocalTokenValidator(VALID);
    }
}
