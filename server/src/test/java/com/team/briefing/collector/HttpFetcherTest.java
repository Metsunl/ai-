package com.team.briefing.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpFetcherTest {

    private static final long TIMEOUT_MS = 3000;
    private static final long BODY_LIMIT = 64 * 1024;
    private static final int MAX_REDIRECTS = 5;

    private final Map<String, HttpHandler> routes = new ConcurrentHashMap<>();
    private HttpServer server;
    private ExecutorService serverExecutor;
    private int port;

    @BeforeEach
    void startServer() throws IOException {
        routes.clear();
        serverExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "mock-fetcher-http");
            thread.setDaemon(true);
            return thread;
        });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            HttpHandler handler = routes.get(exchange.getRequestURI().getPath());
            try {
                if (handler == null) {
                    byte[] body = "not found".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(404, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                } else {
                    handler.handle(exchange);
                }
            } catch (Exception e) {
                // Tests tolerate handler failures caused by the client closing early.
            } finally {
                exchange.close();
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    private HttpFetcher fetcher() {
        // null resolver => real InetAddress resolution is used for cross-origin redirects.
        return new HttpFetcher(TIMEOUT_MS, BODY_LIMIT, MAX_REDIRECTS, null);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static InetAddress ip(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[] {(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static InetAddress[] publicResolver(String host) {
        return new InetAddress[] {ip(93, 184, 216, 34)};
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void redirect(HttpExchange exchange, int status, String location) throws IOException {
        if (location != null) {
            exchange.getResponseHeaders().set("Location", location);
        }
        exchange.sendResponseHeaders(status, -1);
    }

    // ------------------------------------------------------------------ body limits

    @Test
    void normalResponseSucceedsAndKeepsFinalUri() throws Exception {
        routes.put("/normal", exchange -> respond(exchange, 200, "text/plain; charset=utf-8", "hello world"));

        CollectorResult<FetchedResource> result = fetcher().get(url("/normal"), "*/*");

        assertTrue(result.success(), "error: " + result.error());
        assertEquals("hello world", text(result.value().body()));
        assertTrue(result.value().contentType().startsWith("text/plain"));
        assertEquals(URI.create(url("/normal")), result.value().uri());
    }

    @Test
    void bodyAtExactLimitIsAccepted() throws Exception {
        byte[] payload = new byte[(int) BODY_LIMIT];
        Arrays.fill(payload, (byte) 'x');
        routes.put("/exact", exchange -> {
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });

        CollectorResult<FetchedResource> result = fetcher().get(url("/exact"), "*/*");

        assertTrue(result.success(), "error: " + result.error());
        assertEquals(BODY_LIMIT, result.value().body().length);
    }

    @Test
    void hugeContentLengthIsRejectedAfterHeadersWithoutReadingWholeBody() throws Exception {
        long declared = 32L * 1024 * 1024;
        CountDownLatch serverDone = new CountDownLatch(1);
        AtomicBoolean serverCompleted = new AtomicBoolean(false);
        AtomicBoolean serverDisconnected = new AtomicBoolean(false);
        AtomicLong bytesWritten = new AtomicLong();
        routes.put("/huge-content-length", exchange -> {
            try {
                exchange.sendResponseHeaders(200, declared);
                byte[] chunk = new byte[32 * 1024];
                Arrays.fill(chunk, (byte) 'a');
                long written = 0;
                try (OutputStream out = exchange.getResponseBody()) {
                    while (written < declared) {
                        int n = (int) Math.min(chunk.length, declared - written);
                        out.write(chunk, 0, n);
                        out.flush();
                        written += n;
                    }
                    serverCompleted.set(true);
                }
            } catch (IOException e) {
                serverDisconnected.set(true);
            } finally {
                bytesWritten.set(serverDisconnected.get() ? -1 : declared);
                serverDone.countDown();
            }
        });

        long started = System.nanoTime();
        CollectorResult<FetchedResource> result = fetcher().get(url("/huge-content-length"), "*/*");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse(result.success());
        assertEquals(HttpFetcher.ERROR_TOO_LARGE, result.error());
        assertTrue(elapsedMs < 2000, "oversized Content-Length should be rejected immediately, took " + elapsedMs + " ms");
        assertTrue(serverDone.await(5, TimeUnit.SECONDS), "server handler did not finish");
        assertTrue(serverDisconnected.get(), "server should observe the client aborting the connection");
        assertFalse(serverCompleted.get(), "client must not read the whole oversized body");
    }

    @Test
    void streamingBodyWithoutContentLengthIsCutOffAtLimit() throws Exception {
        long total = 32L * 1024 * 1024;
        CountDownLatch serverDone = new CountDownLatch(1);
        AtomicBoolean serverCompleted = new AtomicBoolean(false);
        AtomicBoolean serverDisconnected = new AtomicBoolean(false);
        AtomicLong writtenBytes = new AtomicLong();
        routes.put("/huge-stream", exchange -> {
            long written = 0;
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(200, 0); // chunked, no Content-Length
                byte[] chunk = new byte[16 * 1024];
                Arrays.fill(chunk, (byte) 'b');
                try (OutputStream out = exchange.getResponseBody()) {
                    while (written < total) {
                        int n = (int) Math.min(chunk.length, total - written);
                        out.write(chunk, 0, n);
                        out.flush();
                        written += n;
                    }
                    serverCompleted.set(true);
                }
            } catch (IOException e) {
                serverDisconnected.set(true);
            } finally {
                writtenBytes.set(written);
                serverDone.countDown();
            }
        });

        long started = System.nanoTime();
        CollectorResult<FetchedResource> result = fetcher().get(url("/huge-stream"), "*/*");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse(result.success());
        assertEquals(HttpFetcher.ERROR_TOO_LARGE, result.error());
        assertTrue(elapsedMs < 3000, "streaming cap should abort quickly, took " + elapsedMs + " ms");
        assertTrue(serverDone.await(5, TimeUnit.SECONDS), "server handler did not finish");
        assertTrue(serverDisconnected.get(), "server should observe the client closing the stream");
        assertFalse(serverCompleted.get(), "client must stop reading at the limit");
        assertTrue(writtenBytes.get() < total, "server should not have written the full body: " + writtenBytes.get());
    }

    // ------------------------------------------------------------------ redirects

    @Test
    void sameOriginRelativeRedirectIsFollowedAndFinalUriIsReported() {
        routes.put("/a/old", exchange -> redirect(exchange, 302, "../b/new"));
        routes.put("/b/new", exchange -> respond(exchange, 200, "text/plain", "final body"));

        CollectorResult<FetchedResource> result = fetcher().get(url("/a/old"), "*/*");

        assertTrue(result.success(), "error: " + result.error());
        assertEquals("final body", text(result.value().body()));
        assertEquals(url("/b/new"), result.value().uri().toString());
    }

    @Test
    void redirectToNonHttpSchemeIsBlocked() {
        routes.put("/to-file", exchange -> redirect(exchange, 302, "file:///etc/passwd"));
        routes.put("/to-mailto", exchange -> redirect(exchange, 302, "mailto:user@example.com"));

        CollectorResult<FetchedResource> file = fetcher().get(url("/to-file"), "*/*");
        assertFalse(file.success());
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED, file.error());
        assertFalse(file.error().contains("file:"));

        CollectorResult<FetchedResource> mailto = fetcher().get(url("/to-mailto"), "*/*");
        assertFalse(mailto.success());
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED, mailto.error());
    }

    @Test
    void redirectToLoopbackOrPrivateCrossOriginTargetsIsBlocked() {
        List<String> blockedLocations = List.of(
                "http://localhost:" + port + "/secret",
                "http://127.0.0.1:1/secret",
                "http://10.0.0.5/secret",
                "http://172.16.1.1/secret",
                "http://192.168.1.1/secret",
                "http://169.254.169.254/latest/meta-data",
                "http://100.64.0.1/secret",
                "http://0.0.0.0/secret",
                "http://[::1]/secret",
                "http://[fc00::1]/secret",
                "http://[fe80::1]/secret",
                "http://user:pass@example.com/secret");
        int index = 0;
        for (String location : blockedLocations) {
            String path = "/to-blocked-" + index++;
            routes.put(path, exchange -> redirect(exchange, 302, location));
        }

        HttpFetcher fetcher = fetcher();
        for (int i = 0; i < blockedLocations.size(); i++) {
            CollectorResult<FetchedResource> result = fetcher.get(url("/to-blocked-" + i), "*/*");
            assertFalse(result.success(), "should block redirect to " + blockedLocations.get(i));
            assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED, result.error(),
                    "unexpected error for " + blockedLocations.get(i));
            assertFalse(result.error().contains("http://"), result.error());
            assertFalse(result.error().contains("127.0.0.1"), result.error());
        }
    }

    @Test
    void redirectLoopMissingLocationAndTooManyRedirectsAreRejected() {
        routes.put("/loop-a", exchange -> redirect(exchange, 302, "/loop-b"));
        routes.put("/loop-b", exchange -> redirect(exchange, 302, "/loop-a"));
        routes.put("/no-location", exchange -> redirect(exchange, 302, null));

        HttpFetcher fetcher = fetcher();

        CollectorResult<FetchedResource> loop = fetcher.get(url("/loop-a"), "*/*");
        assertFalse(loop.success());
        assertEquals(HttpFetcher.ERROR_REDIRECT_LOOP, loop.error());

        CollectorResult<FetchedResource> missing = fetcher.get(url("/no-location"), "*/*");
        assertFalse(missing.success());
        assertEquals("http 302", missing.error());

        // Exactly 5 redirects are allowed.
        for (int i = 0; i < 5; i++) {
            int next = i + 1;
            routes.put("/hop5/" + i, exchange -> redirect(exchange, 302, "/hop5/" + next));
        }
        routes.put("/hop5/5", exchange -> respond(exchange, 200, "text/plain", "arrived"));
        CollectorResult<FetchedResource> five = fetcher.get(url("/hop5/0"), "*/*");
        assertTrue(five.success(), "error: " + five.error());
        assertEquals("arrived", text(five.value().body()));
        assertEquals(url("/hop5/5"), five.value().uri().toString());

        // A 6th redirect exceeds max-redirects.
        for (int i = 0; i < 6; i++) {
            int next = i + 1;
            routes.put("/hop6/" + i, exchange -> redirect(exchange, 302, "/hop6/" + next));
        }
        routes.put("/hop6/6", exchange -> respond(exchange, 200, "text/plain", "too far"));
        CollectorResult<FetchedResource> six = fetcher.get(url("/hop6/0"), "*/*");
        assertFalse(six.success());
        assertEquals(HttpFetcher.ERROR_TOO_MANY_REDIRECTS, six.error());
    }

    @Test
    void redirectPolicyBlocksDowngradePrivateTargetsAndAllowsPublicViaResolver() throws Exception {
        URI httpBase = URI.create("http://example.com/a");
        URI httpsBase = URI.create("https://example.com/a");

        // HTTPS -> HTTP downgrade is always rejected.
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpsBase, URI.create("http://example.com/b"), HttpFetcherTest::publicResolver));
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpsBase, URI.create("http://other.example/b"), HttpFetcherTest::publicResolver));
        // Relative / same-origin https redirect is allowed (even without DNS resolution).
        assertNull(HttpFetcher.checkRedirectTarget(httpsBase, URI.create("https://example.com/b"), host -> null));
        // http -> https on the same host is a cross-scheme hop: allowed only when the
        // target host passes the public-address check (local mock hosts cannot upgrade).
        assertNull(HttpFetcher.checkRedirectTarget(httpBase, URI.create("https://example.com/b"),
                HttpFetcherTest::publicResolver));
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("https://127.0.0.1/b"), host -> null));

        // Non-http(s), userinfo, missing host and missing DNS resolution are blocked.
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("ftp://example.com/b"), HttpFetcherTest::publicResolver));
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("javascript:alert(1)"), HttpFetcherTest::publicResolver));
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("http://user@other.example/b"), HttpFetcherTest::publicResolver));
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("http://other.example/b"), host -> null));
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("http://other.example/b"), host -> new InetAddress[0]));

        // Cross-origin public target is allowed.
        URI publicTarget = URI.create("https://news.example.org/story");
        assertNull(HttpFetcher.checkRedirectTarget(httpBase, publicTarget, HttpFetcherTest::publicResolver));

        // Mixed public + private DNS answers are blocked.
        Function<String, InetAddress[]> mixedResolver = host -> new InetAddress[] {
                ip(93, 184, 216, 34), ip(10, 0, 0, 1)};
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, publicTarget, mixedResolver));

        // Different port or scheme on the same hostname is cross-origin and checked.
        assertNull(HttpFetcher.checkRedirectTarget(httpBase, URI.create("http://example.com:8080/b"),
                HttpFetcherTest::publicResolver));
        Function<String, InetAddress[]> loopbackResolver = host -> new InetAddress[] {
                InetAddress.getLoopbackAddress()};
        assertEquals(HttpFetcher.ERROR_REDIRECT_BLOCKED,
                HttpFetcher.checkRedirectTarget(httpBase, URI.create("http://example.com:8080/b"), loopbackResolver));
    }

    @Test
    void blockedAddressRangesAreClassifiedCorrectly() throws Exception {
        String[] blocked = {
                "127.0.0.1", "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255",
                "192.168.0.1", "169.254.1.1", "100.64.0.1", "100.127.255.255", "0.0.0.0",
                "192.0.0.1", "192.0.2.1", "198.18.0.1", "198.19.255.255", "198.51.100.1",
                "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
                "::1", "::", "fc00::1", "fd12:3456::1", "fe80::1", "ff02::1", "2001:db8::1",
                "2002:7f00:1::1", "2001::1"
        };
        for (String literal : blocked) {
            assertTrue(HttpFetcher.isBlockedAddress(InetAddress.getByName(literal)), "should block " + literal);
        }
        // IPv4-mapped IPv6 addresses are checked via the embedded IPv4 address.
        byte[] mappedLoopback = new byte[16];
        mappedLoopback[10] = (byte) 0xFF;
        mappedLoopback[11] = (byte) 0xFF;
        mappedLoopback[12] = 127;
        mappedLoopback[15] = 1;
        assertTrue(HttpFetcher.isBlockedAddress(InetAddress.getByAddress(mappedLoopback)));

        String[] allowed = {
                "8.8.8.8", "1.1.1.1", "93.184.216.34", "100.63.255.255", "100.128.0.0",
                "172.15.255.255", "172.32.0.0", "192.167.255.255", "2606:4700:4700::1111"
        };
        for (String literal : allowed) {
            assertFalse(HttpFetcher.isBlockedAddress(InetAddress.getByName(literal)), "should allow " + literal);
        }
        assertTrue(HttpFetcher.isBlockedAddress(null));
    }

    // ------------------------------------------------------------------ shared deadline / body timeouts

    @Test
    void stalledBodyAfterHeadersTimesOutNearDeadlineAndClosesStream() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        CountDownLatch serverDisconnected = new CountDownLatch(1);
        routes.put("/stalled-body", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, 0); // headers sent, then the body stalls
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("first".getBytes(StandardCharsets.UTF_8));
                out.flush();
                releaseServer.await(5, TimeUnit.SECONDS);
                // By now the client has timed out and closed the stream; writes must fail.
                byte[] chunk = new byte[32 * 1024];
                Arrays.fill(chunk, (byte) 'x');
                for (int i = 0; i < 20; i++) {
                    out.write(chunk);
                    out.flush();
                    Thread.sleep(10);
                }
            } catch (IOException e) {
                serverDisconnected.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        HttpFetcher fetcher = new HttpFetcher(300, BODY_LIMIT, MAX_REDIRECTS, null);

        long started = System.nanoTime();
        CollectorResult<FetchedResource> result = fetcher.get(url("/stalled-body"), "*/*");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        releaseServer.countDown();

        assertFalse(result.success());
        assertEquals(HttpFetcher.ERROR_TIMEOUT, result.error());
        assertTrue(elapsedMs >= 200 && elapsedMs < 1500,
                "stalled body should time out near 300 ms, took " + elapsedMs + " ms");
        assertTrue(serverDisconnected.await(3, TimeUnit.SECONDS),
                "client must close the stalled response stream on timeout");
    }

    @Test
    void slowTricklingBodyIsStoppedAtDeadlineAndClassifiedAsTimeout() throws Exception {
        CountDownLatch serverDisconnected = new CountDownLatch(1);
        routes.put("/trickle-body", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("start".getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] one = {'x'};
                for (int i = 0; i < 100; i++) {
                    Thread.sleep(30);
                    out.write(one);
                    out.flush();
                }
            } catch (IOException e) {
                serverDisconnected.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        HttpFetcher fetcher = new HttpFetcher(300, BODY_LIMIT, MAX_REDIRECTS, null);

        long started = System.nanoTime();
        CollectorResult<FetchedResource> result = fetcher.get(url("/trickle-body"), "*/*");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse(result.success());
        assertEquals(HttpFetcher.ERROR_TIMEOUT, result.error());
        assertTrue(elapsedMs >= 200 && elapsedMs < 1500,
                "trickling body should time out near 300 ms, took " + elapsedMs + " ms");
        assertTrue(serverDisconnected.await(3, TimeUnit.SECONDS),
                "client must close the trickling response stream on timeout");
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void registerBudgetChain(int redirects, int delayPerRedirectMs, AtomicInteger finalHits) {
        for (int i = 0; i < redirects; i++) {
            int next = i + 1;
            routes.put("/budget/" + i, exchange -> {
                sleepQuietly(delayPerRedirectMs);
                redirect(exchange, 302, "/budget/" + next);
            });
        }
        routes.put("/budget/" + redirects, exchange -> {
            finalHits.incrementAndGet();
            respond(exchange, 200, "text/plain", "done");
        });
    }

    @Test
    void redirectChainSharesSingleTimeoutBudget() {
        AtomicInteger finalHits = new AtomicInteger();
        registerBudgetChain(4, 100, finalHits);
        HttpFetcher fetcher = new HttpFetcher(250, BODY_LIMIT, MAX_REDIRECTS, null);

        long started = System.nanoTime();
        CollectorResult<FetchedResource> result = fetcher.get(url("/budget/0"), "*/*");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse(result.success(), "4 x 100 ms redirects must not succeed within a 250 ms budget");
        assertEquals(HttpFetcher.ERROR_TIMEOUT, result.error());
        assertEquals(0, finalHits.get(), "the redirect chain must not reach the final URL");
        assertTrue(elapsedMs >= 200 && elapsedMs < 700,
                "redirect chain must be bounded by the shared 250 ms budget, took " + elapsedMs + " ms");
    }

    @Test
    void redirectChainSucceedsWhenTotalBudgetIsSufficient() {
        AtomicInteger finalHits = new AtomicInteger();
        registerBudgetChain(4, 100, finalHits);
        HttpFetcher fetcher = new HttpFetcher(1500, BODY_LIMIT, MAX_REDIRECTS, null);

        long started = System.nanoTime();
        CollectorResult<FetchedResource> result = fetcher.get(url("/budget/0"), "*/*");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(result.success(), "error: " + result.error());
        assertEquals("done", text(result.value().body()));
        assertEquals(url("/budget/4"), result.value().uri().toString());
        assertEquals(1, finalHits.get());
        assertTrue(elapsedMs >= 350 && elapsedMs < 1300,
                "4 delayed redirects should take roughly 400-600 ms, took " + elapsedMs + " ms");
    }

    @Test
    void upstreamErrorStatusStillReturnsSafeHttpCategory() throws Exception {
        routes.put("/broken", exchange -> respond(exchange, 503, "text/plain", "unavailable"));

        CollectorResult<FetchedResource> result = fetcher().get(url("/broken"), "*/*");

        assertFalse(result.success());
        assertEquals("http 503", result.error());
        assertNotNull(result.error());
        assertFalse(result.error().contains("127.0.0.1"));
    }
}
