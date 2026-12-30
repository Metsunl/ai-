package com.team.briefing.summarize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.team.briefing.config.BriefingProperties;
import com.team.briefing.support.ContractFixtures;
import com.team.briefing.support.MockHttpServer;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class LlmSummarizerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String API_KEY = "sk-test-secret-key-12345";

    private MockHttpServer server;

    @BeforeEach
    void setUp() {
        server = new MockHttpServer();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private BriefingProperties properties(String baseUrl) {
        BriefingProperties properties = new BriefingProperties();
        properties.getLlm().setBaseUrl(baseUrl);
        properties.getLlm().setModel("test-model");
        properties.getLlm().setTimeoutMs(800);
        properties.getLlm().setPromptPath(
                ContractFixtures.repoRoot().resolve("prompts").resolve("morning.txt").toString());
        return properties;
    }

    private static MockEnvironment keyEnvironment(String apiKey) {
        MockEnvironment environment = new MockEnvironment();
        if (apiKey != null) {
            environment.setProperty("BRIEFING_LLM_API_KEY", apiKey);
        }
        return environment;
    }

    private LlmSummarizer summarizer(BriefingProperties properties, String apiKey) {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(properties, MAPPER, keyEnvironment(apiKey));
        return new LlmSummarizer(properties, client, MAPPER);
    }

    private static List<LlmCandidate> candidates() {
        return List.of(
                new LlmCandidate(0, "第一条标题", "来源A", "第一条摘要内容", "2026-12-29T07:50:00.000+08:00"),
                new LlmCandidate(1, "第二条标题", "来源B", "第二条摘要内容", "2026-12-29T07:40:00.000+08:00"));
    }

    private static String chatResponse(String content, Integer totalTokens) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", content);
        if (totalTokens != null) {
            root.putObject("usage").put("total_tokens", totalTokens);
        }
        try {
            return MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void successParsesStrictJsonUsesOnlyIndexAndSummaryAndSendsExpectedRequest() throws Exception {
        String content = "{\"headline\":\"今日要闻总览\",\"items\":["
                + "{\"index\":1,\"summary\":\"模型生成摘要一\",\"title\":\"伪造标题\","
                + "\"source\":\"伪造来源\",\"url\":\"https://evil.example/fake\"},"
                + "{\"index\":0,\"summary\":\"模型生成摘要二\"}]}";
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(content, 77)));
        LlmSummarizer summarizer = summarizer(properties(server.url("/")), API_KEY);

        LlmSummary summary = summarizer.summarize("2026-12-29", "morning", candidates());

        assertEquals("今日要闻总览", summary.headline());
        assertEquals(77, summary.tokens());
        assertEquals(2, summary.items().size());
        assertEquals(1, summary.items().get(0).index());
        assertEquals("模型生成摘要一", summary.items().get(0).summary());
        assertEquals(0, summary.items().get(1).index());
        assertEquals("模型生成摘要二", summary.items().get(1).summary());

        List<MockHttpServer.RecordedRequest> requests = server.requests();
        assertEquals(1, requests.size());
        MockHttpServer.RecordedRequest request = requests.get(0);
        assertEquals("POST", request.method());
        assertEquals("/chat/completions", request.path());
        assertEquals("Bearer " + API_KEY, request.header("authorization"));
        assertFalse(request.body().contains(API_KEY), "API key must only be in the Authorization header");

        JsonNode body = MAPPER.readTree(request.body());
        assertEquals("test-model", body.get("model").asText());
        assertTrue(body.get("temperature").isNumber(), "temperature must be sent in the request body");
        assertEquals(0.2, body.get("temperature").asDouble(), 1e-9);
        assertFalse(body.has("stream"));
        JsonNode messages = body.get("messages");
        assertEquals(2, messages.size());
        assertEquals("system", messages.get(0).get("role").asText());
        assertFalse(messages.get(0).get("content").asText().isBlank());
        assertEquals("user", messages.get(1).get("role").asText());
        String userJson = messages.get(1).get("content").asText();
        JsonNode user = MAPPER.readTree(userJson);
        assertEquals("2026-12-29", user.get("date").asText());
        assertEquals("morning", user.get("slot").asText());
        JsonNode items = user.get("items");
        assertEquals(2, items.size());
        JsonNode first = items.get(0);
        assertEquals(0, first.get("index").asInt());
        assertEquals("第一条标题", first.get("title").asText());
        assertEquals("来源A", first.get("source").asText());
        assertEquals("第一条摘要内容", first.get("snippet").asText());
        assertEquals("2026-12-29T07:50:00.000+08:00", first.get("published_at").asText());
        assertFalse(first.has("url"));
        assertFalse(userJson.contains("http://"));
        assertFalse(userJson.contains("https://"));
        assertFalse(userJson.contains("weather"));
        assertFalse(userJson.contains("todo"));
        assertFalse(userJson.contains(API_KEY));
    }

    @Test
    void cleansAndTruncatesHeadlineAndSummary() {
        String longHeadline = "<b>总标题</b>" + "标题内容\u0007".repeat(60);
        String longSummary = "<p>" + "摘要内容\u0007".repeat(140) + "</p>";
        String content;
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("headline", longHeadline);
            ArrayNode items = root.putArray("items");
            items.addObject().put("index", 0).put("summary", longSummary);
            content = MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(content, 12)));
        LlmSummarizer summarizer = summarizer(properties(server.url("")), API_KEY);

        LlmSummary summary = summarizer.summarize("2026-12-29", null, candidates());

        assertNotNull(summary.headline());
        assertFalse(summary.headline().isEmpty());
        assertFalse(summary.headline().contains("<"));
        assertFalse(summary.headline().contains("\u0007"));
        assertTrue(summary.headline().codePointCount(0, summary.headline().length()) <= 200);
        String itemSummary = summary.items().get(0).summary();
        assertFalse(itemSummary.contains("\u0007"));
        assertFalse(itemSummary.contains("<p>"));
        assertTrue(itemSummary.codePointCount(0, itemSummary.length()) <= 300);
        assertTrue(itemSummary.endsWith("…"));
    }

    @Test
    void invalidModelOutputsRetryOnceThenFailSafely() {
        List<String> invalidContents = List.of(
                "```json\n{\"headline\":\"h\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}\n```",
                "{\"headline\":\"h\",\"items\":[{\"index\":0,\"summary\":\"s\"}]} extra",
                "{\"headline\":\"h\",\"items\":[]}",
                "{\"headline\":\"h\",\"items\":[{\"index\":0,\"summary\":\"a\"},{\"index\":0,\"summary\":\"b\"}]}",
                "{\"headline\":\"h\",\"items\":[{\"index\":2,\"summary\":\"a\"}]}",
                "{\"headline\":\"h\",\"items\":[{\"index\":0.0,\"summary\":\"a\"}]}",
                "{\"headline\":\"h\",\"items\":[{\"index\":\"0\",\"summary\":\"a\"}]}",
                "{\"headline\":\"h\",\"items\":[{\"index\":0,\"summary\":\" \\u0007 \"}]}",
                "{\"headline\":\"  \",\"items\":[{\"index\":0,\"summary\":\"a\"}]}",
                "{\"headline\":\"h\",\"items\":[{\"index\":0,\"summary\":\"a\"},"
                        + "{\"index\":1,\"summary\":\"b\"},{\"index\":0,\"summary\":\"c\"}]}");
        for (String invalid : invalidContents) {
            server.clearRequests();
            server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(invalid, 10)));
            LlmSummarizer summarizer = summarizer(properties(server.url("")), API_KEY);
            LlmException error = assertThrows(LlmException.class,
                    () -> summarizer.summarize("2026-12-29", "morning", candidates()));
            assertEquals("AI 摘要生成失败", error.getMessage());
            assertFalse(error.getMessage().contains(API_KEY));
            assertFalse(error.getMessage().contains("127.0.0.1"));
            assertFalse(error.getMessage().contains("index"));
            assertEquals(2, server.requests("/chat/completions").size(),
                    "each invalid output must be attempted at most twice: " + invalid);
        }
    }

    @Test
    void retriesOnceThenSucceedsUsingSecondResponseTokens() {
        AtomicInteger calls = new AtomicInteger();
        server.route("/chat/completions", request -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                return MockHttpServer.Reply.json(chatResponse("not-json", 10));
            }
            return MockHttpServer.Reply.json(chatResponse(
                    "{\"headline\":\"第二次成功\",\"items\":[{\"index\":0,\"summary\":\"摘要\"}]}", 88));
        });
        LlmSummarizer summarizer = summarizer(properties(server.url("")), API_KEY);

        LlmSummary summary = summarizer.summarize("2026-12-29", "morning", candidates());

        assertEquals("第二次成功", summary.headline());
        assertEquals(88, summary.tokens());
        assertEquals(2, server.requests("/chat/completions").size());
    }

    @Test
    void emptyCandidatesNeverCallLlm() {
        LlmSummarizer summarizer = summarizer(properties(server.url("")), API_KEY);
        LlmSummary summary = summarizer.summarize("2026-12-29", "morning", List.of());
        assertEquals("今日暂无新资讯", summary.headline());
        assertTrue(summary.items().isEmpty());
        assertEquals(null, summary.tokens());
        assertTrue(server.requests().isEmpty());
    }

    @Test
    void missingApiKeyFailsWithoutSendingRequest() {
        LlmSummarizer summarizer = summarizer(properties(server.url("")), null);
        LlmException error = assertThrows(LlmException.class,
                () -> summarizer.summarize("2026-12-29", "morning", candidates()));
        assertEquals("AI 摘要生成失败", error.getMessage());
        assertTrue(server.requests().isEmpty());
    }

    @Test
    void httpErrorAndTimeoutRetryTwiceAndDoNotLeakDetails() {
        server.routeReply("/chat/completions",
                new MockHttpServer.Reply(500, "text/plain", "server-secret-body " + API_KEY, 0));
        LlmSummarizer summarizer = summarizer(properties(server.url("")), API_KEY);
        LlmException httpError = assertThrows(LlmException.class,
                () -> summarizer.summarize("2026-12-29", "morning", candidates()));
        assertEquals("AI 摘要生成失败", httpError.getMessage());
        assertFalse(httpError.getMessage().contains("server-secret-body"));
        assertFalse(httpError.getMessage().contains(API_KEY));
        assertEquals(2, server.requests("/chat/completions").size());

        server.clearRequests();
        server.routeReply("/chat/completions",
                new MockHttpServer.Reply(200, "application/json", chatResponse(
                        "{\"headline\":\"超时\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}", 1), 500));
        BriefingProperties props = properties(server.url(""));
        props.getLlm().setTimeoutMs(120);
        LlmSummarizer timeoutSummarizer = summarizer(props, API_KEY);
        long started = System.nanoTime();
        LlmException timeout = assertThrows(LlmException.class,
                () -> timeoutSummarizer.summarize("2026-12-29", "morning", candidates()));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertEquals("AI 摘要生成失败", timeout.getMessage());
        assertEquals(2, server.requests("/chat/completions").size());
        assertTrue(elapsedMs < 2500, "timeout should not hang: " + elapsedMs + " ms");
    }

    @Test
    void deepSeekApiKeyFallbackIsUsedWhenBriefingKeyIsBlank() {
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(
                "{\"headline\":\"兜底密钥\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}", 3)));
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("BRIEFING_LLM_API_KEY", "   ");
        environment.setProperty("DEEPSEEK_API_KEY", "sk-deepseek-fallback");
        BriefingProperties properties = properties(server.url(""));
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(properties, MAPPER, environment);
        LlmSummarizer summarizer = new LlmSummarizer(properties, client, MAPPER);

        LlmSummary summary = summarizer.summarize("2026-12-29", "morning", candidates());

        assertEquals("兜底密钥", summary.headline());
        assertEquals("Bearer sk-deepseek-fallback",
                server.requests().get(0).header("authorization"));
    }

    @Test
    void oversizedResponseIsRejectedAndRetriedOnce() {
        server.routeReply("/chat/completions", new MockHttpServer.Reply(
                200, "application/json", "x".repeat(OpenAiCompatibleClient.MAX_RESPONSE_BYTES + 16), 0));
        LlmSummarizer summarizer = summarizer(properties(server.url("")), API_KEY);

        LlmException error = assertThrows(LlmException.class,
                () -> summarizer.summarize("2026-12-29", "morning", candidates()));

        assertEquals("AI 摘要生成失败", error.getMessage());
        assertEquals(2, server.requests("/chat/completions").size());
    }

    @Test
    void temperatureFromConfigurationIsSentAndClamped() {
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(
                "{\"headline\":\"温度测试\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}", 4)));
        BriefingProperties props = properties(server.url(""));
        props.getLlm().setTemperature(0.7);

        LlmSummary summary = summarizer(props, API_KEY).summarize("2026-12-29", "morning", candidates());

        assertEquals("温度测试", summary.headline());
        JsonNode body = parseUnchecked(server.requests().get(0).body());
        assertTrue(body.get("temperature").isNumber());
        assertEquals(0.7, body.get("temperature").asDouble(), 1e-9);

        // Out-of-range configuration is clamped to [0.0, 2.0] before being sent.
        server.clearRequests();
        BriefingProperties clampedHigh = properties(server.url(""));
        clampedHigh.getLlm().setTemperature(9.0);
        summarizer(clampedHigh, API_KEY).summarize("2026-12-29", "morning", candidates());
        assertEquals(2.0, parseUnchecked(server.requests().get(0).body()).get("temperature").asDouble(), 1e-9);

        server.clearRequests();
        BriefingProperties clampedLow = properties(server.url(""));
        clampedLow.getLlm().setTemperature(-0.5);
        summarizer(clampedLow, API_KEY).summarize("2026-12-29", "morning", candidates());
        assertEquals(0.0, parseUnchecked(server.requests().get(0).body()).get("temperature").asDouble(), 1e-9);
    }

    @Test
    void nonLoopbackHttpEndpointIsRejectedWithoutSendingRequest() {
        for (String baseUrl : new String[] {
                "http://example.com",
                "http://example.com:8080/v1",
                "http://192.168.1.50:8080",
                "http://10.0.0.8",
                "http://localhost.evil.example",
                "http://127.0.0.1.evil.example",
                "http://[::1].evil.example",
                "ftp://localhost:8080"}) {
            BriefingProperties props = properties(baseUrl);
            OpenAiCompatibleClient client = new OpenAiCompatibleClient(props, MAPPER, keyEnvironment(API_KEY));
            assertThrows(LlmException.class, client::resolveEndpoint, baseUrl);
            LlmException error = assertThrows(LlmException.class,
                    () -> client.complete("system", "user"), baseUrl);
            assertEquals(LlmException.GENERATION_FAILED, error.getMessage());
            assertFalse(error.getMessage().contains("example.com"));
        }
        assertTrue(server.requests().isEmpty(), "rejected endpoints must not issue any HTTP request");

        // The same rejection applies through the summarizer, with zero HTTP calls to the mock.
        server.clearRequests();
        LlmSummarizer summarizer = summarizer(properties("http://example.com"), API_KEY);
        LlmException error = assertThrows(LlmException.class,
                () -> summarizer.summarize("2026-12-29", "morning", candidates()));
        assertEquals(LlmException.GENERATION_FAILED, error.getMessage());
        assertTrue(server.requests().isEmpty());
    }

    @Test
    void httpsAndLoopbackHttpEndpointsAreAllowed() {
        for (String allowedHttps : new String[] {
                "https://api.deepseek.com",
                "https://api.deepseek.com/v1/",
                "https://example.com:8443/api"}) {
            OpenAiCompatibleClient client = new OpenAiCompatibleClient(
                    properties(allowedHttps), MAPPER, keyEnvironment(API_KEY));
            String expected = allowedHttps.endsWith("/")
                    ? allowedHttps + "chat/completions" : allowedHttps + "/chat/completions";
            assertEquals(expected, client.resolveEndpoint().toString(), allowedHttps);
        }

        String mockRoot = server.url("");
        int mockPort = URI.create(mockRoot).getPort();
        for (String loopbackBase : new String[] {
                mockRoot,
                "http://localhost:" + mockPort,
                "http://LOCALHOST:" + mockPort,
                "http://[::1]:" + mockPort,
                "http://[0:0:0:0:0:0:0:1]:" + mockPort,
                "http://[::ffff:127.0.0.1]:" + mockPort,
                "http://127.0.0.2:" + mockPort,
                "HTTP://127.0.0.1:" + mockPort}) {
            OpenAiCompatibleClient client = new OpenAiCompatibleClient(
                    properties(loopbackBase), MAPPER, keyEnvironment(API_KEY));
            URI endpoint = client.resolveEndpoint();
            assertEquals(loopbackBase + "/chat/completions", endpoint.toString(), loopbackBase);
        }

        // The real 127.0.0.1 mock endpoint still works end-to-end.
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(
                "{\"headline\":\"本地回环可用\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}", 2)));
        LlmSummary summary = summarizer(properties(mockRoot), API_KEY)
                .summarize("2026-12-29", "morning", candidates());
        assertEquals("本地回环可用", summary.headline());
        assertEquals(1, server.requests("/chat/completions").size());
    }

    @Test
    void briefingLlmApiKeyPropertyIsIgnoredOnlyEnvironmentVariablesAreAccepted() {
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(
                "{\"headline\":\"不应调用\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}", 1)));
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("briefing.llm.api-key", "sk-config-property-must-not-be-used");
        BriefingProperties props = properties(server.url(""));
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(props, MAPPER, environment);
        LlmSummarizer summarizer = new LlmSummarizer(props, client, MAPPER);

        LlmException error = assertThrows(LlmException.class,
                () -> summarizer.summarize("2026-12-29", "morning", candidates()));
        assertEquals(LlmException.GENERATION_FAILED, error.getMessage());
        assertTrue(server.requests().isEmpty(), "briefing.llm.api-key must not be used as a key source");

        // With an environment key present, only that key is used (the config property is ignored).
        MockEnvironment withEnvKey = new MockEnvironment();
        withEnvKey.setProperty("briefing.llm.api-key", "sk-config-property-must-not-be-used");
        withEnvKey.setProperty("BRIEFING_LLM_API_KEY", "sk-env-only-key");
        LlmSummarizer withKey = new LlmSummarizer(props,
                new OpenAiCompatibleClient(props, MAPPER, withEnvKey), MAPPER);
        LlmSummary summary = withKey.summarize("2026-12-29", "morning", candidates());
        assertEquals("不应调用", summary.headline());
        assertEquals("Bearer sk-env-only-key", server.requests().get(0).header("authorization"));
        assertFalse(server.requests().get(0).body().contains("sk-env-only-key"));
        assertFalse(server.requests().get(0).body().contains("sk-config-property-must-not-be-used"));
    }

    @Test
    void defaultPromptPathWorksFromServerWorkingDirectoryOrRepoRoot() {
        server.routeReply("/chat/completions", MockHttpServer.Reply.json(chatResponse(
                "{\"headline\":\"默认提示词\",\"items\":[{\"index\":0,\"summary\":\"s\"}]}", 5)));
        BriefingProperties properties = new BriefingProperties();
        properties.getLlm().setBaseUrl(server.url(""));
        properties.getLlm().setPromptPath("prompts/morning.txt");
        LlmSummarizer summarizer = summarizer(properties, API_KEY);
        LlmSummary summary = summarizer.summarize("2026-12-29", "morning", candidates());
        assertEquals("默认提示词", summary.headline());
        assertEquals(5, summary.tokens());
        JsonNode body = parseUnchecked(server.requests().get(0).body());
        assertTrue(body.get("messages").get(0).get("content").asText().contains("安全规则"));
    }

    private static JsonNode parseUnchecked(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
