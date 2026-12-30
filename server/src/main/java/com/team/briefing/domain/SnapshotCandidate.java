package com.team.briefing.domain;

/**
 * Lightweight ready-snapshot descriptor used to pick the latest briefing without loading
 * every snapshot body.
 */
public record SnapshotCandidate(SnapshotSource source, long id, String generatedAt) {
}
