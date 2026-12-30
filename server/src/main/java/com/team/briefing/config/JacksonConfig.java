package com.team.briefing.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JacksonConfig {

    /**
     * Request parsing is strict: duplicate keys and trailing tokens are rejected so that
     * malformed JSON never silently maps to a partial update. BigDecimal values are always
     * written in plain notation (for example {@code 20} instead of {@code 2E+1}) so
     * snapshot content stays identical to the shared fixtures.
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer strictJsonCustomizer() {
        return builder -> builder.featuresToEnable(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                JsonParser.Feature.STRICT_DUPLICATE_DETECTION,
                JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
    }
}
