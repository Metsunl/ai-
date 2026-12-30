package com.team.briefing.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.team.briefing.config.BriefingProperties;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RssCollectorTest {

    private record MockResponse(int status, String contentType, String body, long delayMs) {
    }

    private final Map<String, MockResponse> responses = new ConcurrentHashMap<>();
    private final Map<String, String> redirects = new ConcurrentHashMap<>();
    private final List<RssCollector> collectors = new ArrayList<>();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private int port;

    @BeforeEach
    void startServer() throws IOException {
        responses.clear();
        redirects.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "mock-rss-http");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String redirectLocation = redirects.get(path);
            if (redirectLocation != null) {
                try {
                    exchange.getResponseHeaders().set("Location", redirectLocation);
                    exchange.sendResponseHeaders(302, -1);
                } catch (IOException ignored) {
                    // Client went away.
                } finally {
                    exchange.close();
                }
                return;
            }
            MockResponse response = responses.getOrDefault(path,
                    new MockResponse(404, "text/plain; charset=utf-8", "not found", 0));
            try {
                if (response.delayMs() > 0) {
                    Thread.sleep(response.delayMs());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().set("Content-Type", response.contentType());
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
        collectors.forEach(RssCollector::shutdown);
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    private RssCollector newCollector(long timeoutMs) {
        RssCollector collector = new RssCollector(new HttpFetcher(timeoutMs));
        collectors.add(collector);
        return collector;
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static BriefingProperties.RssSource source(String name, String url) {
        return new BriefingProperties.RssSource(name, url);
    }

    private void put(String path, int status, String contentType, String body, long delayMs) {
        responses.put(path, new MockResponse(status, contentType, body, delayMs));
    }

    @Test
    void parsesRss2ItemsWithCdataHtmlAndDates() {
        String feed = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<rss version=\"2.0\"><channel><title>Mock HN</title>"
                + "<link>https://news.ycombinator.com/</link>"
                + "<item><title>示例 &amp; 标题</title><link>  https://example.com/a  </link>"
                + "<description><![CDATA[<p>第一段 &amp; 更多</p>]]></description>"
                + "<pubDate>Tue, 29 Dec 2026 07:00:00 GMT</pubDate></item>"
                + "<item><title>Second item</title><link>https://example.com/b</link>"
                + "<description>Plain &lt;b&gt;desc&lt;/b&gt;</description>"
                + "<pubDate>Tue, 29 Dec 2026 12:30:00 +0800</pubDate></item>"
                + "<item><title>No date item</title><link>https://example.com/c</link></item>"
                + "</channel></rss>";
        put("/rss/hn", 200, "application/rss+xml; charset=utf-8", feed, 0);

        SourceFetchResult result = newCollector(1000).fetch(source("Hacker News", url("/rss/hn")));

        assertTrue(result.success(), "error: " + result.error());
        assertEquals("Hacker News", result.sourceName());
        assertEquals(3, result.items().size());

        CollectedItem first = result.items().get(0);
        assertEquals("Hacker News", first.source());
        assertEquals("示例 & 标题", first.title());
        assertEquals("https://example.com/a", first.url());
        assertTrue(first.summary().contains("<p>"), "raw HTML description expected: " + first.summary());
        assertTrue(first.summary().contains("第一段"), first.summary());
        assertEquals(Instant.parse("2026-12-29T07:00:00Z"), first.publishedAt());

        CollectedItem second = result.items().get(1);
        assertEquals("Second item", second.title());
        assertEquals("https://example.com/b", second.url());
        assertTrue(second.summary().contains("<b>desc</b>"), second.summary());
        assertEquals(Instant.parse("2026-12-29T04:30:00Z"), second.publishedAt());

        CollectedItem third = result.items().get(2);
        assertEquals("No date item", third.title());
        assertEquals("https://example.com/c", third.url());
        assertNull(third.publishedAt());
    }

    @Test
    void parsesAtomEntriesWithAlternateLinksAndIsoDates() {
        String feed = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Mock Atom</title>"
                + "<entry><title>Atom entry one</title>"
                + "<link rel=\"self\" href=\"https://example.com/self\"/>"
                + "<link rel=\"enclosure\" href=\"https://example.com/enclosure\"/>"
                + "<link rel=\"alternate\" href=\"https://example.com/atom-1\"/>"
                + "<published>2026-12-29T07:15:00Z</published>"
                + "<summary type=\"html\">&lt;b&gt;摘要一&lt;/b&gt;</summary></entry>"
                + "<entry><title>Atom entry two</title>"
                + "<link href=\"https://example.com/atom-2\"/>"
                + "<updated>2026-12-29T15:20:00+08:00</updated>"
                + "<content type=\"html\">&lt;p&gt;正文二&lt;/p&gt;</content></entry>"
                + "<entry><title>Relative link entry</title>"
                + "<link rel=\"alternate\" href=\"/post/3\"/>"
                + "<id>tag:example.com,2026:3</id>"
                + "<updated>2026-12-29T16:00:00+08:00</updated></entry>"
                + "</feed>";
        put("/feeds/atom.xml", 200, "application/atom+xml; charset=utf-8", feed, 0);

        SourceFetchResult result = newCollector(1000).fetch(source("少数派", url("/feeds/atom.xml")));

        assertTrue(result.success(), "error: " + result.error());
        assertEquals(3, result.items().size());

        CollectedItem first = result.items().get(0);
        assertEquals("Atom entry one", first.title());
        assertEquals("https://example.com/atom-1", first.url());
        assertTrue(first.summary().contains("<b>摘要一</b>"), first.summary());
        assertEquals(Instant.parse("2026-12-29T07:15:00Z"), first.publishedAt());

        CollectedItem second = result.items().get(1);
        assertEquals("https://example.com/atom-2", second.url());
        assertTrue(second.summary().contains("<p>正文二</p>"), second.summary());
        assertEquals(Instant.parse("2026-12-29T07:20:00Z"), second.publishedAt());

        CollectedItem third = result.items().get(2);
        assertEquals(url("/post/3"), third.url());
        assertEquals(Instant.parse("2026-12-29T08:00:00Z"), third.publishedAt());
    }

    @Test
    void redirectedFeedUsesFinalUriAsBaseForRelativeLinks() {
        redirects.put("/old/feed.xml", "/new/feeds/atom.xml");
        String atom = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Redirected</title>"
                + "<entry><title>Post after redirect</title><link rel=\"alternate\" href=\"post/3\"/>"
                + "<updated>2026-12-29T16:00:00+08:00</updated></entry></feed>";
        put("/new/feeds/atom.xml", 200, "application/atom+xml; charset=utf-8", atom, 0);

        SourceFetchResult result = newCollector(1000).fetch(source("Redirected Feed", url("/old/feed.xml")));

        assertTrue(result.success(), "error: " + result.error());
        assertEquals(1, result.items().size());
        // Relative href is resolved against the final URI (/new/feeds/atom.xml), not the
        // originally requested URI (/old/feed.xml).
        assertEquals(url("/new/feeds/post/3"), result.items().get(0).url());
    }

    @Test
    void fetchFailuresMapToSafeErrorCategories() throws IOException {
        RssCollector collector = newCollector(250);
        put("/rss/missing", 404, "text/plain", "not found", 0);
        put("/rss/broken", 503, "text/plain", "unavailable", 0);
        put("/rss/html", 200, "text/html", "<html><body>oops</body></html>", 0);
        put("/rss/empty", 200, "application/rss+xml",
                "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><title>Empty</title></channel></rss>", 0);
        put("/rss/slow", 200, "application/rss+xml",
                "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><title>Slow</title></channel></rss>", 900);

        assertError(collector.fetch(source("A", url("/rss/missing"))), "http 404");
        assertError(collector.fetch(source("B", url("/rss/broken"))), "http 503");
        assertError(collector.fetch(source("C", url("/rss/html"))), "parse error");
        assertError(collector.fetch(source("D", url("/rss/slow"))), "timeout");

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        assertError(collector.fetch(source("E", "http://127.0.0.1:" + closedPort + "/feed")), "network error");

        SourceFetchResult empty = collector.fetch(source("Empty", url("/rss/empty")));
        assertTrue(empty.success(), "error: " + empty.error());
        assertTrue(empty.items().isEmpty());
        assertEquals("Empty", empty.sourceName());
    }

    private static void assertError(SourceFetchResult result, String expectedError) {
        assertFalse(result.success(), "expected failure for " + result.sourceName());
        assertEquals(expectedError, result.error());
        assertTrue(result.items().isEmpty());
        assertFalse(result.error().contains("http://"), result.error());
        assertFalse(result.error().contains("127.0.0.1"), result.error());
        assertFalse(result.error().contains("/rss/"), result.error());
    }

    @Test
    void collectAllFetchesSourcesConcurrentlyAndPreservesOrder() {
        put("/feeds/a", 200, "application/rss+xml",
                "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><item><title>A</title>"
                        + "<link>https://example.com/a</link><pubDate>Tue, 29 Dec 2026 07:00:00 GMT</pubDate>"
                        + "</item></channel></rss>", 700);
        put("/feeds/b", 200, "application/rss+xml",
                "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><item><title>B</title>"
                        + "<link>https://example.com/b</link><pubDate>Tue, 29 Dec 2026 07:00:00 GMT</pubDate>"
                        + "</item></channel></rss>", 700);
        put("/feeds/c", 200, "application/rss+xml",
                "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><item><title>C</title>"
                        + "<link>https://example.com/c</link><pubDate>Tue, 29 Dec 2026 07:00:00 GMT</pubDate>"
                        + "</item></channel></rss>", 0);
        RssCollector collector = newCollector(3000);
        List<BriefingProperties.RssSource> sources = List.of(
                source("Source A", url("/feeds/a")),
                source("Source B", url("/feeds/b")),
                source("Source C", url("/feeds/c")));

        long started = System.nanoTime();
        List<SourceFetchResult> results = collector.collectAll(sources);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals(3, results.size());
        assertEquals("Source A", results.get(0).sourceName());
        assertEquals("Source B", results.get(1).sourceName());
        assertEquals("Source C", results.get(2).sourceName());
        assertEquals("A", results.get(0).items().get(0).title());
        assertEquals("B", results.get(1).items().get(0).title());
        assertEquals("C", results.get(2).items().get(0).title());
        assertTrue(results.stream().allMatch(SourceFetchResult::success));
        // Serial execution would take at least 1400 ms; concurrent execution ~700 ms.
        assertTrue(elapsedMs < 1200, "feeds should be fetched concurrently, elapsed=" + elapsedMs + " ms");
    }

    @Test
    void parsePublishedHandlesRfc1123Rfc822AndIso8601() {
        assertEquals(Instant.parse("2026-12-29T07:00:00Z"), RssCollector.parsePublished("Tue, 29 Dec 2026 07:00:00 GMT"));
        assertEquals(Instant.parse("2026-12-29T04:30:00Z"),
                RssCollector.parsePublished("Tue, 29 Dec 2026 12:30:00 +0800"));
        assertEquals(Instant.parse("2026-12-29T07:00:00Z"),
                RssCollector.parsePublished("Tue, 29 Dec 2026 07:00:00 +0000"));
        assertEquals(Instant.parse("2026-12-29T07:15:00Z"), RssCollector.parsePublished("2026-12-29T07:15:00Z"));
        assertEquals(Instant.parse("2026-12-29T07:15:00.123Z"),
                RssCollector.parsePublished("2026-12-29T07:15:00.123Z"));
        assertEquals(Instant.parse("2026-12-29T07:20:00Z"),
                RssCollector.parsePublished("2026-12-29T15:20:00+08:00"));
        assertEquals(Instant.parse("2026-12-08T23:00:00Z"),
                RssCollector.parsePublished("Wed, 9 Dec 2026 07:00:00 +0800"));
        assertEquals(Instant.parse("2026-12-28T23:00:00Z"),
                RssCollector.parsePublished("29 Dec 2026 07:00:00 +0800"));
        assertEquals(Instant.parse("2026-12-28T23:00:00Z"),
                RssCollector.parsePublished("2026-12-29T07:00:00"));
        assertEquals(Instant.parse("2026-12-28T16:00:00Z"), RssCollector.parsePublished("2026-12-29"));

        assertNull(RssCollector.parsePublished(null));
        assertNull(RssCollector.parsePublished(""));
        assertNull(RssCollector.parsePublished("not a date"));
        assertNull(RssCollector.parsePublished("2026-13-40"));
    }
}
