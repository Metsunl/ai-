package com.team.briefing.service;

/**
 * Raised when the offline demo fixture cannot be read or does not satisfy the snapshot
 * invariants. The message is safe to expose as a job failure summary and never contains
 * local paths or raw parser details.
 */
public class FixtureUnavailableException extends RuntimeException {

    public FixtureUnavailableException(String message) {
        super(message);
    }
}
