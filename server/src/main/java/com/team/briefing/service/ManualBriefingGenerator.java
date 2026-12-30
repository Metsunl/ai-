package com.team.briefing.service;

import java.time.Instant;

/**
 * Produces one structured generation result. {@code slot} is {@code null} for manual
 * refresh or {@code morning}/{@code evening} for automatic slots.
 */
@FunctionalInterface
public interface ManualBriefingGenerator {

    GenerationResult generate(Instant now, String slot);
}
