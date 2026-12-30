package com.team.briefing.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.team.briefing.collector.CollectedItem;
import com.team.briefing.collector.SourceFetchResult;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.domain.BriefingSnapshot;
import com.team.briefing.domain.NewsItem;
import com.team.briefing.domain.SourceStatus;
import com.team.briefing.domain.Weather;
import com.team.briefing.service.TimeService;
import com.team.briefing.support.ContractFixtures;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PipelineServiceTest {

    /** 2026-12-29 18:00:00 Asia/Shanghai. */
    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");

    private final TimeService time = new TimeService(Clock.fixed(NOW, ZoneOffset.UTC));
    private final ObjectMapper mapper = new ObjectMapper();

    private PipelineService pipeline(int maxPerSource, int summaryMax) {
        BriefingProperties properties = new BriefingProperties();
        properties.getCollector().setMaxItemsPerSource(maxPerSource);
        properties.getCollector().setSummaryMaxLength(summaryMax);
        return new PipelineService(properties, time);
    }

    private static String at(String time) {
        return "2026-12-29T" + time + "+08:00";
    }

    private static CollectedItem item(String source, String title, String url, String summary, String publishedAt) {
        Instant published = publishedAt == null ? null : OffsetDateTime.parse(publishedAt).toInstant();
        return new CollectedItem(source, title, url, summary, published);
    }

    private static SourceFetchResult ok(String name, CollectedItem... items) {
        return SourceFetchResult.ok(name, List.of(items));
    }

    private static SourceFetchResult err(String name, String error) {
        return SourceFetchResult.error(name, error);
    }

    private void assertValidSnapshot(BriefingSnapshot snapshot) throws Exception {
        ObjectNode lastAttempt = mapper.createObjectNode();
        lastAttempt.put("status", "succeeded");
        lastAttempt.put("finished_at", snapshot.generatedAt());
        lastAttempt.putNull("error");
        ObjectNode data = mapper.createObjectNode();
        data.set("briefing", mapper.readTree(mapper.writeValueAsString(snapshot)));
        data.put("is_stale", false);
        data.set("last_attempt", lastAttempt);
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("schema_version", 1);
        envelope.set("data", data);
        envelope.putNull("error");
        ContractFixtures.assertValid("briefingLatestResponse", envelope);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(data));
    }

    private static List<String> titles(BriefingSnapshot snapshot) {
        List<String> titles = new ArrayList<>();
        for (NewsItem item : snapshot.news()) {
            titles.add(item.title());
        }
        return titles;
    }

    private static NewsItem newsByUrl(BriefingSnapshot snapshot, String url) {
        return snapshot.news().stream().filter(item -> item.url().equals(url)).findFirst().orElse(null);
    }

    @Test
    void manualAndMorningUseLastTwelveHours_eveningUsesSameDay0800() throws Exception {
        CollectedItem[] items = {
                item("S", "06:00 边界", "https://example.com/1", "s1", at("06:00:00")),
                item("S", "05:59 太旧", "https://example.com/2", "s2", at("05:59:59")),
                item("S", "08:00 边界", "https://example.com/3", "s3", at("08:00:00")),
                item("S", "07:59 晚报外", "https://example.com/4", "s4", at("07:59:59")),
                item("S", "18:00 当前", "https://example.com/5", "s5", at("18:00:00")),
                item("S", "18:00:01 未来", "https://example.com/6", "s6", at("18:00:01")),
        };
        List<SourceFetchResult> results = List.of(ok("S", items));
        PipelineService pipeline = pipeline(10, 300);

        for (String slot : new String[] {null, "morning"}) {
            BriefingSnapshot snapshot = pipeline.buildSnapshot(NOW, slot, results, null);
            assertEquals(slot, snapshot.slot());
            assertEquals("2026-12-29", snapshot.date());
            assertEquals("2026-12-29T18:00:00.000+08:00", snapshot.generatedAt());
            assertEquals(List.of("18:00 当前", "08:00 边界", "07:59 晚报外", "06:00 边界"), titles(snapshot));
            assertEquals("ok", snapshot.sources().get(0).status());
            assertEquals(4, snapshot.sources().get(0).items());
            assertEquals("2026-12-29T18:00:00.000+08:00", snapshot.news().get(0).publishedAt());
            assertValidSnapshot(snapshot);
        }

        BriefingSnapshot evening = pipeline.buildSnapshot(NOW, "evening", results, null);
        assertEquals("evening", evening.slot());
        assertEquals(List.of("18:00 当前", "08:00 边界"), titles(evening));
        assertEquals(2, evening.sources().get(0).items());
        assertValidSnapshot(evening);
    }

    @Test
    void perSourceKeepsOnlyNewestFiveAndReportsStatusesInOrder() throws Exception {
        List<CollectedItem> seven = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            seven.add(item("A", "A" + i, "https://example.com/a/" + i, "summary " + i, at("17:5" + (9 - i) + ":00")));
        }
        // A1 is newest (17:58), A7 oldest (17:52).
        List<SourceFetchResult> results = List.of(
                SourceFetchResult.ok("Source A", seven),
                SourceFetchResult.ok("Source B", List.of()),
                ok("Source C",
                        item("C", "C1", "https://example.com/c/1", "c1", at("17:00:00")),
                        item("C", "C2", "https://example.com/c/2", "c2", null),
                        item("C", "   ", "https://example.com/c/3", "blank title", at("17:01:00"))));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertEquals(3, snapshot.sources().size());
        assertEquals(new SourceStatus("Source A", "ok", 5, null), snapshot.sources().get(0));
        assertEquals(new SourceStatus("Source B", "empty", 0, null), snapshot.sources().get(1));
        assertEquals(new SourceStatus("Source C", "ok", 1, null), snapshot.sources().get(2));
        assertEquals(List.of("A1", "A2", "A3", "A4", "A5", "C1"), titles(snapshot));
        assertEquals("A1", snapshot.headline());
        assertValidSnapshot(snapshot);
    }

    @Test
    void urlNormalizationDeduplicatesKeepingNewestAcrossAndWithinSources() throws Exception {
        List<SourceFetchResult> results = List.of(
                ok("A",
                        item("A", "A newest", "https://Example.com:443/story?id=7&utm_source=feed#top", "s", at("17:40:00")),
                        item("A", "A older same url", "https://example.com/story?id=7", "s", at("17:20:00")),
                        item("A", "Alpha separate story", "https://example.com/a-distinct", "s", at("17:10:00"))),
                ok("B",
                        item("B", "B older cross", "https://example.com/story?id=7&utm_campaign=x", "s", at("17:30:00")),
                        item("B", "Beta different report", "https://example.com/b-distinct", "s", at("17:00:00"))));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertEquals(List.of("A newest", "Alpha separate story", "Beta different report"), titles(snapshot));
        assertEquals("https://example.com/story?id=7", snapshot.news().get(0).url());
        assertEquals(new SourceStatus("A", "ok", 2, null), snapshot.sources().get(0));
        assertEquals(new SourceStatus("B", "ok", 1, null), snapshot.sources().get(1));
        assertValidSnapshot(snapshot);
    }

    @Test
    void similarTitlesAreDeduplicatedAcrossSourcesAndNewestIsKept() throws Exception {
        List<SourceFetchResult> results = List.of(
                ok("Hacker News",
                        item("Hacker News", "OpenAI releases new GPT model for developers",
                                "https://example.com/gpt-story", "s", at("17:40:00")),
                        item("Hacker News", "Research team publishes lightweight summarization benchmark",
                                "https://example.com/benchmark", "s", at("17:10:00"))),
                ok("TechCrunch AI",
                        item("TechCrunch AI", "OpenAI releases new GPT model for developers | TechCrunch",
                                "https://techcrunch.com/gpt-story", "s", at("17:30:00")),
                        item("TechCrunch AI", "Local weather forecast for Chengdu this weekend",
                                "https://techcrunch.com/weather", "s", at("17:00:00"))));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertEquals(List.of(
                "OpenAI releases new GPT model for developers",
                "Research team publishes lightweight summarization benchmark",
                "Local weather forecast for Chengdu this weekend"), titles(snapshot));
        assertNull(newsByUrl(snapshot, "https://techcrunch.com/gpt-story"));
        assertNotNull(newsByUrl(snapshot, "https://example.com/gpt-story"));
        assertEquals(new SourceStatus("Hacker News", "ok", 2, null), snapshot.sources().get(0));
        assertEquals(new SourceStatus("TechCrunch AI", "ok", 1, null), snapshot.sources().get(1));
        assertValidSnapshot(snapshot);
    }

    @Test
    void summaryIsCleanedTruncatedToConfiguredLengthWithFallback() throws Exception {
        String longSummary = "这是一段很长的摘要内容用于测试截断。".repeat(40);
        List<SourceFetchResult> results = List.of(ok("S",
                item("S", "<b>标题一</b>\u0007&amp;", "https://example.com/1",
                        "<p>" + longSummary + "</p><script>alert(1)</script>", at("17:50:00")),
                item("S", "标题二", "https://example.com/2", " \u0000\u0007 ", at("17:40:00")),
                item("S", "标题三", "https://example.com/3", null, at("17:30:00"))));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertEquals(List.of("标题一&", "标题二", "标题三"), titles(snapshot));
        NewsItem first = newsByUrl(snapshot, "https://example.com/1");
        assertNotNull(first);
        assertEquals(300, first.summary().codePointCount(0, first.summary().length()));
        assertTrue(first.summary().endsWith("…"));
        assertFalse(first.summary().contains("<p>"));
        assertFalse(first.summary().contains("alert(1)"));
        assertFalse(first.summary().contains("\u0007"));
        assertEquals(TextSanitizer.SUMMARY_FALLBACK, newsByUrl(snapshot, "https://example.com/2").summary());
        assertEquals(TextSanitizer.SUMMARY_FALLBACK, newsByUrl(snapshot, "https://example.com/3").summary());
        assertEquals(3, snapshot.sources().get(0).items());
        assertValidSnapshot(snapshot);

        // Configured limit is honored as well.
        BriefingSnapshot shortSnapshot = pipeline(5, 20).buildSnapshot(NOW, null, results, null);
        for (NewsItem item : shortSnapshot.news()) {
            assertTrue(item.summary().codePointCount(0, item.summary().length()) <= 20,
                    "summary too long: " + item.summary());
            assertFalse(item.summary().isBlank());
        }
        assertValidSnapshot(shortSnapshot);
    }

    @Test
    void dropsInvalidUrlsMissingTimesFutureItemsAndBlankTitles() throws Exception {
        List<SourceFetchResult> results = List.of(
                ok("Invalid",
                        item("Invalid", "bad scheme", "javascript:alert(1)", "s", at("17:50:00")),
                        item("Invalid", "ftp", "ftp://example.com/a", "s", at("17:50:00")),
                        item("Invalid", "userinfo", "https://user:pass@example.com/a", "s", at("17:50:00")),
                        item("Invalid", "ipv6", "https://[2001:db8::1]/a", "s", at("17:50:00")),
                        item("Invalid", "trailing dot", "https://example.com./a", "s", at("17:50:00")),
                        item("Invalid", "ipv4", "http://127.0.0.1/a", "s", at("17:50:00")),
                        item("Invalid", "relative", "/news/1", "s", at("17:50:00")),
                        item("Invalid", "no time", "https://example.com/no-time", "s", null),
                        item("Invalid", "future", "https://example.com/future", "s", at("18:00:01")),
                        item("Invalid", "   ", "https://example.com/blank-title", "s", at("17:50:00")),
                        item("Invalid", "too old", "https://example.com/old", "s", at("05:00:00"))),
                ok("Idn",
                        item("Idn", "IDN 新闻", "https://例子.测试/新闻", "s", at("17:00:00")),
                        item("Idn", "无效链接", "https://example.com:99999/x", "s", at("17:01:00"))));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertEquals(List.of("IDN 新闻"), titles(snapshot));
        String expectedUrl = "https://" + java.net.IDN.toASCII("例子.测试").toLowerCase()
                + "/%E6%96%B0%E9%97%BB";
        assertEquals(expectedUrl, snapshot.news().get(0).url());
        assertEquals(new SourceStatus("Invalid", "empty", 0, null), snapshot.sources().get(0));
        assertEquals(new SourceStatus("Idn", "ok", 1, null), snapshot.sources().get(1));
        assertEquals("IDN 新闻", snapshot.headline());
        assertValidSnapshot(snapshot);
    }

    @Test
    void errorSourcesKeepSafeMessagesAndConfiguredOrder() throws Exception {
        List<SourceFetchResult> results = List.of(
                err("Hacker News", "http 503"),
                ok("少数派", item("少数派", "少数派文章", "https://sspai.com/post/1", "s", at("17:00:00"))),
                err("TechCrunch AI", "  \u0007  "),
                ok("Empty Source"));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertEquals(4, snapshot.sources().size());
        assertEquals(new SourceStatus("Hacker News", "error", null, "http 503"), snapshot.sources().get(0));
        assertEquals(new SourceStatus("少数派", "ok", 1, null), snapshot.sources().get(1));
        assertEquals(new SourceStatus("TechCrunch AI", "error", null, "network error"), snapshot.sources().get(2));
        assertEquals(new SourceStatus("Empty Source", "empty", 0, null), snapshot.sources().get(3));
        assertEquals(1, snapshot.news().size());
        assertValidSnapshot(snapshot);
    }

    @Test
    void snapshotWithNoNewsAndNoWeatherIsStillContractValid() throws Exception {
        List<SourceFetchResult> results = List.of(ok("A"), err("B", "timeout"));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, null);

        assertNull(snapshot.weather());
        assertTrue(snapshot.news().isEmpty());
        assertEquals("今日暂无新资讯", snapshot.headline());
        assertEquals(new SourceStatus("A", "empty", 0, null), snapshot.sources().get(0));
        assertEquals(new SourceStatus("B", "error", null, "timeout"), snapshot.sources().get(1));
        assertValidSnapshot(snapshot);
    }

    @Test
    void weatherIsPassedThroughAndTopNewsBecomesHeadline() throws Exception {
        String timestamp = time.format(NOW);
        Weather weather = new Weather("成都", new BigDecimal("12.5"), new BigDecimal("15"), new BigDecimal("5.5"),
                new BigDecimal("30"), timestamp, 62, "ok", timestamp);
        List<SourceFetchResult> results = List.of(ok("S",
                item("S", "Top story", "https://example.com/top", "s", at("17:30:00")),
                item("S", "Second story", "https://example.com/second", "s", at("17:20:00"))));

        BriefingSnapshot snapshot = pipeline(5, 300).buildSnapshot(NOW, null, results, weather);

        assertEquals(weather, snapshot.weather());
        assertEquals("Top story", snapshot.headline());
        assertEquals(timestamp, snapshot.generatedAt());
        assertEquals("2026-12-29", snapshot.date());
        assertValidSnapshot(snapshot);
    }
}
