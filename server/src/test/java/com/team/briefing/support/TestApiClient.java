package com.team.briefing.support;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal HTTP client for contract tests (java.net.http, no implicit Origin header). */
public final class TestApiClient {

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String baseUrl;

    public TestApiClient(int port) {
        this.baseUrl = "http://127.0.0.1:" + port;
    }

    public record Response(int status, String body, HttpHeaders headers) {

        public JsonNode json() {
            return ContractFixtures.parse(body);
        }

        public String contentType() {
            return headers.firstValue("Content-Type").orElse("");
        }
    }

    public Response request(String method, String path, Map<String, String> headers, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20));
        headers.forEach(builder::header);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        try {
            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(response.statusCode(), response.body(), response.headers());
        } catch (IOException e) {
            throw new IllegalStateException("HTTP request failed: " + method + " " + path, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HTTP request interrupted", e);
        }
    }

    private static Map<String, String> headers(String token, String origin, String contentType) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (token != null) {
            headers.put("X-Briefing-Token", token);
        }
        if (origin != null) {
            headers.put("Origin", origin);
        }
        if (contentType != null) {
            headers.put("Content-Type", contentType);
        }
        return headers;
    }

    public Response get(String path, String token) {
        return request("GET", path, headers(token, null, null), null);
    }

    public Response getWithOrigin(String path, String token, String origin) {
        return request("GET", path, headers(token, origin, null), null);
    }

    public Response post(String path, String token, String body, String contentType) {
        return request("POST", path, headers(token, null, contentType), body);
    }

    public Response postJson(String path, String token, String body) {
        return post(path, token, body, "application/json");
    }

    public Response patch(String path, String token, String body, String contentType) {
        return request("PATCH", path, headers(token, null, contentType), body);
    }

    public Response patchJson(String path, String token, String body) {
        return patch(path, token, body, "application/json");
    }

    public Response delete(String path, String token) {
        return request("DELETE", path, headers(token, null, null), null);
    }

    public Response optionsWithOrigin(String path, String token, String origin) {
        return request("OPTIONS", path, headers(token, origin, null), null);
    }

    public Response requestWithOrigin(String method, String path, String token, String origin, String body,
            String contentType) {
        return request(method, path, headers(token, origin, contentType), body);
    }
}
