package com.team.briefing.summarize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.team.briefing.config.BriefingProperties;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Minimal OpenAI-compatible chat-completions client (non-streaming).
 *
 * <p>Privacy/safety: the API key is resolved only from {@code BRIEFING_LLM_API_KEY}
 * (falling back to {@code DEEPSEEK_API_KEY}) and sent only in the {@code Authorization}
 * header. Plain HTTP endpoints are rejected unless the host is a loopback address
 * ({@code localhost}, {@code 127.0.0.0/8} or {@code ::1}), so the key can never travel in
 * cleartext to a remote host while local mock servers / gateways still work. Prompts,
 * response bodies, keys and request URLs are never logged or included in thrown exception
 * messages. Response bodies are capped at 1 MB.</p>
 */
@Component
public class OpenAiCompatibleClient {

    public static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final long MIN_TIMEOUT_MS = 50L;

    private final BriefingProperties properties;
    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final HttpClient httpClient;
    private final long timeoutMs;
    private final ExecutorService bodyReaderPool;

    public OpenAiCompatibleClient(BriefingProperties properties, ObjectMapper objectMapper,
            Environment environment) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.environment = environment;
        this.timeoutMs = Math.max(MIN_TIMEOUT_MS, properties.getLlm().getTimeoutMs());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.bodyReaderPool = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "briefing-llm-body");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        bodyReaderPool.shutdownNow();
    }

    /**
     * Sends one non-streaming chat completion request and returns the first choice's
     * message content plus optional total token usage.
     */
    public ChatResult complete(String systemPrompt, String userJson) {
        String apiKey = resolveApiKey();
        if (apiKey.isEmpty()) {
            throw new LlmException();
        }
        String model = properties.getLlm().getModel();
        if (model == null || model.isBlank()) {
            throw new LlmException();
        }
        URI endpoint = resolveEndpoint();
        String body;
        try {
            ObjectNode root = objectMapper.createObjectNode();
            root.put("model", model.trim());
            root.put("temperature", properties.getLlm().getTemperature());
            ArrayNode messages = root.putArray("messages");
            ObjectNode system = messages.addObject();
            system.put("role", "system");
            system.put("content", systemPrompt == null ? "" : systemPrompt);
            ObjectNode user = messages.addObject();
            user.put("role", "user");
            user.put("content", userJson == null ? "" : userJson);
            body = objectMapper.writeValueAsString(root);
        } catch (IOException | RuntimeException e) {
            throw new LlmException();
        }

        long deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8)))
                    .build();
        } catch (RuntimeException e) {
            throw new LlmException();
        }

        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            throw new LlmException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException();
        } catch (IOException | RuntimeException e) {
            throw new LlmException();
        }

        InputStream responseBody = response.body();
        try {
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                closeQuietly(responseBody);
                throw new LlmException();
            }
            try {
                long declared = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
                if (declared > MAX_RESPONSE_BYTES) {
                    closeQuietly(responseBody);
                    throw new LlmException();
                }
            } catch (NumberFormatException ignored) {
                // Content-Length is advisory; the streaming cap below still applies.
            }
            byte[] bytes = readBounded(responseBody, deadlineNanos);
            return parseCompletion(bytes);
        } catch (LlmException e) {
            closeQuietly(responseBody);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(responseBody);
            throw new LlmException();
        }
    }

    private byte[] readBounded(InputStream input, long deadlineNanos) {
        if (input == null) {
            throw new LlmException();
        }
        Future<byte[]> future;
        try {
            future = bodyReaderPool.submit(() -> readLimited(input, deadlineNanos));
        } catch (RuntimeException e) {
            closeQuietly(input);
            throw new LlmException();
        }
        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                future.cancel(true);
                closeQuietly(input);
                throw new LlmException();
            }
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            closeQuietly(input);
            throw new LlmException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            closeQuietly(input);
            throw new LlmException();
        } catch (ExecutionException | RuntimeException e) {
            future.cancel(true);
            closeQuietly(input);
            throw new LlmException();
        }
    }

    private static byte[] readLimited(InputStream input, long deadlineNanos) throws IOException {
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            while (true) {
                if (deadlineNanos - System.nanoTime() <= 0) {
                    throw new IOException("llm response timeout");
                }
                int read = in.read(buffer);
                if (read == -1) {
                    return out.toByteArray();
                }
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("llm response too large");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private ChatResult parseCompletion(byte[] bytes) {
        try {
            JsonNode root = objectMapper.readTree(bytes);
            if (root == null || !root.isObject()) {
                throw new LlmException();
            }
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new LlmException();
            }
            JsonNode message = choices.get(0).get("message");
            if (message == null || !message.isObject()) {
                throw new LlmException();
            }
            JsonNode content = message.get("content");
            if (content == null || !content.isTextual()) {
                throw new LlmException();
            }
            Integer tokens = null;
            JsonNode usage = root.get("usage");
            if (usage != null && usage.isObject()) {
                JsonNode total = usage.get("total_tokens");
                if (total != null && total.isIntegralNumber() && total.canConvertToInt()
                        && total.intValue() >= 0) {
                    tokens = total.intValue();
                }
            }
            return new ChatResult(content.asText(), tokens);
        } catch (LlmException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new LlmException();
        }
    }

    /**
     * The API key comes only from the environment / environment properties:
     * {@code BRIEFING_LLM_API_KEY}, falling back to {@code DEEPSEEK_API_KEY}. A
     * {@code briefing.llm.api-key} configuration property is intentionally ignored.
     */
    private String resolveApiKey() {
        String key = firstNonBlank(
                environment.getProperty("BRIEFING_LLM_API_KEY"),
                environment.getProperty("DEEPSEEK_API_KEY"));
        return key == null ? "" : key.trim();
    }

    /**
     * Resolves and validates the chat-completions endpoint. HTTPS is always allowed;
     * plain HTTP is allowed only for loopback hosts ({@code localhost}, {@code 127.0.0.0/8}
     * IPv4 literals, {@code ::1}/{@code [::1]}) so local mock servers and gateways keep
     * working. Any other HTTP host is rejected before a request is built, without doing
     * DNS lookups for public hostnames.
     */
    URI resolveEndpoint() {
        String base = properties.getLlm().getBaseUrl();
        if (base == null || base.isBlank()) {
            throw new LlmException();
        }
        String normalized = base.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(normalized + "/chat/completions");
        } catch (IllegalArgumentException e) {
            throw new LlmException();
        }
        String scheme = uri.getScheme();
        if (scheme == null || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawUserInfo() != null) {
            throw new LlmException();
        }
        if (scheme.equalsIgnoreCase("https")) {
            return uri;
        }
        if (scheme.equalsIgnoreCase("http") && isLoopbackHost(uri.getHost())) {
            return uri;
        }
        // Never send the Authorization header over plaintext HTTP to a remote host.
        throw new LlmException();
    }

    static boolean isLoopbackHost(String rawHost) {
        if (rawHost == null) {
            return false;
        }
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.equals("localhost")) {
            return true;
        }
        if (host.indexOf(':') >= 0) {
            return isIpv6Loopback(host);
        }
        return isIpv4Loopback(host);
    }

    private static boolean isIpv4Loopback(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        int first = -1;
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return false;
            }
            if (i == 0) {
                first = value;
            }
        }
        return first == 127;
    }

    /**
     * Returns true only for the IPv6 loopback address ({@code ::1} and its expanded or
     * IPv4-mapped forms). Parsed manually so arbitrary host strings never reach DNS.
     */
    private static boolean isIpv6Loopback(String host) {
        if (host.indexOf('%') >= 0) {
            return false; // zone identifiers are not accepted
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean allowed = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':' || c == '.';
            if (!allowed) {
                return false;
            }
        }
        if (host.indexOf('.') >= 0) {
            int colon = host.lastIndexOf(':');
            if (colon < 0) {
                return false;
            }
            String prefix = host.substring(0, colon);
            String embeddedV4 = host.substring(colon + 1);
            boolean loopbackPrefix = prefix.equals("::ffff")
                    || prefix.equals("0:0:0:0:0:ffff")
                    || prefix.equals("::");
            return loopbackPrefix && isIpv4Loopback(embeddedV4);
        }
        String[] halves = host.split("::", -1);
        if (halves.length > 2) {
            return false;
        }
        List<Integer> left = parseIpv6Groups(halves[0]);
        List<Integer> right = halves.length == 2 ? parseIpv6Groups(halves[1]) : List.of();
        if (left == null || right == null) {
            return false;
        }
        int[] groups = new int[8];
        if (halves.length == 1) {
            if (left.size() != 8) {
                return false;
            }
            for (int i = 0; i < 8; i++) {
                groups[i] = left.get(i);
            }
        } else {
            if (left.size() + right.size() > 7) {
                return false; // "::" must compress at least one group
            }
            for (int i = 0; i < left.size(); i++) {
                groups[i] = left.get(i);
            }
            int offset = 8 - right.size();
            for (int i = 0; i < right.size(); i++) {
                groups[offset + i] = right.get(i);
            }
        }
        for (int i = 0; i < 7; i++) {
            if (groups[i] != 0) {
                return false;
            }
        }
        return groups[7] == 1;
    }

    private static List<Integer> parseIpv6Groups(String part) {
        if (part.isEmpty()) {
            return List.of();
        }
        String[] raw = part.split(":", -1);
        List<Integer> groups = new ArrayList<>(raw.length);
        for (String group : raw) {
            if (group.isEmpty() || group.length() > 4) {
                return null;
            }
            int value = 0;
            for (int i = 0; i < group.length(); i++) {
                int digit = Character.digit(group.charAt(i), 16);
                if (digit < 0) {
                    return null;
                }
                value = (value << 4) | digit;
            }
            groups.add(value);
        }
        return groups;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // Best effort close.
        }
    }

    public record ChatResult(String content, Integer tokens) {
    }
}
