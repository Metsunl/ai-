package com.team.briefing.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.Weather;
import com.team.briefing.service.TimeService;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WeatherCollectorTest {

    private static final Instant NOW = Instant.parse("2026-12-29T07:00:00.250Z");
    private static final String OK_FORECAST = "{\"current\":{\"temperature_2m\":12.5},"
            + "\"daily\":{\"temperature_2m_max\":[15.0],\"temperature_2m_min\":[5.5],"
            + "\"precipitation_probability_max\":[30]}}";

    private record MockResponse(int status, String body, long delayMs) {
    }

    private final TimeService time = new TimeService(Clock.fixed(NOW, ZoneOffset.UTC));
    private final Map<String, MockResponse> responses = new ConcurrentHashMap<>();
    private final Map<String, String> lastQueries = new ConcurrentHashMap<>();
    private final List<WeatherCollector> collectors = new ArrayList<>();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private int port;

    @BeforeEach
    void startServer() throws IOException {
        responses.clear();
        lastQueries.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "mock-weather-http");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            lastQueries.put(path, query == null ? "" : query);
            MockResponse response = responses.getOrDefault(path, new MockResponse(404, "{}", 0));
            try {
                if (response.delayMs() > 0) {
                    Thread.sleep(response.delayMs());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(response.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            } catch (IOException ignored) {
                // Client may have timed out and closed the connection.
            } finally {
                exchange.close();
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        collectors.forEach(WeatherCollector::shutdown);
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    private WeatherCollector collector(long timeoutMs, Consumer<BriefingProperties.Weather> customizer) {
        BriefingProperties properties = new BriefingProperties();
        properties.getCollector().setTimeoutMs(timeoutMs);
        BriefingProperties.Weather weather = properties.getCollector().getWeather();
        weather.setForecastUrl("http://127.0.0.1:" + port + "/forecast");
        weather.setAirQualityUrl("http://127.0.0.1:" + port + "/air-quality");
        if (customizer != null) {
            customizer.accept(weather);
        }
        WeatherCollector collector = new WeatherCollector(properties, new HttpFetcher(properties), time,
                new ObjectMapper());
        collectors.add(collector);
        return collector;
    }

    @Test
    void collectsForecastAndAqiWithExpectedQueryParameters() {
        responses.put("/forecast", new MockResponse(200, OK_FORECAST, 0));
        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"us_aqi\":62}}", 0));

        Weather weather = collector(1000, null).collect(NOW);

        assertNotNull(weather);
        assertEquals("成都", weather.city());
        assertEquals(new BigDecimal("12.5"), weather.temp());
        assertEquals(new BigDecimal("15"), weather.high());
        assertEquals(new BigDecimal("5.5"), weather.low());
        assertEquals(new BigDecimal("30"), weather.precip());
        assertEquals("2026-12-29T15:00:00.250+08:00", weather.updatedAt());
        assertEquals(62, weather.aqi());
        assertEquals("ok", weather.aqiStatus());
        assertEquals("2026-12-29T15:00:00.250+08:00", weather.aqiUpdatedAt());

        String forecastQuery = URLDecoder.decode(lastQueries.get("/forecast"), StandardCharsets.UTF_8);
        assertTrue(forecastQuery.contains("latitude=30.5728"), forecastQuery);
        assertTrue(forecastQuery.contains("longitude=104.0668"), forecastQuery);
        assertTrue(forecastQuery.contains("current=temperature_2m"), forecastQuery);
        assertTrue(forecastQuery.contains("daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max"),
                forecastQuery);
        assertTrue(forecastQuery.contains("timezone=Asia/Shanghai"), forecastQuery);
        assertTrue(forecastQuery.contains("forecast_days=1"), forecastQuery);
        assertTrue(forecastQuery.contains("temperature_unit=celsius"), forecastQuery);

        String airQuery = URLDecoder.decode(lastQueries.get("/air-quality"), StandardCharsets.UTF_8);
        assertTrue(airQuery.contains("latitude=30.5728"), airQuery);
        assertTrue(airQuery.contains("longitude=104.0668"), airQuery);
        assertTrue(airQuery.contains("current=us_aqi"), airQuery);
        assertTrue(airQuery.contains("timezone=Asia/Shanghai"), airQuery);
    }

    @Test
    void aqiFailureKeepsWeatherWithUnavailableAqiAndNeverZero() {
        responses.put("/forecast", new MockResponse(200, OK_FORECAST, 0));
        responses.put("/air-quality", new MockResponse(503, "{}", 0));
        WeatherCollector collector = collector(1000, null);

        Weather unavailableByHttp = collector.collect(NOW);
        assertNotNull(unavailableByHttp);
        assertEquals(new BigDecimal("12.5"), unavailableByHttp.temp());
        assertNull(unavailableByHttp.aqi());
        assertEquals("unavailable", unavailableByHttp.aqiStatus());
        assertNull(unavailableByHttp.aqiUpdatedAt());

        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"us_aqi\":null}}", 0));
        Weather unavailableByNull = collector.collect(NOW);
        assertNotNull(unavailableByNull);
        assertNull(unavailableByNull.aqi());
        assertEquals("unavailable", unavailableByNull.aqiStatus());
        assertNull(unavailableByNull.aqiUpdatedAt());

        responses.put("/air-quality", new MockResponse(200, "{\"current\":{}}", 0));
        Weather unavailableByMissing = collector.collect(NOW);
        assertNotNull(unavailableByMissing);
        assertNull(unavailableByMissing.aqi());
        assertEquals("unavailable", unavailableByMissing.aqiStatus());

        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"us_aqi\":-5}}", 0));
        Weather unavailableByNegative = collector.collect(NOW);
        assertNotNull(unavailableByNegative);
        assertNull(unavailableByNegative.aqi());
        assertEquals("unavailable", unavailableByNegative.aqiStatus());
    }

    @Test
    void forecastFailureReturnsNullWeather() {
        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"us_aqi\":62}}", 0));
        WeatherCollector collector = collector(1000, null);

        responses.put("/forecast", new MockResponse(503, "{}", 0));
        assertNull(collector.collect(NOW));

        responses.put("/forecast", new MockResponse(200, "not json", 0));
        assertNull(collector.collect(NOW));

        responses.put("/forecast", new MockResponse(200, "{\"current\":{}}", 0));
        assertNull(collector.collect(NOW));

        responses.put("/forecast", new MockResponse(200,
                "{\"current\":{\"temperature_2m\":7},\"daily\":{\"temperature_2m_max\":[11]}}", 0));
        assertNull(collector.collect(NOW));

        // Missing precipitation probability is incomplete data: weather is unavailable
        // instead of silently reporting 0.
        responses.put("/forecast", new MockResponse(200,
                "{\"current\":{\"temperature_2m\":7},\"daily\":{\"temperature_2m_max\":[11],"
                        + "\"temperature_2m_min\":[4]}}", 0));
        assertNull(collector.collect(NOW));
        responses.put("/forecast", new MockResponse(200,
                "{\"current\":{\"temperature_2m\":7},\"daily\":{\"temperature_2m_max\":[11],"
                        + "\"temperature_2m_min\":[4],\"precipitation_probability_max\":[null]}}", 0));
        assertNull(collector.collect(NOW));

        // An explicit 0% precipitation probability remains valid.
        responses.put("/forecast", new MockResponse(200,
                "{\"current\":{\"temperature_2m\":7},\"daily\":{\"temperature_2m_max\":[11],"
                        + "\"temperature_2m_min\":[4],\"precipitation_probability_max\":[0]}}", 0));
        Weather zeroPrecip = collector.collect(NOW);
        assertNotNull(zeroPrecip);
        assertEquals(new BigDecimal("0"), zeroPrecip.precip());
    }

    @Test
    void customAqiIndexCityAndCoordinatesAreUsed() {
        responses.put("/forecast", new MockResponse(200, OK_FORECAST, 0));
        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"european_aqi\":41}}", 0));

        WeatherCollector collector = collector(1000, weather -> {
            weather.setAqiIndex("european_aqi");
            weather.setCity("上海");
            weather.setLatitude(31.2304);
            weather.setLongitude(121.4737);
        });
        Weather weather = collector.collect(NOW);

        assertNotNull(weather);
        assertEquals("上海", weather.city());
        assertEquals(41, weather.aqi());
        assertEquals("ok", weather.aqiStatus());
        String airQuery = URLDecoder.decode(lastQueries.get("/air-quality"), StandardCharsets.UTF_8);
        assertTrue(airQuery.contains("current=european_aqi"), airQuery);
        assertTrue(airQuery.contains("latitude=31.2304"), airQuery);
        assertTrue(airQuery.contains("longitude=121.4737"), airQuery);
        String forecastQuery = URLDecoder.decode(lastQueries.get("/forecast"), StandardCharsets.UTF_8);
        assertTrue(forecastQuery.contains("latitude=31.2304"), forecastQuery);
        assertTrue(forecastQuery.contains("longitude=121.4737"), forecastQuery);
    }

    @Test
    void timeoutIsIsolatedBetweenForecastAndAqi() {
        long timeoutMs = 250;
        WeatherCollector collector = collector(timeoutMs, null);

        // AQI slow, forecast fast: weather still available, AQI marked unavailable.
        responses.put("/forecast", new MockResponse(200, OK_FORECAST, 0));
        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"us_aqi\":62}}", 900));
        long started = System.nanoTime();
        Weather weather = collector.collect(NOW);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertNotNull(weather);
        assertNull(weather.aqi());
        assertEquals("unavailable", weather.aqiStatus());
        assertNull(weather.aqiUpdatedAt());
        assertTrue(elapsedMs < 800, "AQI timeout should not wait for the slow response: " + elapsedMs + " ms");

        // Forecast slow, AQI fast: forecast timeout makes weather unavailable.
        responses.put("/forecast", new MockResponse(200, OK_FORECAST, 900));
        responses.put("/air-quality", new MockResponse(200, "{\"current\":{\"us_aqi\":62}}", 0));
        started = System.nanoTime();
        Weather unavailable = collector.collect(NOW);
        elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertNull(unavailable);
        assertTrue(elapsedMs < 800, "forecast timeout should be bounded: " + elapsedMs + " ms");
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
