package com.team.briefing.collector;

import com.team.briefing.config.BriefingProperties;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Shared JDK {@link HttpClient} wrapper for collectors.
 *
 * <ul>
 *   <li><b>Single total timeout budget per source:</b> {@link #get(String, String)} computes
 *       one deadline ({@code timeout-ms}, default 8000 ms) before the first request. Every
 *       redirect hop and the body-reading phase share that same deadline, so multiple slow
 *       redirects or a slow/stalled response body cannot multiply the timeout.</li>
 *   <li><b>Streaming body cap:</b> bodies are read as streams and capped at
 *       {@code briefing.collector.max-body-bytes} (default 4 MB): a larger
 *       {@code Content-Length} is rejected right after the headers, and a body without
 *       {@code Content-Length} is cut off as soon as more than the limit arrives. The
 *       stream is always closed.</li>
 *   <li><b>Body reads cannot hang past the deadline:</b> the read loop runs on a daemon
 *       worker and the caller waits only for the remaining budget; on expiry the stream is
 *       closed (aborting the connection) so a blocked read unblocks, and the result is
 *       classified as {@code timeout}.</li>
 *   <li><b>Manual redirects:</b> {@code Redirect.NEVER}, at most
 *       {@code briefing.collector.max-redirects} (default 5) hops; every hop is validated
 *       (http/https only, no HTTPS to HTTP downgrade, relative or same-origin allowed,
 *       cross-origin targets must resolve exclusively to public addresses; loops and
 *       missing {@code Location} are rejected).</li>
 *   <li>Failures map to safe categories without URLs or local paths:
 *       {@code timeout}, {@code http <status>}, {@code network error},
 *       {@code parse error}, {@code response too large}, {@code redirect blocked},
 *       {@code redirect loop}, {@code too many redirects}.</li>
 * </ul>
 */
@Component
public class HttpFetcher {

    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AIBriefingCard/0.1";
    public static final long DEFAULT_MAX_BODY_BYTES = 4L * 1024 * 1024;
    public static final int DEFAULT_MAX_REDIRECTS = 5;

    public static final String ERROR_TIMEOUT = "timeout";
    public static final String ERROR_NETWORK = "network error";
    public static final String ERROR_PARSE = "parse error";
    public static final String ERROR_TOO_LARGE = "response too large";
    public static final String ERROR_REDIRECT_BLOCKED = "redirect blocked";
    public static final String ERROR_TOO_MANY_REDIRECTS = "too many redirects";
    public static final String ERROR_REDIRECT_LOOP = "redirect loop";

    private static final int READ_BUFFER_SIZE = 8192;
    private static final int MAX_SUPPORTED_BODY_BYTES = Integer.MAX_VALUE - 8;
    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final HttpClient client;
    private final long timeoutMs;
    private final long maxBodyBytes;
    private final int maxRedirects;
    private final Function<String, InetAddress[]> hostResolver;
    private final ExecutorService bodyReaderPool;

    @Autowired
    public HttpFetcher(BriefingProperties properties) {
        this(properties.getCollector().getTimeoutMs(),
                properties.getCollector().getMaxBodyBytes(),
                properties.getCollector().getMaxRedirects(),
                HttpFetcher::resolveAll);
    }

    public HttpFetcher(long configuredTimeoutMs) {
        this(configuredTimeoutMs, DEFAULT_MAX_BODY_BYTES, DEFAULT_MAX_REDIRECTS, HttpFetcher::resolveAll);
    }

    /** Visible for tests: custom limits and an injectable host resolver. */
    HttpFetcher(long configuredTimeoutMs, long configuredMaxBodyBytes, int configuredMaxRedirects,
            Function<String, InetAddress[]> hostResolver) {
        this.timeoutMs = Math.max(50L, configuredTimeoutMs);
        this.maxBodyBytes = Math.max(1L, Math.min(configuredMaxBodyBytes, MAX_SUPPORTED_BODY_BYTES));
        this.maxRedirects = Math.max(0, configuredMaxRedirects);
        this.hostResolver = hostResolver == null ? HttpFetcher::resolveAll : hostResolver;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.bodyReaderPool = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "briefing-fetch-body");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        bodyReaderPool.shutdownNow();
    }

    private static InetAddress[] resolveAll(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (Exception e) {
            return null;
        }
    }

    public long timeoutMs() {
        return timeoutMs;
    }

    public long maxBodyBytes() {
        return maxBodyBytes;
    }

    public int maxRedirects() {
        return maxRedirects;
    }

    /** Performs a GET request; never throws for remote/network failures. */
    public CollectorResult<FetchedResource> get(String url, String accept) {
        URI current = validateInitialUri(url);
        if (current == null) {
            return CollectorResult.error(ERROR_NETWORK);
        }
        // One deadline shared by all redirect hops and the body read.
        long deadlineNanos = System.nanoTime() + timeoutMs * NANOS_PER_MILLI;

        Set<String> visited = new HashSet<>();
        visited.add(uriKey(current));
        for (int hop = 0; hop <= maxRedirects; hop++) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                return CollectorResult.error(ERROR_TIMEOUT);
            }

            HttpRequest request;
            try {
                request = HttpRequest.newBuilder(current)
                        .timeout(Duration.ofNanos(remainingNanos))
                        .header("Accept", accept)
                        .header("User-Agent", USER_AGENT)
                        .GET()
                        .build();
            } catch (IllegalArgumentException e) {
                return CollectorResult.error(ERROR_NETWORK);
            }

            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (HttpTimeoutException e) {
                return CollectorResult.error(ERROR_TIMEOUT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return CollectorResult.error(ERROR_TIMEOUT);
            } catch (IOException | RuntimeException e) {
                // Privacy: never surface raw exception messages.
                return CollectorResult.error(deadlineNanos - System.nanoTime() <= 0
                        ? ERROR_TIMEOUT : ERROR_NETWORK);
            }

            int status = response.statusCode();
            if (isRedirectStatus(status)) {
                String location = response.headers().firstValue("Location").orElse(null);
                closeQuietly(response.body());
                if (deadlineNanos - System.nanoTime() <= 0) {
                    // Budget exhausted: do not follow another hop.
                    return CollectorResult.error(ERROR_TIMEOUT);
                }
                if (location == null || location.isBlank()) {
                    return CollectorResult.error("http " + status);
                }
                URI next;
                try {
                    next = current.resolve(location.trim());
                } catch (IllegalArgumentException e) {
                    return CollectorResult.error(ERROR_REDIRECT_BLOCKED);
                }
                String rejection = checkRedirectTarget(current, next, hostResolver);
                if (rejection != null) {
                    return CollectorResult.error(rejection);
                }
                if (!visited.add(uriKey(next))) {
                    return CollectorResult.error(ERROR_REDIRECT_LOOP);
                }
                if (hop == maxRedirects) {
                    return CollectorResult.error(ERROR_TOO_MANY_REDIRECTS);
                }
                current = next;
                continue;
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                return CollectorResult.error("http " + status);
            }
            if (deadlineNanos - System.nanoTime() <= 0) {
                // Budget exhausted before reading the body.
                closeQuietly(response.body());
                return CollectorResult.error(ERROR_TIMEOUT);
            }
            return readLimitedBody(response, current, deadlineNanos);
        }
        return CollectorResult.error(ERROR_TOO_MANY_REDIRECTS);
    }

    private static URI validateInitialUri(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            return null;
        }
        return uri;
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /**
     * Reads the response body on a worker thread while the caller waits only until the
     * shared deadline. On expiry (or a stalled read) the stream is closed to abort the
     * connection and the result is {@code timeout}. A declared {@code Content-Length}
     * above the cap is rejected before any body byte is read; otherwise at most
     * {@code maxBodyBytes + 1} bytes are read.
     */
    private CollectorResult<FetchedResource> readLimitedBody(HttpResponse<InputStream> response, URI finalUri,
            long deadlineNanos) {
        InputStream body = response.body();
        if (body == null) {
            return CollectorResult.error(ERROR_PARSE);
        }
        long declaredLength = -1L;
        try {
            OptionalLong header = response.headers().firstValueAsLong("Content-Length");
            if (header.isPresent()) {
                declaredLength = header.getAsLong();
            }
        } catch (NumberFormatException e) {
            declaredLength = -1L;
        }
        if (declaredLength > maxBodyBytes) {
            // Reject right after the headers without consuming the body.
            closeQuietly(body);
            return CollectorResult.error(ERROR_TOO_LARGE);
        }
        if (deadlineNanos - System.nanoTime() <= 0) {
            closeQuietly(body);
            return CollectorResult.error(ERROR_TIMEOUT);
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        Future<CollectorResult<FetchedResource>> future;
        try {
            future = bodyReaderPool.submit(() -> readBody(body, contentType, finalUri, deadlineNanos));
        } catch (RuntimeException e) {
            closeQuietly(body);
            return CollectorResult.error(ERROR_NETWORK);
        }
        try {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                future.cancel(true);
                closeQuietly(body);
                return CollectorResult.error(ERROR_TIMEOUT);
            }
            return future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            // Deadline reached while the body was still arriving: abort the read.
            future.cancel(true);
            closeQuietly(body);
            return CollectorResult.error(ERROR_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            closeQuietly(body);
            return CollectorResult.error(ERROR_TIMEOUT);
        } catch (CancellationException e) {
            closeQuietly(body);
            return CollectorResult.error(ERROR_TIMEOUT);
        } catch (ExecutionException e) {
            closeQuietly(body);
            Throwable cause = e.getCause();
            if (isTimeout(cause) || deadlineNanos - System.nanoTime() <= 0) {
                return CollectorResult.error(ERROR_TIMEOUT);
            }
            return CollectorResult.error(ERROR_NETWORK);
        }
    }

    /** Runs on a body-reader worker; always closes the stream. */
    private CollectorResult<FetchedResource> readBody(InputStream body, String contentType, URI finalUri,
            long deadlineNanos) {
        try (InputStream in = body) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[READ_BUFFER_SIZE];
            long total = 0;
            while (total <= maxBodyBytes) {
                if (deadlineNanos - System.nanoTime() <= 0) {
                    return CollectorResult.error(ERROR_TIMEOUT);
                }
                int remaining = (int) Math.min(buffer.length, maxBodyBytes + 1 - total);
                int read = in.read(buffer, 0, remaining);
                if (read == -1) {
                    return CollectorResult.ok(new FetchedResource(out.toByteArray(), contentType, finalUri));
                }
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > maxBodyBytes) {
                    // Stop reading immediately; try-with-resources closes/aborts the stream.
                    return CollectorResult.error(ERROR_TOO_LARGE);
                }
                out.write(buffer, 0, read);
            }
            return CollectorResult.error(ERROR_TOO_LARGE);
        } catch (IOException e) {
            if (isTimeout(e) || deadlineNanos - System.nanoTime() <= 0) {
                return CollectorResult.error(ERROR_TIMEOUT);
            }
            return CollectorResult.error(ERROR_NETWORK);
        } catch (RuntimeException e) {
            return CollectorResult.error(ERROR_NETWORK);
        }
    }

    private static boolean isTimeout(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            if (current instanceof HttpTimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // Nothing else can be done for an aborted response body.
        }
    }

    /**
     * Validates a redirect target. Returns {@code null} when allowed, otherwise a safe
     * error category. Same-origin redirects (including relative paths and local mock
     * sources) are always allowed except for HTTPS to HTTP downgrade; cross-origin targets
     * must use http/https and every resolved address must be public.
     */
    static String checkRedirectTarget(URI current, URI target, Function<String, InetAddress[]> resolver) {
        if (target == null) {
            return ERROR_REDIRECT_BLOCKED;
        }
        String scheme = target.getScheme();
        if (scheme == null) {
            return ERROR_REDIRECT_BLOCKED;
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return ERROR_REDIRECT_BLOCKED;
        }
        String host = target.getHost();
        if (host == null || host.isBlank() || target.getRawUserInfo() != null) {
            return ERROR_REDIRECT_BLOCKED;
        }
        String currentScheme = current == null || current.getScheme() == null
                ? "" : current.getScheme().toLowerCase(Locale.ROOT);
        if ("https".equals(currentScheme) && "http".equals(scheme)) {
            // Never allow a TLS downgrade, even to the same host.
            return ERROR_REDIRECT_BLOCKED;
        }
        if (sameOrigin(current, target)) {
            return null;
        }
        InetAddress[] addresses;
        try {
            addresses = resolver == null ? null : resolver.apply(host);
        } catch (RuntimeException e) {
            addresses = null;
        }
        if (addresses == null || addresses.length == 0) {
            return ERROR_REDIRECT_BLOCKED;
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                return ERROR_REDIRECT_BLOCKED;
            }
        }
        return null;
    }

    static boolean sameOrigin(URI first, URI second) {
        if (first == null || second == null) {
            return false;
        }
        String schemeA = first.getScheme();
        String schemeB = second.getScheme();
        if (schemeA == null || schemeB == null || !schemeA.equalsIgnoreCase(schemeB)) {
            return false;
        }
        String hostA = first.getHost();
        String hostB = second.getHost();
        if (hostA == null || hostB == null || !hostA.equalsIgnoreCase(hostB)) {
            return false;
        }
        return effectivePort(first) == effectivePort(second);
    }

    static int effectivePort(URI uri) {
        int port = uri.getPort();
        if (port != -1) {
            return port;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /**
     * True for loopback, private, CGNAT, link-local, multicast, documentation, benchmark
     * and other non-public ranges (IPv4 and IPv6, including IPv4-mapped IPv6).
     */
    public static boolean isBlockedAddress(InetAddress address) {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            int b2 = raw[2] & 0xFF;
            if (b0 == 0) {
                return true; // 0.0.0.0/8
            }
            if (b0 == 10) {
                return true; // 10.0.0.0/8
            }
            if (b0 == 100 && b1 >= 64 && b1 <= 127) {
                return true; // 100.64.0.0/10 CGNAT
            }
            if (b0 == 127) {
                return true; // loopback
            }
            if (b0 == 169 && b1 == 254) {
                return true; // link-local
            }
            if (b0 == 172 && b1 >= 16 && b1 <= 31) {
                return true; // 172.16.0.0/12
            }
            if (b0 == 192 && b1 == 168) {
                return true; // 192.168.0.0/16
            }
            if (b0 == 192 && b1 == 0 && b2 == 0) {
                return true; // 192.0.0.0/24 IETF protocol assignments
            }
            if (b0 == 192 && b1 == 0 && b2 == 2) {
                return true; // 192.0.2.0/24 TEST-NET-1
            }
            if (b0 == 198 && (b1 == 18 || b1 == 19)) {
                return true; // 198.18.0.0/15 benchmarking
            }
            if (b0 == 198 && b1 == 51 && b2 == 100) {
                return true; // 198.51.100.0/24 TEST-NET-2
            }
            if (b0 == 203 && b1 == 0 && b2 == 113) {
                return true; // 203.0.113.0/24 TEST-NET-3
            }
            // 224.0.0.0/4 multicast and 240.0.0.0/4 reserved (including broadcast) are blocked.
            return b0 >= 224;
        }
        if (raw.length == 16) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) {
                return true; // fc00::/7 unique local
            }
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) {
                return true; // fe80::/10 link-local
            }
            if (b0 == 0xFF) {
                return true; // ff00::/8 multicast
            }
            boolean firstTenZero = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    firstTenZero = false;
                    break;
                }
            }
            if (firstTenZero && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                byte[] v4 = {raw[12], raw[13], raw[14], raw[15]};
                try {
                    return isBlockedAddress(InetAddress.getByAddress(v4));
                } catch (Exception e) {
                    return true;
                }
            }
            if (b0 == 0x20 && b1 == 0x01 && (raw[2] & 0xFF) == 0x0D && (raw[3] & 0xFF) == 0xB8) {
                return true; // 2001:db8::/32 documentation
            }
            if (b0 == 0x20 && b1 == 0x02) {
                return true; // 2002::/16 6to4 (can embed private IPv4 addresses)
            }
            if (b0 == 0x20 && b1 == 0x01 && raw[2] == 0 && raw[3] == 0) {
                return true; // 2001::/32 Teredo
            }
            return false;
        }
        return true;
    }

    private static String uriKey(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        return scheme + "://" + host + ":" + effectivePort(uri) + path + query;
    }
}
