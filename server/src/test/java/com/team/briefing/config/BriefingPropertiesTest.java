package com.team.briefing.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class BriefingPropertiesTest {

    @Test
    void defaultsToOfflineMode() {
        assertTrue(new BriefingProperties().isOffline());
    }

    @Test
    void collectorDefaultsMatchDesign() {
        BriefingProperties properties = new BriefingProperties();
        BriefingProperties.Collector collector = properties.getCollector();
        org.junit.jupiter.api.Assertions.assertEquals(8000, collector.getTimeoutMs());
        org.junit.jupiter.api.Assertions.assertEquals(5, collector.getMaxItemsPerSource());
        org.junit.jupiter.api.Assertions.assertEquals(300, collector.getSummaryMaxLength());

        BriefingProperties.Weather weather = collector.getWeather();
        assertTrue(weather.isEnabled());
        org.junit.jupiter.api.Assertions.assertEquals("成都", weather.getCity());
        org.junit.jupiter.api.Assertions.assertEquals(30.5728, weather.getLatitude());
        org.junit.jupiter.api.Assertions.assertEquals(104.0668, weather.getLongitude());
        org.junit.jupiter.api.Assertions.assertEquals("Asia/Shanghai", weather.getTimezone());
        org.junit.jupiter.api.Assertions.assertEquals("celsius", weather.getTemperatureUnit());
        org.junit.jupiter.api.Assertions.assertEquals("us_aqi", weather.getAqiIndex());
        org.junit.jupiter.api.Assertions.assertEquals("https://api.open-meteo.com/v1/forecast",
                weather.getForecastUrl());
        org.junit.jupiter.api.Assertions.assertEquals("https://air-quality-api.open-meteo.com/v1/air-quality",
                weather.getAirQualityUrl());
    }

    @Test
    void llmSchedulerAndLogsDefaultsMatchDesign() {
        BriefingProperties properties = new BriefingProperties();
        assertTrue(properties.getLlm().isEnabled());
        org.junit.jupiter.api.Assertions.assertEquals("https://api.deepseek.com",
                properties.getLlm().getBaseUrl());
        org.junit.jupiter.api.Assertions.assertEquals("deepseek-chat", properties.getLlm().getModel());
        org.junit.jupiter.api.Assertions.assertEquals(20000, properties.getLlm().getTimeoutMs());
        org.junit.jupiter.api.Assertions.assertEquals(0.2, properties.getLlm().getTemperature(), 1e-9);
        org.junit.jupiter.api.Assertions.assertEquals("prompts/morning.txt",
                properties.getLlm().getPromptPath());
        assertTrue(properties.getScheduler().isEnabled());
        org.junit.jupiter.api.Assertions.assertEquals(
                properties.resolveDataDir().resolve("logs"), properties.resolveLogsDir());

        properties.setLogsDir("build/tmp/custom-briefing-logs");
        org.junit.jupiter.api.Assertions.assertEquals(
                Path.of("build/tmp/custom-briefing-logs").toAbsolutePath().normalize(),
                properties.resolveLogsDir());
    }

    @Test
    void llmTemperatureIsClampedToValidRange() {
        BriefingProperties.Llm llm = new BriefingProperties().getLlm();
        llm.setTemperature(0.7);
        assertEquals(0.7, llm.getTemperature(), 1e-9);
        llm.setTemperature(1.5);
        assertEquals(1.5, llm.getTemperature(), 1e-9);
        llm.setTemperature(-1.0);
        assertEquals(0.0, llm.getTemperature(), 1e-9);
        llm.setTemperature(5.0);
        assertEquals(2.0, llm.getTemperature(), 1e-9);
        llm.setTemperature(Double.POSITIVE_INFINITY);
        assertEquals(2.0, llm.getTemperature(), 1e-9);
        llm.setTemperature(Double.NEGATIVE_INFINITY);
        assertEquals(0.0, llm.getTemperature(), 1e-9);
        llm.setTemperature(Double.NaN);
        assertEquals(0.2, llm.getTemperature(), 1e-9);
    }

    @Test
    void blankDataDirResolvesToAppDataBriefingCard() {
        BriefingProperties properties = new BriefingProperties();
        Path expected;
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            expected = Path.of(appData, "briefing-card").toAbsolutePath().normalize();
        } else {
            expected = Path.of(System.getProperty("user.home", "."), ".briefing-card").toAbsolutePath().normalize();
        }
        assertEquals(expected, properties.resolveDataDir());
        assertEquals(expected.resolve("data.db"), properties.resolveDbFile());
    }

    @Test
    void explicitDataDirOverridesDefault() {
        BriefingProperties properties = new BriefingProperties();
        properties.setDataDir("build/tmp/custom-briefing-data");
        Path expected = Path.of("build/tmp/custom-briefing-data").toAbsolutePath().normalize();
        assertEquals(expected, properties.resolveDataDir());
        assertEquals(expected.resolve("data.db"), properties.resolveDbFile());
    }
}
