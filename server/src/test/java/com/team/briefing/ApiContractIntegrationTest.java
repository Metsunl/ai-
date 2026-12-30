package com.team.briefing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.team.briefing.service.StartupInitializer;
import com.team.briefing.support.ContractFixtures;
import com.team.briefing.support.TestApiClient;
import com.team.briefing.support.TestApiClient.Response;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiContractIntegrationTest {

    private static final String TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String OTHER_TOKEN =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Path DATA_DIR = ContractFixtures.createTempDir("briefing-api-it-");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("briefing.data-dir", DATA_DIR::toString);
        registry.add("briefing.fixtures-dir", () -> ContractFixtures.dataFixturesDir().toString());
        registry.add("BRIEFING_LOCAL_TOKEN", () -> TOKEN);
        registry.add("briefing.scheduler.enabled", () -> "false");
    }

    @LocalServerPort
    private int port;
    private TestApiClient api;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StartupInitializer startupInitializer;

    @BeforeEach
    void resetToSeededState() {
        api = new TestApiClient(port);
        jdbc.update("DELETE FROM todos");
        jdbc.update("DELETE FROM briefing_versions");
        jdbc.update("DELETE FROM generation_jobs");
        jdbc.update("DELETE FROM briefings");
        startupInitializer.afterPropertiesSet();
    }

    // ------------------------------------------------------------------ helpers

    private static JsonNode assertErrorEnvelope(Response response, int expectedStatus, String expectedCode) {
        assertEquals(expectedStatus, response.status(), "unexpected HTTP status, body: " + response.body());
        assertTrue(response.contentType().startsWith("application/json"),
                "error response must be JSON, was: " + response.contentType());
        JsonNode body = response.json();
        ContractFixtures.assertValid("errorResponse", body);
        assertEquals(1, body.get("schema_version").asInt());
        assertTrue(body.get("data").isNull(), "error responses must carry data: null");
        assertEquals(expectedCode, body.get("error").get("code").asText());
        assertFalse(body.get("error").get("message").asText().isBlank());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
                "server must never emit CORS allow headers");
        return body;
    }

    private JsonNode awaitTerminalJob(long jobId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        JsonNode lastEnvelope = null;
        while (System.nanoTime() < deadline) {
            Response response = api.get("/api/briefing/jobs/" + jobId, TOKEN);
            assertEquals(200, response.status(), "job polling failed: " + response.body());
            JsonNode envelope = response.json();
            ContractFixtures.assertValid("briefingJobResponse", envelope);
            lastEnvelope = envelope;
            String status = envelope.get("data").get("status").asText();
            if ("succeeded".equals(status) || "failed".equals(status)) {
                return envelope;
            }
            Thread.sleep(20);
        }
        fail("Job " + jobId + " did not reach a terminal state in time, last=" + lastEnvelope);
        return null;
    }

    private static Instant ts(String value) {
        return ContractFixtures.instant(value);
    }

    // ------------------------------------------------------------------ health / auth / origin

    @Test
    void healthIsPublicAndMatchesFixture() {
        Response response = api.get("/api/health", null);
        assertEquals(200, response.status());
        assertTrue(response.contentType().startsWith("application/json"));
        JsonNode body = response.json();
        ContractFixtures.assertValid("healthResponse", body);
        assertEquals(ContractFixtures.fixture("health.ready.json"), body);
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    @Test
    void healthWithOriginIsForbidden() {
        Response response = api.getWithOrigin("/api/health", null, "http://localhost:5173");
        JsonNode body = assertErrorEnvelope(response, 403, "FORBIDDEN");
        assertEquals(ContractFixtures.fixture("error.forbidden.json"), body);
    }

    @Test
    void latestRejectsMissingWrongAndMalformedTokens() {
        Response missing = api.get("/api/briefing/latest", null);
        JsonNode missingBody = assertErrorEnvelope(missing, 401, "UNAUTHORIZED");
        assertEquals(ContractFixtures.fixture("error.unauthorized.json"), missingBody);

        assertErrorEnvelope(api.get("/api/briefing/latest", OTHER_TOKEN), 401, "UNAUTHORIZED");
        assertErrorEnvelope(api.get("/api/briefing/latest", "not-a-token"), 401, "UNAUTHORIZED");
        assertErrorEnvelope(api.get("/api/briefing/latest", TOKEN.toUpperCase()), 401, "UNAUTHORIZED");
        assertErrorEnvelope(api.get("/api/briefing/latest", TOKEN.substring(0, 63)), 401, "UNAUTHORIZED");
        assertErrorEnvelope(api.get("/api/todos", null), 401, "UNAUTHORIZED");
        assertErrorEnvelope(api.post("/api/briefing/generate", null, null, null), 401, "UNAUTHORIZED");
    }

    @Test
    void originIsForbiddenAndTakesPrecedenceOverAuthentication() {
        // Origin + no token: must be 403, not 401.
        Response noTokenWithOrigin = api.getWithOrigin("/api/briefing/latest", null, "http://evil.example");
        JsonNode forbiddenBody = assertErrorEnvelope(noTokenWithOrigin, 403, "FORBIDDEN");
        assertEquals(ContractFixtures.fixture("error.forbidden.json"), forbiddenBody);
        // Origin + correct token: still 403.
        assertErrorEnvelope(api.getWithOrigin("/api/briefing/latest", TOKEN, "null"), 403, "FORBIDDEN");
        assertErrorEnvelope(api.getWithOrigin("/api/briefing/latest", TOKEN, "http://127.0.0.1:18080"),
                403, "FORBIDDEN");
        assertErrorEnvelope(api.getWithOrigin("/api/health", TOKEN, "file://"), 403, "FORBIDDEN");
        // CORS preflight with Origin is rejected as well.
        assertErrorEnvelope(api.optionsWithOrigin("/api/todos", null, "http://localhost:3000"),
                403, "FORBIDDEN");
        assertErrorEnvelope(api.optionsWithOrigin("/api/todos", TOKEN, "http://localhost:3000"),
                403, "FORBIDDEN");
        // Mutating request with Origin and valid token is rejected before touching the DB.
        assertErrorEnvelope(api.requestWithOrigin("POST", "/api/todos", TOKEN, "http://localhost:3000",
                "{\"text\":\"x\"}", "application/json"), 403, "FORBIDDEN");
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM todos", Long.class));
        // Without Origin, OPTIONS is still a protected /api/* request.
        assertErrorEnvelope(api.request("OPTIONS", "/api/todos", Map.of(), null), 401, "UNAUTHORIZED");
    }

    @Test
    void optionsWithoutOriginRequiresTokenThenReturnsJsonErrorEnvelope() {
        // Missing or wrong token without Origin: 401 JSON envelope.
        JsonNode noToken = assertErrorEnvelope(
                api.request("OPTIONS", "/api/todos", Map.of(), null), 401, "UNAUTHORIZED");
        assertEquals(ContractFixtures.fixture("error.unauthorized.json"), noToken);
        assertErrorEnvelope(api.request("OPTIONS", "/api/todos",
                Map.of("X-Briefing-Token", OTHER_TOKEN), null), 401, "UNAUTHORIZED");
        // The health exemption is GET-only, so OPTIONS /api/health still needs a token.
        assertErrorEnvelope(api.request("OPTIONS", "/api/health", Map.of(), null), 401, "UNAUTHORIZED");

        // Valid token + no Origin: explicitly rejected with a JSON envelope (never Spring's
        // 200 empty-body default OPTIONS response).
        for (String path : new String[] {"/api/todos", "/api/health", "/api/briefing/latest",
                "/api/briefing/generate", "/api/not-a-route"}) {
            Response options = api.request("OPTIONS", path, Map.of("X-Briefing-Token", TOKEN), null);
            JsonNode body = assertErrorEnvelope(options, 404, "NOT_FOUND");
            assertEquals(ContractFixtures.fixture("error.not-found.json"), body);
            assertFalse(options.body().isBlank(), "OPTIONS must not return an empty body");
            assertTrue(options.headers().firstValue("Allow").isEmpty(),
                    "OPTIONS must be handled by the filter, not Spring's automatic OPTIONS handler");
        }

        // Origin still takes precedence over a valid token for OPTIONS.
        assertErrorEnvelope(api.optionsWithOrigin("/api/todos", TOKEN, "http://localhost:3000"),
                403, "FORBIDDEN");
        // Other methods on the same paths are unaffected.
        assertEquals(200, api.get("/api/health", null).status());
        Response latest = api.get("/api/briefing/latest", TOKEN);
        assertEquals(200, latest.status());
        assertEquals(ContractFixtures.fixture("briefing-latest.ready.json"), latest.json());
    }

    // ------------------------------------------------------------------ container-level errors

    /** Minimal raw HTTP exchange, used to send request targets that java.net.http refuses. */
    private RawHttpResponse rawRequest(String requestLine) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            String request = requestLine + "\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            byte[] bytes = socket.getInputStream().readAllBytes();
            int headerEnd = indexOf(bytes, new byte[] {'\r', '\n', '\r', '\n'}, 0);
            assertTrue(headerEnd > 0, "incomplete HTTP response: "
                    + new String(bytes, StandardCharsets.UTF_8));
            String head = new String(bytes, 0, headerEnd, StandardCharsets.ISO_8859_1);
            String[] lines = head.split("\r\n");
            String[] statusParts = lines[0].split(" ");
            int status = Integer.parseInt(statusParts[1]);
            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(colon + 1).trim());
                }
            }
            byte[] bodyBytes = java.util.Arrays.copyOfRange(bytes, headerEnd + 4, bytes.length);
            if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
                bodyBytes = decodeChunked(bodyBytes);
            }
            String body = new String(bodyBytes, StandardCharsets.UTF_8);
            return new RawHttpResponse(status, headers, body, head + "\r\n\r\n" + body);
        }
    }

    private static byte[] decodeChunked(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] crlf = {'\r', '\n'};
        int pos = 0;
        while (pos < data.length) {
            int lineEnd = indexOf(data, crlf, pos);
            if (lineEnd < 0) {
                break;
            }
            String sizeToken = new String(data, pos, lineEnd - pos, StandardCharsets.US_ASCII).trim();
            int semicolon = sizeToken.indexOf(';');
            if (semicolon >= 0) {
                sizeToken = sizeToken.substring(0, semicolon).trim();
            }
            int size = Integer.parseInt(sizeToken, 16);
            if (size == 0) {
                break;
            }
            pos = lineEnd + 2;
            out.write(data, pos, size);
            pos += size + 2;
        }
        return out.toByteArray();
    }

    private static int indexOf(byte[] data, byte[] needle, int from) {
        outer:
        for (int i = from; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private record RawHttpResponse(int status, Map<String, String> headers, String body, String raw) {
    }

    private JsonNode assertContainerJsonError(RawHttpResponse response, int expectedStatus, String expectedCode) {
        assertEquals(expectedStatus, response.status(), "raw response: " + response.raw());
        String contentType = response.headers().getOrDefault("content-type", "");
        assertTrue(contentType.startsWith("application/json"),
                "container-level errors must be JSON, was: " + contentType);
        assertFalse(response.body().contains("<html"), "must not be Tomcat's HTML error page: " + response.body());
        JsonNode body = ContractFixtures.parse(response.body());
        ContractFixtures.assertValid("errorResponse", body);
        assertEquals(1, body.get("schema_version").asInt());
        assertTrue(body.get("data").isNull());
        assertEquals(expectedCode, body.get("error").get("code").asText());
        assertFalse(body.get("error").get("message").asText().isBlank());
        return body;
    }

    @Test
    void malformedUrisRejectedByTomcatReturnJsonErrorEnvelope() throws Exception {
        for (String target : new String[] {"/api%2Fhealth", "/api/health%00"}) {
            RawHttpResponse response = rawRequest("GET " + target + " HTTP/1.1");
            JsonNode body = assertContainerJsonError(response, 400, "INVALID_REQUEST");
            assertEquals(ContractFixtures.parse("{\"schema_version\":1,\"data\":null,"
                    + "\"error\":{\"code\":\"INVALID_REQUEST\",\"message\":\"请求格式无效\"}}"), body);
            assertTrue(response.headers().getOrDefault("cache-control", "").contains("no-store"),
                    "cache-control header: " + response.headers());
        }
        // The same malformed target with an Origin header is still a container-level 400.
        RawHttpResponse withOrigin = rawRequest("GET /api%2Fhealth HTTP/1.1\r\nOrigin: http://localhost");
        assertContainerJsonError(withOrigin, 400, "INVALID_REQUEST");
    }

    @Test
    void containerErrorValveLeavesSpringJsonResponsesUntouched() throws Exception {
        // Normal Spring success response.
        RawHttpResponse health = rawRequest("GET /api/health HTTP/1.1");
        assertEquals(200, health.status(), "raw response: " + health.raw());
        assertTrue(health.headers().getOrDefault("content-type", "").startsWith("application/json"));
        assertEquals(ContractFixtures.fixture("health.ready.json"), ContractFixtures.parse(health.body()));

        // Filter-written 401 envelope.
        RawHttpResponse unauthorized = rawRequest("GET /api/briefing/latest HTTP/1.1");
        assertEquals(401, unauthorized.status(), "raw response: " + unauthorized.raw());
        JsonNode unauthorizedBody = assertContainerJsonError(unauthorized, 401, "UNAUTHORIZED");
        assertEquals(ContractFixtures.fixture("error.unauthorized.json"), unauthorizedBody);

        // GlobalExceptionHandler-written 404 envelope (unknown API path).
        RawHttpResponse unknown = rawRequest(
                "GET /api/no-such-route HTTP/1.1\r\nX-Briefing-Token: " + TOKEN);
        assertEquals(404, unknown.status(), "raw response: " + unknown.raw());
        JsonNode unknownBody = assertContainerJsonError(unknown, 404, "NOT_FOUND");
        assertEquals(ContractFixtures.fixture("error.not-found.json"), unknownBody);

        // Authenticated OPTIONS without Origin: 404 envelope from the filter (not 200 empty).
        RawHttpResponse options = rawRequest(
                "OPTIONS /api/todos HTTP/1.1\r\nX-Briefing-Token: " + TOKEN);
        assertEquals(404, options.status(), "raw response: " + options.raw());
        JsonNode optionsBody = assertContainerJsonError(options, 404, "NOT_FOUND");
        assertEquals(ContractFixtures.fixture("error.not-found.json"), optionsBody);
        assertTrue(options.headers().getOrDefault("allow", "").isEmpty(),
                "OPTIONS must not fall through to Spring's automatic OPTIONS handler");

        // Existing behaviour for unsupported methods stays a 404 JSON envelope.
        RawHttpResponse deleteHealth = rawRequest(
                "DELETE /api/health HTTP/1.1\r\nX-Briefing-Token: " + TOKEN);
        assertEquals(404, deleteHealth.status(), "raw response: " + deleteHealth.raw());
        JsonNode deleteBody = assertContainerJsonError(deleteHealth, 404, "NOT_FOUND");
        assertEquals(ContractFixtures.fixture("error.not-found.json"), deleteBody);
    }

    // ------------------------------------------------------------------ TRACE handling

    private static void assertNoTraceReflection(RawHttpResponse response, String probe) {
        String contentType = response.headers().getOrDefault("content-type", "");
        assertTrue(contentType.startsWith("application/json"),
                "TRACE must return JSON, was: " + contentType + " raw: " + response.raw());
        assertFalse(contentType.contains("message/http"), "TRACE reflection Content-Type detected");
        String rawLower = response.raw().toLowerCase(Locale.ROOT);
        assertFalse(rawLower.contains("x-probe"), "response must not echo request headers: " + response.raw());
        assertFalse(response.body().contains(probe),
                "response body must not echo injected header: " + response.body());
        assertFalse(rawLower.contains(TOKEN), "response must not echo the valid token");
        assertFalse(rawLower.contains("trace /"), "response must not echo the TRACE request line");
    }

    @Test
    void traceRequestsReturnJsonErrorEnvelopeWithoutReflection() throws Exception {
        String probe = "trace-secret-probe-9f3a";

        // TRACE /api/health without Origin or token: 401 (the health exemption is GET-only).
        RawHttpResponse traceHealth = rawRequest("TRACE /api/health HTTP/1.1\r\nX-Probe: " + probe);
        JsonNode traceHealthBody = assertContainerJsonError(traceHealth, 401, "UNAUTHORIZED");
        assertEquals(ContractFixtures.fixture("error.unauthorized.json"), traceHealthBody);
        assertNoTraceReflection(traceHealth, probe);

        // TRACE /api/todos without token or with a wrong token: 401.
        RawHttpResponse traceTodosNoToken = rawRequest("TRACE /api/todos HTTP/1.1\r\nX-Probe: " + probe);
        assertContainerJsonError(traceTodosNoToken, 401, "UNAUTHORIZED");
        assertNoTraceReflection(traceTodosNoToken, probe);
        RawHttpResponse traceTodosWrongToken = rawRequest(
                "TRACE /api/todos HTTP/1.1\r\nX-Briefing-Token: " + OTHER_TOKEN + "\r\nX-Probe: " + probe);
        assertContainerJsonError(traceTodosWrongToken, 401, "UNAUTHORIZED");
        assertNoTraceReflection(traceTodosWrongToken, probe);

        // TRACE /api/* with a valid token and no Origin: 404 NOT_FOUND JSON envelope.
        RawHttpResponse traceTodos = rawRequest(
                "TRACE /api/todos HTTP/1.1\r\nX-Briefing-Token: " + TOKEN + "\r\nX-Probe: " + probe);
        JsonNode traceTodosBody = assertContainerJsonError(traceTodos, 404, "NOT_FOUND");
        assertEquals(ContractFixtures.fixture("error.not-found.json"), traceTodosBody);
        assertNoTraceReflection(traceTodos, probe);
        RawHttpResponse traceHealthWithToken = rawRequest(
                "TRACE /api/health HTTP/1.1\r\nX-Briefing-Token: " + TOKEN + "\r\nX-Probe: " + probe);
        assertEquals(ContractFixtures.fixture("error.not-found.json"),
                assertContainerJsonError(traceHealthWithToken, 404, "NOT_FOUND"));
        assertNoTraceReflection(traceHealthWithToken, probe);

        // Origin wins for TRACE: 403 FORBIDDEN with or without a valid token.
        RawHttpResponse traceWithOriginNoToken = rawRequest(
                "TRACE /api/todos HTTP/1.1\r\nOrigin: http://localhost:3000\r\nX-Probe: " + probe);
        JsonNode traceOriginBody = assertContainerJsonError(traceWithOriginNoToken, 403, "FORBIDDEN");
        assertEquals(ContractFixtures.fixture("error.forbidden.json"), traceOriginBody);
        assertNoTraceReflection(traceWithOriginNoToken, probe);
        RawHttpResponse traceWithOriginAndToken = rawRequest(
                "TRACE /api/health HTTP/1.1\r\nOrigin: http://localhost:3000\r\nX-Briefing-Token: " + TOKEN
                        + "\r\nX-Probe: " + probe);
        assertContainerJsonError(traceWithOriginAndToken, 403, "FORBIDDEN");
        assertNoTraceReflection(traceWithOriginAndToken, probe);

        // TRACE on non-/api paths is also intercepted and never reaches Servlet TRACE echo.
        for (String target : new String[] {"/", "/index.html", "/error", "/api"}) {
            String headers = target.equals("/api")
                    ? "\r\nX-Briefing-Token: " + TOKEN + "\r\nX-Probe: " + probe
                    : "\r\nX-Probe: " + probe;
            RawHttpResponse trace = rawRequest("TRACE " + target + " HTTP/1.1" + headers);
            JsonNode body = assertContainerJsonError(trace, 404, "NOT_FOUND");
            assertEquals(ContractFixtures.fixture("error.not-found.json"), body);
            assertNoTraceReflection(trace, probe);
        }
        RawHttpResponse rootWithOrigin = rawRequest(
                "TRACE / HTTP/1.1\r\nOrigin: http://localhost:3000\r\nX-Probe: " + probe);
        assertContainerJsonError(rootWithOrigin, 403, "FORBIDDEN");
        assertNoTraceReflection(rootWithOrigin, probe);
    }

    // ------------------------------------------------------------------ latest seeded behaviour

    @Test
    void latestReturnsSeededFixtureData() {
        Response response = api.get("/api/briefing/latest", TOKEN);
        assertEquals(200, response.status());
        assertTrue(response.contentType().startsWith("application/json"));
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        JsonNode body = response.json();
        ContractFixtures.assertValid("briefingLatestResponse", body);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(body.get("data")));
        assertEquals(ContractFixtures.fixture("briefing-latest.ready.json"), body);
    }

    @Test
    void seededJobIsReadableAndSchemaValid() {
        long seededJobId = jdbc.queryForObject(
                "SELECT id FROM generation_jobs WHERE trigger = 'schedule' AND status = 'succeeded'", Long.class);
        Response response = api.get("/api/briefing/jobs/" + seededJobId, TOKEN);
        assertEquals(200, response.status());
        JsonNode body = response.json();
        ContractFixtures.assertValid("briefingJobResponse", body);
        JsonNode job = body.get("data");
        assertEquals(seededJobId, job.get("id").asLong());
        assertEquals("2026-12-29", job.get("date").asText());
        assertEquals("morning", job.get("slot").asText());
        assertEquals("schedule", job.get("trigger").asText());
        assertEquals("succeeded", job.get("status").asText());
        assertEquals("2026-12-29T08:00:31+08:00", job.get("created_at").asText());
        assertEquals("2026-12-29T08:00:31+08:00", job.get("finished_at").asText());
        assertTrue(job.get("error").isNull());
    }

    // ------------------------------------------------------------------ routing / 404 / 400

    @Test
    void unknownPathsAndBadIdsUseUnifiedEnvelope() {
        JsonNode notFoundBody = assertErrorEnvelope(api.get("/api/does-not-exist", TOKEN), 404, "NOT_FOUND");
        assertEquals(ContractFixtures.fixture("error.not-found.json"), notFoundBody);
        assertErrorEnvelope(api.get("/api/does-not-exist", null), 401, "UNAUTHORIZED");
        assertErrorEnvelope(api.getWithOrigin("/api/does-not-exist", TOKEN, "http://localhost"), 403, "FORBIDDEN");

        // Unsupported method on a known API path is not part of the contract; still an envelope.
        assertErrorEnvelope(api.delete("/api/health", TOKEN), 404, "NOT_FOUND");
        assertErrorEnvelope(api.request("PUT", "/api/todos", Map.of("X-Briefing-Token", TOKEN), "{}"),
                404, "NOT_FOUND");

        assertErrorEnvelope(api.get("/api/briefing/jobs/999999", TOKEN), 404, "NOT_FOUND");
        assertErrorEnvelope(api.get("/api/briefing/jobs/abc", TOKEN), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.get("/api/briefing/jobs/0", TOKEN), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.get("/api/briefing/jobs/-1", TOKEN), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.get("/api/briefing/jobs/1.0", TOKEN), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.get("/api/briefing/jobs/99999999999999999999999", TOKEN),
                400, "INVALID_REQUEST");

        assertErrorEnvelope(api.delete("/api/todos/abc", TOKEN), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.delete("/api/todos/0", TOKEN), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.delete("/api/todos/999999", TOKEN), 404, "NOT_FOUND");
        assertErrorEnvelope(api.patchJson("/api/todos/abc", TOKEN, "{\"done\":true}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/999999", TOKEN, "{\"done\":true}"), 404, "NOT_FOUND");
    }

    // ------------------------------------------------------------------ todos CRUD

    @Test
    void todosCrudLifecycle() throws InterruptedException {
        // Empty list matches fixture.
        Response emptyList = api.get("/api/todos", TOKEN);
        assertEquals(200, emptyList.status());
        ContractFixtures.assertValid("todoListResponse", emptyList.json());
        assertEquals(ContractFixtures.fixture("todos.empty.json"), emptyList.json());

        // Create with due date; text is trimmed.
        Response created1 = api.postJson("/api/todos", TOKEN,
                "{\"text\":\"  写周报  \",\"due_date\":\"2026-12-29\"}");
        assertEquals(201, created1.status());
        assertTrue(created1.contentType().startsWith("application/json"));
        ContractFixtures.assertValid("todoResponse", created1.json());
        JsonNode todo1 = created1.json().get("data");
        long id1 = todo1.get("id").asLong();
        assertTrue(id1 >= 1);
        assertEquals("写周报", todo1.get("text").asText());
        assertFalse(todo1.get("done").asBoolean());
        assertEquals("2026-12-29", todo1.get("due_date").asText());
        assertTrue(ContractFixtures.isOffsetTimestamp(todo1.get("created_at").asText()));
        assertEquals(todo1.get("created_at").asText(), todo1.get("updated_at").asText());
        String createdAt1 = todo1.get("created_at").asText();

        // Create without due_date; defaults to null and done=false.
        Response created2 = api.postJson("/api/todos", TOKEN, "{\"text\":\"准备演示环境\"}");
        assertEquals(201, created2.status());
        ContractFixtures.assertValid("todoResponse", created2.json());
        JsonNode todo2 = created2.json().get("data");
        long id2 = todo2.get("id").asLong();
        assertTrue(id2 > id1);
        assertTrue(todo2.get("due_date").isNull());
        assertFalse(todo2.get("done").asBoolean());

        // Create with explicit null due_date and due_date-only null allowed.
        Response created3 = api.postJson("/api/todos", TOKEN, "{\"text\":\"明确定义空截止\",\"due_date\":null}");
        assertEquals(201, created3.status());
        assertTrue(created3.json().get("data").get("due_date").isNull());
        long id3 = created3.json().get("data").get("id").asLong();

        Response list = api.get("/api/todos", TOKEN);
        assertEquals(200, list.status());
        ContractFixtures.assertValid("todoListResponse", list.json());
        JsonNode items = list.json().get("data");
        assertEquals(3, items.size());
        assertEquals(id1, items.get(0).get("id").asLong());
        assertEquals(id2, items.get(1).get("id").asLong());
        assertEquals(id3, items.get(2).get("id").asLong());

        // PATCH only the present field (done); other fields stay untouched.
        Thread.sleep(15);
        Response patchedDone = api.patchJson("/api/todos/" + id1, TOKEN, "{\"done\":true}");
        assertEquals(200, patchedDone.status());
        ContractFixtures.assertValid("todoResponse", patchedDone.json());
        JsonNode updated1 = patchedDone.json().get("data");
        assertTrue(updated1.get("done").asBoolean());
        assertEquals("写周报", updated1.get("text").asText());
        assertEquals("2026-12-29", updated1.get("due_date").asText());
        assertEquals(createdAt1, updated1.get("created_at").asText());
        assertTrue(ts(updated1.get("updated_at").asText()).isAfter(ts(createdAt1)));

        // PATCH due_date:null clears only the due date.
        Response patchedClear = api.patchJson("/api/todos/" + id1, TOKEN, "{\"due_date\":null}");
        assertEquals(200, patchedClear.status());
        JsonNode cleared = patchedClear.json().get("data");
        assertTrue(cleared.get("due_date").isNull());
        assertTrue(cleared.get("done").asBoolean());
        assertEquals("写周报", cleared.get("text").asText());

        // PATCH text trims and updates; done stays true.
        Response patchedText = api.patchJson("/api/todos/" + id1, TOKEN, "{\"text\":\"  改写后的文本  \"}");
        assertEquals(200, patchedText.status());
        ContractFixtures.assertValid("todoResponse", patchedText.json());
        JsonNode textUpdated = patchedText.json().get("data");
        assertEquals("改写后的文本", textUpdated.get("text").asText());
        assertTrue(textUpdated.get("done").asBoolean());
        assertTrue(textUpdated.get("due_date").isNull());
        assertEquals(createdAt1, textUpdated.get("created_at").asText());

        // PATCH multiple fields at once.
        Response patchedMany = api.patchJson("/api/todos/" + id1, TOKEN,
                "{\"done\":false,\"due_date\":\"2026-12-30\",\"text\":\"多字段更新\"}");
        assertEquals(200, patchedMany.status());
        JsonNode many = patchedMany.json().get("data");
        assertFalse(many.get("done").asBoolean());
        assertEquals("2026-12-30", many.get("due_date").asText());
        assertEquals("多字段更新", many.get("text").asText());

        // DELETE returns {id, deleted:true} with 200.
        Response deleted = api.delete("/api/todos/" + id1, TOKEN);
        assertEquals(200, deleted.status());
        ContractFixtures.assertValid("todoDeleteResponse", deleted.json());
        JsonNode expectedDeleted = ContractFixtures.parse(
                "{\"schema_version\":1,\"data\":{\"id\":" + id1 + ",\"deleted\":true},\"error\":null}");
        assertEquals(expectedDeleted, deleted.json());
        assertErrorEnvelope(api.delete("/api/todos/" + id1, TOKEN), 404, "NOT_FOUND");

        // Remaining list is ordered and persisted.
        JsonNode afterDelete = api.get("/api/todos", TOKEN).json().get("data");
        assertEquals(2, afterDelete.size());
        assertEquals(id2, afterDelete.get(0).get("id").asLong());
        assertEquals("准备演示环境", afterDelete.get(0).get("text").asText());
        assertEquals(id3, afterDelete.get(1).get("id").asLong());

        // Clear the rest; list is empty again and matches fixture.
        assertEquals(200, api.delete("/api/todos/" + id2, TOKEN).status());
        assertEquals(200, api.delete("/api/todos/" + id3, TOKEN).status());
        assertEquals(ContractFixtures.fixture("todos.empty.json"), api.get("/api/todos", TOKEN).json());
    }

    @Test
    void todosRejectInvalidInputs() {
        // --- POST validation ---
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"   \"}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":null}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":123}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"done\":true}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"done\":false}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"priority\":1}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"due_date\":\"2026-02-30\"}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"due_date\":\"2026-13-01\"}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"due_date\":\"2026/12/30\"}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN,
                "{\"text\":\"x\",\"due_date\":\"2026-12-30T08:00:00+08:00\"}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"due_date\":20261230}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"x\",\"due_date\":\"\"}"),
                400, "INVALID_REQUEST");
        // Malformed / non-object / trailing / duplicate-key JSON.
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "[]"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "\"text\""), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "null"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"a\"}{\"text\":\"b\"}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.postJson("/api/todos", TOKEN, "{\"text\":\"a\",\"text\":\"b\"}"),
                400, "INVALID_REQUEST");
        // Missing body and unsupported content type.
        assertErrorEnvelope(api.post("/api/todos", TOKEN, null, "application/json"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.post("/api/todos", TOKEN, "{\"text\":\"x\"}", "text/plain"),
                400, "INVALID_REQUEST");

        // --- everything above must not have created rows ---
        Response list = api.get("/api/todos", TOKEN);
        assertEquals(200, list.status());
        assertEquals(0, list.json().get("data").size());

        // Create one valid todo for PATCH validation.
        long id = api.postJson("/api/todos", TOKEN, "{\"text\":\"有效待办\"}").json().get("data").get("id").asLong();
        String original = api.get("/api/todos", TOKEN).json().get("data").get(0).toString();

        // --- PATCH validation ---
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"priority\":1}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":true,\"text\":\"x\",\"extra\":1}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":\"yes\"}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":1}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":null}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"text\":null}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"text\":\"  \"}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"text\":5}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"due_date\":\"2026-02-30\"}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"due_date\":\"2026/12/30\"}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"due_date\":123}"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":true,\"done\":false}"),
                400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "not-json"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "[]"), 400, "INVALID_REQUEST");
        assertErrorEnvelope(api.patch("/api/todos/" + id, TOKEN, null, "application/json"), 400, "INVALID_REQUEST");

        // A mixed valid+invalid PATCH must not partially apply.
        assertErrorEnvelope(api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":true,\"text\":\"\"}"),
                400, "INVALID_REQUEST");

        // The todo is unchanged after all rejected patches.
        assertEquals(ContractFixtures.parse(original), api.get("/api/todos", TOKEN).json().get("data").get(0));

        // PATCH with due_date omitted keeps existing due_date; with explicit null clears it.
        Response setDue = api.patchJson("/api/todos/" + id, TOKEN, "{\"due_date\":\"2026-12-31\"}");
        assertEquals(200, setDue.status());
        assertEquals("2026-12-31", setDue.json().get("data").get("due_date").asText());
        Response keepDue = api.patchJson("/api/todos/" + id, TOKEN, "{\"done\":true}");
        assertEquals(200, keepDue.status());
        assertEquals("2026-12-31", keepDue.json().get("data").get("due_date").asText());
        assertTrue(keepDue.json().get("data").get("done").asBoolean());
        Response clearDue = api.patchJson("/api/todos/" + id, TOKEN, "{\"due_date\":null}");
        assertEquals(200, clearDue.status());
        assertTrue(clearDue.json().get("data").get("due_date").isNull());
        assertTrue(clearDue.json().get("data").get("done").asBoolean());

        // DELETE invalid id never removes data.
        assertErrorEnvelope(api.delete("/api/todos/not-a-number", TOKEN), 400, "INVALID_REQUEST");
        assertEquals(1, api.get("/api/todos", TOKEN).json().get("data").size());
    }

    // ------------------------------------------------------------------ manual generate

    @Test
    void manualGenerateReturns202PollSucceedsAndUpdatesLatest() throws Exception {
        JsonNode readyFixture = ContractFixtures.fixture("briefing-latest.ready.json");
        JsonNode baseBriefing = readyFixture.get("data").get("briefing");
        Instant seededGeneratedAt = ts(baseBriefing.get("generated_at").asText());
        String today = LocalDate.now(BUSINESS_ZONE).toString();

        // 1) POST without body -> 202 Accepted.
        Response accepted = api.post("/api/briefing/generate", TOKEN, null, null);
        assertEquals(202, accepted.status(), "body: " + accepted.body());
        assertTrue(accepted.contentType().startsWith("application/json"));
        JsonNode acceptedBody = accepted.json();
        ContractFixtures.assertValid("briefingGenerateAcceptedResponse", acceptedBody);
        assertEquals("queued", acceptedBody.get("data").get("status").asText());
        long firstJobId = acceptedBody.get("data").get("job_id").asLong();
        long seededJobId = jdbc.queryForObject(
                "SELECT id FROM generation_jobs WHERE trigger = 'schedule'", Long.class);
        assertTrue(firstJobId > seededJobId, "manual job must get a fresh id after the seeded schedule job");

        // 2) Poll job until terminal; validate schema on every poll.
        JsonNode jobEnvelope = awaitTerminalJob(firstJobId);
        JsonNode job = jobEnvelope.get("data");
        assertEquals("succeeded", job.get("status").asText(), "job: " + job);
        assertTrue(job.get("error").isNull());
        assertEquals("manual", job.get("trigger").asText());
        assertTrue(job.get("slot").isNull());
        assertEquals(today, job.get("date").asText());
        assertTrue(ContractFixtures.isOffsetTimestamp(job.get("created_at").asText()));
        assertTrue(ContractFixtures.isOffsetTimestamp(job.get("finished_at").asText()));
        assertFalse(ts(job.get("finished_at").asText()).isBefore(ts(job.get("created_at").asText())));

        // 3) latest now returns the manual snapshot with shifted fixture content.
        Response latestResponse = api.get("/api/briefing/latest", TOKEN);
        assertEquals(200, latestResponse.status());
        JsonNode latest = latestResponse.json();
        ContractFixtures.assertValid("briefingLatestResponse", latest);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(latest.get("data")));
        JsonNode data = latest.get("data");
        JsonNode briefing = data.get("briefing");
        assertNotNull(briefing);
        assertEquals("ready", briefing.get("status").asText());
        assertTrue(briefing.get("slot").isNull());
        assertEquals(today, briefing.get("date").asText());
        assertFalse(data.get("is_stale").asBoolean());
        assertEquals("succeeded", data.get("last_attempt").get("status").asText());
        assertTrue(data.get("last_attempt").get("error").isNull());
        assertTrue(ContractFixtures.isOffsetTimestamp(briefing.get("generated_at").asText()));

        Instant newGeneratedAt = ts(briefing.get("generated_at").asText());
        assertTrue(newGeneratedAt.isAfter(seededGeneratedAt), "manual snapshot must be newer than the seed");
        assertEquals(job.get("finished_at").asText(), data.get("last_attempt").get("finished_at").asText());
        assertFalse(ts(job.get("finished_at").asText()).isBefore(ts(briefing.get("generated_at").asText())));
        assertFalse(ts(job.get("created_at").asText()).isAfter(newGeneratedAt));

        Duration delta = Duration.between(seededGeneratedAt, newGeneratedAt);
        assertEquals(baseBriefing.get("headline"), briefing.get("headline"));
        assertEquals(baseBriefing.get("sources"), briefing.get("sources"));

        JsonNode baseWeather = baseBriefing.get("weather");
        JsonNode weather = briefing.get("weather");
        assertEquals(baseWeather.get("city"), weather.get("city"));
        assertEquals(baseWeather.get("temp"), weather.get("temp"));
        assertEquals(baseWeather.get("high"), weather.get("high"));
        assertEquals(baseWeather.get("low"), weather.get("low"));
        assertEquals(baseWeather.get("precip"), weather.get("precip"));
        assertEquals(baseWeather.get("aqi"), weather.get("aqi"));
        assertEquals(baseWeather.get("aqi_status"), weather.get("aqi_status"));
        assertEquals(ts(baseWeather.get("updated_at").asText()).plus(delta), ts(weather.get("updated_at").asText()));
        assertEquals(ts(baseWeather.get("aqi_updated_at").asText()).plus(delta),
                ts(weather.get("aqi_updated_at").asText()));

        JsonNode baseNews = baseBriefing.get("news");
        JsonNode news = briefing.get("news");
        assertEquals(baseNews.size(), news.size());
        for (int i = 0; i < baseNews.size(); i++) {
            JsonNode expectedItem = baseNews.get(i);
            JsonNode actualItem = news.get(i);
            assertEquals(expectedItem.get("title"), actualItem.get("title"));
            assertEquals(expectedItem.get("summary"), actualItem.get("summary"));
            assertEquals(expectedItem.get("source"), actualItem.get("source"));
            assertEquals(expectedItem.get("url"), actualItem.get("url"));
            assertTrue(ContractFixtures.isOffsetTimestamp(actualItem.get("published_at").asText()));
            Instant published = ts(actualItem.get("published_at").asText());
            assertEquals(ts(expectedItem.get("published_at").asText()).plus(delta), published);
            assertFalse(published.isBefore(newGeneratedAt.minus(Duration.ofHours(12))));
            assertFalse(published.isAfter(newGeneratedAt));
        }

        // 4) A second generate with "{}" body is accepted after the first job completed.
        Response accepted2 = api.postJson("/api/briefing/generate", TOKEN, "{}");
        assertEquals(202, accepted2.status(), "body: " + accepted2.body());
        ContractFixtures.assertValid("briefingGenerateAcceptedResponse", accepted2.json());
        long secondJobId = accepted2.json().get("data").get("job_id").asLong();
        assertTrue(secondJobId > firstJobId);
        JsonNode job2 = awaitTerminalJob(secondJobId).get("data");
        assertEquals("succeeded", job2.get("status").asText());
        JsonNode latest2 = api.get("/api/briefing/latest", TOKEN).json();
        ContractFixtures.assertValid("briefingLatestResponse", latest2);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(latest2.get("data")));
        Instant secondGeneratedAt = ts(latest2.get("data").get("briefing").get("generated_at").asText());
        assertTrue(secondGeneratedAt.isAfter(newGeneratedAt));
        assertTrue(latest2.get("data").get("briefing").get("slot").isNull());
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM briefing_versions", Long.class));
        // Manual versions must never occupy (date, slot) in the automatic briefings table.
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM briefings", Long.class));

        // 5) Rejected bodies do not enqueue a job or change latest.
        for (String badBody : new String[] {"{\"force\":true}", "[]", "\"x\"", "null", "{", "{\"a\":1}{\"b\":2}"}) {
            Response bad = api.postJson("/api/briefing/generate", TOKEN, badBody);
            assertErrorEnvelope(bad, 400, "INVALID_REQUEST");
        }
        JsonNode afterBad = api.get("/api/briefing/latest", TOKEN).json();
        assertEquals(latest2, afterBad);
        assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class));
    }

    @Test
    void generateAcceptsEmptyJsonContentTypeWithoutBody() throws Exception {
        Response accepted = api.post("/api/briefing/generate", TOKEN, null, "application/json");
        assertEquals(202, accepted.status(), "body: " + accepted.body());
        long jobId = accepted.json().get("data").get("job_id").asLong();
        JsonNode job = awaitTerminalJob(jobId).get("data");
        assertEquals("succeeded", job.get("status").asText());
    }

    @Test
    void generateReturns409WhenQueuedOrRunningJobExists() {
        long baseJobs = jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class);
        assertEquals(1L, baseJobs);

        // Existing queued job blocks generation.
        jdbc.update("INSERT INTO generation_jobs (date, slot, trigger, status, created_at) "
                + "VALUES ('2026-12-29', NULL, 'manual', 'queued', '2026-12-29T23:00:00.000+08:00')");
        JsonNode queuedConflict = assertErrorEnvelope(api.post("/api/briefing/generate", TOKEN, null, null),
                409, "GENERATION_IN_PROGRESS");
        assertEquals(ContractFixtures.fixture("error.generation-in-progress.json"), queuedConflict);
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class));

        // Existing running job blocks generation too.
        jdbc.update("UPDATE generation_jobs SET status = 'running' WHERE status = 'queued'");
        assertErrorEnvelope(api.post("/api/briefing/generate", TOKEN, "{}", "application/json"),
                409, "GENERATION_IN_PROGRESS");
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM generation_jobs", Long.class));

        // Old snapshot is still served untouched while the job is active.
        JsonNode latest = api.get("/api/briefing/latest", TOKEN).json();
        ContractFixtures.assertValid("briefingLatestResponse", latest);
        assertEquals(List.of(), ContractFixtures.latestSemanticErrors(latest.get("data")));
        assertEquals(ContractFixtures.fixture("briefing-latest.ready.json").get("data").get("briefing"),
                latest.get("data").get("briefing"));
        assertFalse(latest.get("data").get("is_stale").asBoolean());
        assertEquals("running", latest.get("data").get("last_attempt").get("status").asText());
        assertTrue(latest.get("data").get("last_attempt").get("finished_at").isNull());
        assertTrue(latest.get("data").get("last_attempt").get("error").isNull());
    }
}
