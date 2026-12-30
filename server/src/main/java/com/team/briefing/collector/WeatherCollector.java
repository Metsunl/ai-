package com.team.briefing.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.Weather;
import com.team.briefing.service.TimeService;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.stereotype.Component;

/**
 * Collects weather from Open-Meteo (no API key):
 * <ul>
 *   <li>Forecast endpoint: current temperature, today's high/low and precipitation
 *       probability ({@code timezone=Asia/Shanghai}, {@code forecast_days=1}).</li>
 *   <li>Air-quality endpoint: {@code current=<aqi-index>} (default {@code us_aqi}),
 *       fetched concurrently and isolated from the forecast call.</li>
 * </ul>
 * If the forecast fails the whole weather block is {@code null}. If only air quality fails
 * the weather block is still returned with {@code aqi=null},
 * {@code aqi_status="unavailable"} and {@code aqi_updated_at=null} (never 0).
 */
@Component
public class WeatherCollector {

    private static final String ACCEPT_JSON = "application/json";

    private final BriefingProperties properties;
    private final HttpFetcher http;
    private final TimeService time;
    private final ObjectMapper objectMapper;
    private final ExecutorService executor;

    public WeatherCollector(BriefingProperties properties, HttpFetcher http, TimeService time,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.http = http;
        this.time = time;
        this.objectMapper = objectMapper;
        this.executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "briefing-weather");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    /**
     * Fetches forecast and air quality concurrently and assembles the contract weather
     * block. Returns {@code null} when the forecast is unavailable.
     */
    public Weather collect(Instant now) {
        BriefingProperties.Weather config = properties.getCollector().getWeather();
        CompletableFuture<CollectorResult<WeatherForecast>> forecastFuture =
                CompletableFuture.supplyAsync(() -> fetchForecast(config), executor);
        CompletableFuture<CollectorResult<Integer>> airQualityFuture =
                CompletableFuture.supplyAsync(() -> fetchAirQuality(config), executor);

        CollectorResult<WeatherForecast> forecast;
        CollectorResult<Integer> airQuality;
        try {
            forecast = forecastFuture.join();
        } catch (RuntimeException e) {
            forecast = CollectorResult.error("network error");
        }
        try {
            airQuality = airQualityFuture.join();
        } catch (RuntimeException e) {
            airQuality = CollectorResult.error("network error");
        }
        if (forecast == null || !forecast.success() || forecast.value() == null) {
            return null;
        }

        WeatherForecast values = forecast.value();
        boolean aqiAvailable = airQuality != null && airQuality.success()
                && airQuality.value() != null && airQuality.value() >= 0;
        String timestamp = time.format(now);
        return new Weather(
                config.getCity(),
                values.temp(),
                values.high(),
                values.low(),
                values.precip(),
                timestamp,
                aqiAvailable ? airQuality.value() : null,
                aqiAvailable ? "ok" : "unavailable",
                aqiAvailable ? timestamp : null);
    }

    CollectorResult<WeatherForecast> fetchForecast(BriefingProperties.Weather config) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("latitude", formatCoordinate(config.getLatitude()));
        params.put("longitude", formatCoordinate(config.getLongitude()));
        params.put("current", "temperature_2m");
        params.put("daily", "temperature_2m_max,temperature_2m_min,precipitation_probability_max");
        params.put("timezone", config.getTimezone());
        params.put("forecast_days", "1");
        params.put("temperature_unit", config.getTemperatureUnit());
        CollectorResult<FetchedResource> fetched = http.get(buildUrl(config.getForecastUrl(), params), ACCEPT_JSON);
        if (!fetched.success()) {
            return CollectorResult.error(fetched.error());
        }
        try {
            JsonNode root = objectMapper.readTree(fetched.value().body());
            JsonNode current = root.path("current");
            JsonNode daily = root.path("daily");
            BigDecimal temp = decimal(current.path("temperature_2m"));
            BigDecimal high = decimal(firstElement(daily.path("temperature_2m_max")));
            BigDecimal low = decimal(firstElement(daily.path("temperature_2m_min")));
            BigDecimal precip = decimal(firstElement(daily.path("precipitation_probability_max")));
            // All required forecast fields must be present: a missing precipitation
            // probability makes the weather unavailable instead of being reported as 0.
            if (temp == null || high == null || low == null || precip == null) {
                return CollectorResult.error("parse error");
            }
            precip = precip.max(BigDecimal.ZERO).min(new BigDecimal("100"));
            return CollectorResult.ok(new WeatherForecast(
                    normalize(temp), normalize(high), normalize(low), normalize(precip)));
        } catch (Exception e) {
            return CollectorResult.error("parse error");
        }
    }

    CollectorResult<Integer> fetchAirQuality(BriefingProperties.Weather config) {
        String aqiIndex = config.getAqiIndex() == null || config.getAqiIndex().isBlank()
                ? "us_aqi" : config.getAqiIndex().trim();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("latitude", formatCoordinate(config.getLatitude()));
        params.put("longitude", formatCoordinate(config.getLongitude()));
        params.put("current", aqiIndex);
        params.put("timezone", config.getTimezone());
        params.put("forecast_days", "1");
        CollectorResult<FetchedResource> fetched = http.get(buildUrl(config.getAirQualityUrl(), params), ACCEPT_JSON);
        if (!fetched.success()) {
            return CollectorResult.error(fetched.error());
        }
        try {
            JsonNode root = objectMapper.readTree(fetched.value().body());
            JsonNode value = root.path("current").path(aqiIndex);
            if (!value.isNumber()) {
                return CollectorResult.error("parse error");
            }
            double raw = value.asDouble();
            if (Double.isNaN(raw) || Double.isInfinite(raw) || raw < 0) {
                return CollectorResult.error("parse error");
            }
            long rounded = Math.round(raw);
            if (rounded < 0 || rounded > Integer.MAX_VALUE) {
                return CollectorResult.error("parse error");
            }
            return CollectorResult.ok((int) rounded);
        } catch (Exception e) {
            return CollectorResult.error("parse error");
        }
    }

    private static JsonNode firstElement(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray() || arrayNode.isEmpty()) {
            return null;
        }
        return arrayNode.get(0);
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node == null || node.isNull() || !node.isNumber()) {
            return null;
        }
        double value = node.asDouble();
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return BigDecimal.valueOf(value);
    }

    /** Keeps integers integral and strips trailing zeros (for example 15.0 -> 15). */
    private static BigDecimal normalize(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0, RoundingMode.UNNECESSARY);
        }
        return stripped;
    }

    private static String formatCoordinate(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static String buildUrl(String baseUrl, Map<String, String> params) {
        StringBuilder builder = new StringBuilder(baseUrl == null ? "" : baseUrl.trim());
        boolean hasQuery = builder.indexOf("?") >= 0;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            builder.append(hasQuery ? '&' : '?');
            hasQuery = true;
            builder.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return builder.toString();
    }
}
