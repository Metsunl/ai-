package com.team.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.service.StartupInitializer;
import com.team.briefing.support.ContractFixtures;
import com.team.briefing.support.TestApiClient;
import com.team.briefing.support.TestApiClient.Response;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end online collection test: {@code briefing.offline=false} with a local mock HTTP
 * server acting as Open-Meteo forecast/air-quality and three RSS/Atom feeds. No public
 * network access is used.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OnlineCollectionIntegrationTest {

    private static final String TOKEN =
            "4444444444444444444444444444444444444444444444444444444444444444";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-online-it-");
    private static final String FORECAST_OK = "{\"current\":{\"temperature_2m\":12.5},"
            + "\"daily\":{\"temperature_2m_max\":[15.0],\"temperature_2m_min\":[5.5],"
            + "\"precipitation_probability_max\":[30]}}";
    private static final String AIR_OK = "{\"current\":{\"us_aqi\":62}}";

    private record MockReply(int status, String contentType, String body, long delayMs) {
    }

    private static final HttpServer MOCK;
    private static final ExecutorService MOCK_EXECUTOR;
    private static final int MOCK_PORT;
    private static final Map<String, Supplier<MockReply>> ROUTES = new ConcurrentHashMap<>();
    private static final Map<String, String> LAST_QUERIES = new ConcurrentHashMap<>();
    private static final AtomicInteger ACTIVE_REQUESTS = new AtomicInteger();
    private static final AtomicInteger MAX_CONCURRENT_REQUESTS = new AtomicInteger();

    static {
        try {
            MOCK_EXECUTOR = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "mock-online-http");
                thread.setDaemon(true);
                return thread;
            });
            MOCK = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MOCK.setExecutor(MOCK_EXECUTOR);
            MOCK.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String rawQuery = exchange.getRequestURI().getRawQuery();
                LAST_QUERIES.put(path, rawQuery == null ? "" : rawQuery);
                Supplier<MockReply> route = ROUTES.get(path);
                MockReply reply = route == null
                        ? new MockReply(404, "text/plain; charset=utf-8", "not found", 0)
                        : route.get();
                MAX_CONCURRENT_REQUESTS.accumulateAndGet(ACTIVE_REQUESTS.incrementAndGet(), Math::max);
                try {
                    if (reply.delayMs() > 0) {
                        try {
                            Thread.sleep(reply.delayMs());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                    try {
                        exchange.getResponseHeaders().set("Content-Type", reply.contentType());
                        exchange.sendResponseHeaders(reply.status(), bytes.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(bytes);
                        }
                    } catch (IOException ignored) {
                        // Client may have timed out and closed the connection.
                    }
                } finally {
                    ACTIVE_REQUESTS.decrementAndGet();
                    exchange.close();
                }
            });
            MOCK.start();
            MOCK_PORT = MOCK.getAddress().getPort();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static String mockUrl(String path) {
        return "http://127.0.0.1:" + MOCK_PORT + path;
    }

    private static void route(String path, Supplier<MockReply> supplier) {
        ROUTES.put(path, supplier);
    }

    private static String rfc1123(Instant instant) {
        return DateTimeFormatter.RFC_1123_DATE_TIME.format(instant.atZone(ZoneOffset.UTC));
    }

    private static String iso8601(Instant instant) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atOffset(ZoneOffset.ofHours(8)));
    }

    private static MockReply okXml(String body) {
        return new MockReply(200, "application/xml; charset=utf-8", body, 0);
    }

    private static MockReply error(int status) {
        return new MockReply(status, "text/plain; charset=utf-8", "error", 0);
    }

    private static String hnRss(Instant now) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<rss version=\"2.0\"><channel><title>Hacker News</title>"
                + "<link>https://news.ycombinator.com/</link>"
                + "<item><title>示例新闻：本地优先应用发布</title>"
                + "<link>https://example.com/news/local-first?utm_source=rss&amp;id=1</link>"
                + "<description><![CDATA[<p>这是 <b>Hacker News</b> 的描述，包含 HTML 标签与正文。</p>]]></description>"
                + "<pubDate>" + rfc1123(now.minus(Duration.ofMinutes(30))) + "</pubDate></item>"
                + "<item><title>HN 第二条：AI 工具更新</title>"
                + "<link>https://example.com/news/hn-ai-tools</link>"
                + "<description>Hacker News 第二条摘要</description>"
                + "<pubDate>" + rfc1123(now.minus(Duration.ofMinutes(90))) + "</pubDate></item>"
                + "<item><title>重复链接旧条目</title>"
                + "<link>https://EXAMPLE.COM:443/news/local-first?id=1#frag</link>"
                + "<description>older duplicate</description>"
                + "<pubDate>" + rfc1123(now.minus(Duration.ofMinutes(50))) + "</pubDate></item>"
                + "<item><title>过旧条目</title><link>https://example.com/news/too-old</link>"
                + "<description>old</description><pubDate>" + rfc1123(now.minus(Duration.ofHours(13)))
                + "</pubDate></item>"
                + "<item><title>非法链接条目</title><link>javascript:alert(1)</link>"
                + "<description>bad</description><pubDate>" + rfc1123(now.minus(Duration.ofMinutes(20)))
                + "</pubDate></item>"
                + "</channel></rss>";
    }

    private static String sspaiAtom(Instant now) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>少数派</title>"
                + "<entry><title>示例新闻：本地优先应用发布 - 少数派</title>"
                + "<link rel=\"alternate\" href=\"https://sspai.com/post/1001\"/>"
                + "<id>tag:sspai.com,2026:1001</id>"
                + "<published>" + iso8601(now.minus(Duration.ofMinutes(40))) + "</published>"
                + "<updated>" + iso8601(now.minus(Duration.ofMinutes(40))) + "</updated>"
                + "<summary type=\"html\">&lt;p&gt;少数派相似标题摘要&lt;/p&gt;</summary></entry>"
                + "<entry><title>少数派独立文章：桌面效率工具推荐</title>"
                + "<link rel=\"alternate\" href=\"https://sspai.com/post/1002\"/>"
                + "<id>tag:sspai.com,2026:1002</id>"
                + "<published>" + iso8601(now.minus(Duration.ofHours(2))) + "</published>"
                + "<summary type=\"html\">&lt;p&gt;效率工具&lt;/p&gt;</summary></entry>"
                + "</feed>";
    }

    private static String tcRss(Instant now) {
        String longDescription = "TechCrunch AI 摘要内容 ".repeat(40);
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<rss version=\"2.0\"><channel><title>TechCrunch AI</title>"
                + "<item><title>TechCrunch AI：模型评测新进展</title>"
                + "<link>https://techcrunch.com/2026/12/29/ai-benchmark/?utm_source=feed</link>"
                + "<description>" + longDescription + "</description>"
                + "<pubDate>" + rfc1123(now.minus(Duration.ofMinutes(180))) + "</pubDate></item>"
                + "</channel></rss>";
    }

    private static void resetRoutesToSuccess() {
        route("/forecast", () -> new MockReply(200, "application/json", FORECAST_OK, 0));
        route("/air-quality", () -> new MockReply(200, "application/json", AIR_OK, 0));
        route("/rss/hn", () -> okXml(hnRss(Instant.now())));
        route("/rss/sspai", () -> okXml(sspaiAtom(Instant.now())));
        route("/atom/tc", () -> okXml(tcRss(Instant.now())));
    }

    private static void failAllRoutes() {
        route("/forecast", () -> error(503));
        route("/air-quality", () -> error(503));
        route("/rss/hn", () -> error(500));
        route("/rss/sspai", () -> error(500));
        route("/atom/tc", () -> error(500));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("briefing.data-dir", DATA_DIR::toString);
        registry.add("briefing.fixtures-dir", () -> ContractFixtures.dataFixturesDir().toString());
        registry.add("BRIEFING_LOCAL_TOKEN", () -> TOKEN);
        registry.add("briefing.offline", () -> "false");
        // 8.3 coverage keeps the local summary strategy and disables time-dependent scheduling.
        registry.add("briefing.llm.enabled", () -> "false");
        registry.add("briefing.scheduler.enabled", () -> "false");
        registry.add("briefing.collector.timeout-ms", () -> "1000");
        registry.add("briefing.collector.weather.forecast-url", () -> mockUrl("/forecast"));
        registry.add("briefing.collector.weather.air-quality-url", () -> mockUrl("/air-quality"));
        registry.add("briefing.collector.rss.sources[0].name", () -> "Hacker News");
        registry.add("briefing.collector.rss.sources[0].url", () -> mockUrl("/rss/hn"));
        registry.add("briefing.collector.rss.sources[1].name", () -> "少数派");
        registry.add("briefing.collector.rss.sources[1].url", () -> mockUrl("/rss/sspai"));
        registry.add("briefing.collector.rss.sources[2].name", () -> "TechCrunch AI");
        registry.add("briefing.collector.rss.sources[2].url", () -> mockUrl("/atom/tc"));
    }

    @AfterAll
    static void stopMockServer() {
        if (MOCK != null) {
            MOCK.stop(0);
        }
        if (MOCK_EXECUTOR != null) {
            MOCK_EXECUTOR.shutdownNow();
        }
    }

    @LocalServerPort
    private int port;
    private TestApiClient api;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StartupInitializer startupInitializer;
    @Autowired
    private BriefingProperties properties;

    @BeforeEach
    void reset() {
        api = new TestApiClient(port);
        LAST_QUERIES.clear();
        ACTIVE_REQUESTS.set(0);
        MAX_CONCURRENT_REQUESTS.set(0);
        resetRoutesToSuccess();
        jdbc.update("DELETE FROM todos");
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        // Online mode: recovers interrupted jobs only, never seeds demo data.
        startupInitializer.afterPropertiesSet();
    }

    private long startGenerate() {
        Response accepted = api.post("/api/briefing/generate", TOKEN, null, null);
        assertEquals(202, accepted.status(), "body: " + accepted.body());
        JsonNode body = accepted.json();
        ContractFixtures.assertValid("briefingGenerateAcceptedResponse", body);
        assertEquals("queued", body.get("data").get("status").asText());
        return body.get("data").get("job_id").asLong();
    }

    private JsonNode awaitJob(long jobId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            Response response = api.get("/api/briefing/jobs/" + jobId, TOKEN);
            assertEquals(200, response.status(), "body: " + response.body());
            JsonNode envelope = response.json();
            ContractFixtures.assertValid("briefingJobResponse", envelope);
            last = envelope.get("data");
            String status = last.get("status").asText();
            if ("succeeded".equals(status) || "failed".equals(status)) {
                return last;
            }
            Thread.sleep(20);
        }
        fail("job " + jobId + " did not finish in time: " + last);
        return null;
    }

    private JsonNode latestData() {
        Response response = api.get("/api/briefing/latest", TOKEN);
        assertEquals(200, response.status(), "body: " + response.body());
        JsonNode envelope = response.json();
        ContractFixtures.assertValid("briefingLatestResponse", envelope);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(envelope.get("data")));
        return envelope.get("data");
    }

    private static List<String> sourceNames(JsonNode briefing) {
        List<String> names = new ArrayList<>();
        for (JsonNode source : briefing.get("sources")) {
            names.add(source.get("name").asText());
        }
        return names;
    }

    private static List<String> newsTitles(JsonNode briefing) {
        List<String> titles = new ArrayList<>();
        for (JsonNode item : briefing.get("news")) {
            titles.add(item.get("title").asText());
        }
        return titles;
    }

    private static String decode(String rawQuery) {
        return URLDecoder.decode(rawQuery == null ? "" : rawQuery, StandardCharsets.UTF_8);
    }

    @Test
    void onlineModeStartsEmptyAndUsesMockConfiguration() {
        assertFalse(properties.isOffline());
        assertEquals(3, properties.getCollector().getRss().getSources().size());
        assertEquals("Hacker News", properties.getCollector().getRss().getSources().get(0).getName());
        assertEquals(mockUrl("/rss/hn"), properties.getCollector().getRss().getSources().get(0).getUrl());
        assertEquals("少数派", properties.getCollector().getRss().getSources().get(1).getName());
        assertEquals("TechCrunch AI", properties.getCollector().getRss().getSources().get(2).getName());

        // No demo fixture seeding in online mode.
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM briefings", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class));
        Response response = api.get("/api/briefing/latest", TOKEN);
        assertEquals(200, response.status());
        assertEquals(ContractFixtures.fixture("briefing-latest.empty.json"), response.json());
    }

    @Test
    void onlineManualGenerateCollectsWeatherNewsAndSources() throws Exception {
        long jobId = startGenerate();
        JsonNode job = awaitJob(jobId);
        assertEquals("succeeded", job.get("status").asText(), "job: " + job);
        assertEquals("manual", job.get("trigger").asText());
        assertTrue(job.get("slot").isNull());
        assertTrue(job.get("error").isNull());

        JsonNode data = latestData();
        JsonNode briefing = data.get("briefing");
        assertNotNull(briefing);
        assertEquals("ready", briefing.get("status").asText());
        assertTrue(briefing.get("slot").isNull());
        assertEquals(LocalDate.now(BUSINESS_ZONE).toString(), briefing.get("date").asText());
        assertFalse(Instant.parse(job.get("finished_at").asText())
                .isBefore(Instant.parse(briefing.get("generated_at").asText())));
        assertFalse(data.get("is_stale").asBoolean());
        assertEquals("succeeded", data.get("last_attempt").get("status").asText());
        assertTrue(data.get("last_attempt").get("error").isNull());

        JsonNode weather = briefing.get("weather");
        assertNotNull(weather);
        assertEquals("成都", weather.get("city").asText());
        assertEquals(12.5, weather.get("temp").asDouble());
        assertEquals(15.0, weather.get("high").asDouble());
        assertEquals(5.5, weather.get("low").asDouble());
        assertEquals(30.0, weather.get("precip").asDouble());
        assertEquals(62, weather.get("aqi").asInt());
        assertEquals("ok", weather.get("aqi_status").asText());
        assertEquals(briefing.get("generated_at").asText(), weather.get("updated_at").asText());
        assertEquals(briefing.get("generated_at").asText(), weather.get("aqi_updated_at").asText());

        // Requests sent to Open-Meteo-compatible endpoints carry the configured parameters.
        String forecastQuery = decode(LAST_QUERIES.get("/forecast"));
        assertTrue(forecastQuery.contains("latitude=30.5728"), forecastQuery);
        assertTrue(forecastQuery.contains("longitude=104.0668"), forecastQuery);
        assertTrue(forecastQuery.contains("timezone=Asia/Shanghai"), forecastQuery);
        assertTrue(forecastQuery.contains("forecast_days=1"), forecastQuery);
        assertTrue(forecastQuery.contains("temperature_unit=celsius"), forecastQuery);
        assertTrue(forecastQuery.contains("current=temperature_2m"), forecastQuery);
        String airQuery = decode(LAST_QUERIES.get("/air-quality"));
        assertTrue(airQuery.contains("current=us_aqi"), airQuery);
        assertTrue(airQuery.contains("latitude=30.5728"), airQuery);
        assertTrue(airQuery.contains("timezone=Asia/Shanghai"), airQuery);

        // Sources keep configured order and reflect kept counts after dedupe/filtering.
        assertEquals(List.of("Hacker News", "少数派", "TechCrunch AI"), sourceNames(briefing));
        assertEquals("ok", briefing.get("sources").get(0).get("status").asText());
        assertEquals(2, briefing.get("sources").get(0).get("items").asInt());
        assertEquals("ok", briefing.get("sources").get(1).get("status").asText());
        assertEquals(1, briefing.get("sources").get(1).get("items").asInt());
        assertEquals("ok", briefing.get("sources").get(2).get("status").asText());
        assertEquals(1, briefing.get("sources").get(2).get("items").asInt());

        assertEquals(List.of(
                "示例新闻：本地优先应用发布",
                "HN 第二条：AI 工具更新",
                "少数派独立文章：桌面效率工具推荐",
                "TechCrunch AI：模型评测新进展"), newsTitles(briefing));
        assertEquals("示例新闻：本地优先应用发布", briefing.get("headline").asText());

        JsonNode first = briefing.get("news").get(0);
        assertEquals("https://example.com/news/local-first?id=1", first.get("url").asText());
        assertEquals("这是 Hacker News 的描述，包含 HTML 标签与正文。", first.get("summary").asText());
        assertEquals("Hacker News", first.get("source").asText());
        assertTrue(first.get("published_at").asText().endsWith("+08:00"));
        long minutesBeforeGeneration = Duration.between(
                Instant.parse(first.get("published_at").asText()),
                Instant.parse(briefing.get("generated_at").asText())).toSeconds() / 60;
        assertTrue(minutesBeforeGeneration >= 29 && minutesBeforeGeneration <= 30,
                "expected the item to be about 30 minutes old, was " + minutesBeforeGeneration + " min");

        for (JsonNode item : briefing.get("news")) {
            String url = item.get("url").asText();
            assertTrue(url.startsWith("https://"), url);
            assertFalse(url.contains("utm_"), url);
            assertFalse(url.contains("#"), url);
            assertFalse(item.get("summary").asText().isBlank());
            assertTrue(item.get("published_at").asText().endsWith("+08:00"));
            assertFalse(item.get("title").asText().contains("重复链接"));
            assertFalse(item.get("title").asText().contains("过旧"));
            assertFalse(item.get("title").asText().contains("非法链接"));
        }
        // Older cross-source duplicate by similar title (sspai 1001) is dropped; the URL
        // duplicate in Hacker News keeps only the normalized newest URL.
        assertTrue(briefing.get("news").findValuesAsText("url").stream()
                .noneMatch(url -> url.contains("sspai.com/post/1001")));
        assertTrue(briefing.get("news").findValuesAsText("url").stream()
                .anyMatch(url -> url.equals("https://sspai.com/post/1002")));
        assertTrue(briefing.get("news").findValuesAsText("url").stream()
                .anyMatch(url -> url.equals("https://techcrunch.com/2026/12/29/ai-benchmark/")));

        JsonNode tc = briefing.get("news").get(3);
        int summaryLength = tc.get("summary").asText().codePointCount(0, tc.get("summary").asText().length());
        assertTrue(summaryLength <= 300, "summary length " + summaryLength);
        assertTrue(tc.get("summary").asText().endsWith("…"));

        // Online manual refresh writes a briefing version, never an automatic (date, slot) row.
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM briefings", Long.class));
    }

    @Test
    void partialFailuresKeepSnapshotWithErrorStatusesAndUnavailableAqi() throws Exception {
        route("/rss/hn", () -> error(500));
        route("/rss/sspai", () -> new MockReply(200, "application/xml; charset=utf-8",
                "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel/></rss>", 2500));
        route("/air-quality", () -> error(503));
        // /forecast and /atom/tc stay on the default success routes.

        long jobId = startGenerate();
        JsonNode job = awaitJob(jobId);
        assertEquals("succeeded", job.get("status").asText(), "job: " + job);

        JsonNode data = latestData();
        JsonNode briefing = data.get("briefing");
        assertNotNull(briefing);
        assertFalse(data.get("is_stale").asBoolean());

        // Weather is available; AQI failure is isolated and never shown as 0.
        JsonNode weather = briefing.get("weather");
        assertNotNull(weather);
        assertEquals(12.5, weather.get("temp").asDouble());
        assertTrue(weather.get("aqi").isNull());
        assertEquals("unavailable", weather.get("aqi_status").asText());
        assertTrue(weather.get("aqi_updated_at").isNull());
        assertEquals("成都", weather.get("city").asText());

        // Sources: HTTP 500 error + timeout error + one healthy Atom/RSS source.
        assertEquals(List.of("Hacker News", "少数派", "TechCrunch AI"), sourceNames(briefing));
        JsonNode hn = briefing.get("sources").get(0);
        assertEquals("error", hn.get("status").asText());
        assertEquals("http 500", hn.get("error").asText());
        assertFalse(hn.has("items"));
        JsonNode sspai = briefing.get("sources").get(1);
        assertEquals("error", sspai.get("status").asText());
        assertEquals("timeout", sspai.get("error").asText());
        assertFalse(sspai.has("items"));
        JsonNode tc = briefing.get("sources").get(2);
        assertEquals("ok", tc.get("status").asText());
        assertEquals(1, tc.get("items").asInt());
        assertFalse(tc.has("error"));

        assertEquals(List.of("TechCrunch AI：模型评测新进展"), newsTitles(briefing));
        assertEquals("TechCrunch AI：模型评测新进展", briefing.get("headline").asText());
        for (JsonNode source : briefing.get("sources")) {
            if (source.has("error")) {
                String error = source.get("error").asText();
                assertFalse(error.contains("http://"), error);
                assertFalse(error.contains("127.0.0.1"), error);
            }
        }
    }

    @Test
    void weatherFailureStillProducesRssOnlySnapshot() throws Exception {
        route("/forecast", () -> error(503));
        route("/air-quality", () -> error(503));

        long jobId = startGenerate();
        JsonNode job = awaitJob(jobId);
        assertEquals("succeeded", job.get("status").asText(), "job: " + job);

        JsonNode data = latestData();
        JsonNode briefing = data.get("briefing");
        assertTrue(briefing.get("weather").isNull());
        assertEquals(4, briefing.get("news").size());
        assertEquals(3, briefing.get("sources").size());
        for (JsonNode source : briefing.get("sources")) {
            assertEquals("ok", source.get("status").asText());
        }
        assertEquals("示例新闻：本地优先应用发布", briefing.get("headline").asText());
        assertFalse(data.get("is_stale").asBoolean());
    }

    @Test
    void emptyFeedsAndWeatherStillSucceedWithTruthfulStatuses() throws Exception {
        route("/rss/hn", () -> okXml("<?xml version=\"1.0\"?><rss version=\"2.0\"><channel>"
                + "<title>Empty HN</title></channel></rss>"));
        route("/rss/sspai", () -> okXml("<?xml version=\"1.0\"?><feed xmlns=\"http://www.w3.org/2005/Atom\">"
                + "<title>Empty Atom</title></feed>"));
        route("/atom/tc", () -> error(500));

        long jobId = startGenerate();
        JsonNode job = awaitJob(jobId);
        assertEquals("succeeded", job.get("status").asText(), "job: " + job);

        JsonNode data = latestData();
        JsonNode briefing = data.get("briefing");
        assertNotNull(briefing.get("weather"));
        assertTrue(briefing.get("news").isEmpty());
        assertEquals("今日暂无新资讯", briefing.get("headline").asText());
        JsonNode hn = briefing.get("sources").get(0);
        assertEquals("empty", hn.get("status").asText());
        assertEquals(0, hn.get("items").asInt());
        assertFalse(hn.has("error"));
        JsonNode sspai = briefing.get("sources").get(1);
        assertEquals("empty", sspai.get("status").asText());
        assertEquals(0, sspai.get("items").asInt());
        JsonNode tc = briefing.get("sources").get(2);
        assertEquals("error", tc.get("status").asText());
        assertEquals("http 500", tc.get("error").asText());
        assertFalse(data.get("is_stale").asBoolean());
    }

    @Test
    void allSourcesUnavailableFailsJobAndPreservesOldSnapshot() throws Exception {
        // First create a healthy snapshot.
        JsonNode firstJob = awaitJob(startGenerate());
        assertEquals("succeeded", firstJob.get("status").asText());
        JsonNode previous = latestData();
        JsonNode previousBriefing = previous.get("briefing");
        String previousGeneratedAt = previousBriefing.get("generated_at").asText();

        // Now every RSS source and weather fail.
        failAllRoutes();
        JsonNode failedJob = awaitJob(startGenerate());
        assertEquals("failed", failedJob.get("status").asText());
        String error = failedJob.get("error").asText();
        assertFalse(error.isBlank());
        assertFalse(error.contains("http://"), error);
        assertFalse(error.contains("127.0.0.1"), error);
        assertNotNull(failedJob.get("finished_at").textValue());

        JsonNode data = latestData();
        assertEquals(previousBriefing, data.get("briefing"));
        assertEquals(previousGeneratedAt, data.get("briefing").get("generated_at").asText());
        assertTrue(data.get("is_stale").asBoolean());
        assertEquals("failed", data.get("last_attempt").get("status").asText());
        assertEquals(error, data.get("last_attempt").get("error").asText());
        assertTrue(Instant.parse(data.get("last_attempt").get("finished_at").asText())
                .isAfter(Instant.parse(previousGeneratedAt)));
        // The failed attempt did not add a new version.
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));

        // First-ever attempt failure with no previous snapshot.
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        startupInitializer.afterPropertiesSet();
        JsonNode failedFirst = awaitJob(startGenerate());
        assertEquals("failed", failedFirst.get("status").asText());
        JsonNode emptyData = latestData();
        assertTrue(emptyData.get("briefing").isNull());
        assertFalse(emptyData.get("is_stale").asBoolean());
        assertEquals("failed", emptyData.get("last_attempt").get("status").asText());
        assertEquals(failedFirst.get("error").asText(), emptyData.get("last_attempt").get("error").asText());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));
    }

    @Test
    void onlineCollectionRunsSourcesAndWeatherConcurrently() throws Exception {
        long delayMs = 600;
        route("/forecast", () -> new MockReply(200, "application/json", FORECAST_OK, delayMs));
        route("/air-quality", () -> new MockReply(200, "application/json", AIR_OK, delayMs));
        route("/rss/hn", () -> new MockReply(200, "application/xml; charset=utf-8", hnRss(Instant.now()), delayMs));
        route("/rss/sspai", () -> new MockReply(200, "application/xml; charset=utf-8", sspaiAtom(Instant.now()), delayMs));
        route("/atom/tc", () -> new MockReply(200, "application/xml; charset=utf-8", tcRss(Instant.now()), delayMs));

        long started = System.nanoTime();
        long jobId = startGenerate();
        JsonNode job = awaitJob(jobId);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals("succeeded", job.get("status").asText(), "job: " + job);
        // 5 endpoints × 600 ms: fully serial would take >= 3000 ms.
        assertTrue(elapsedMs < 1200, "collection should be concurrent, elapsed=" + elapsedMs + " ms");
        assertTrue(MAX_CONCURRENT_REQUESTS.get() >= 4,
                "expected concurrent in-flight requests, max was " + MAX_CONCURRENT_REQUESTS.get());
        JsonNode data = latestData();
        assertEquals(4, data.get("briefing").get("news").size());
    }
}
