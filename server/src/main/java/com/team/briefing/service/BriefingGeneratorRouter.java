package com.team.briefing.service;

import com.team.briefing.config.BriefingProperties;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Single {@link ManualBriefingGenerator} used by {@code GenerationService}. Chooses the
 * fixture-based offline generator when {@code briefing.offline=true} (default) and the
 * online weather + RSS + optional LLM pipeline when {@code briefing.offline=false}.
 */
@Component
public class BriefingGeneratorRouter implements ManualBriefingGenerator {

    private final BriefingProperties properties;
    private final OfflineFixtureStore offlineGenerator;
    private final OnlineBriefingGenerator onlineGenerator;

    public BriefingGeneratorRouter(BriefingProperties properties, OfflineFixtureStore offlineGenerator,
            OnlineBriefingGenerator onlineGenerator) {
        this.properties = properties;
        this.offlineGenerator = offlineGenerator;
        this.onlineGenerator = onlineGenerator;
    }

    @Override
    public GenerationResult generate(Instant now, String slot) {
        return properties.isOffline()
                ? offlineGenerator.generate(now, slot)
                : onlineGenerator.generate(now, slot);
    }
}
