package com.team.briefing.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;

/**
 * Replaces Tomcat's default HTML error report for container-level failures (for example
 * malformed request targets such as {@code /api%2Fhealth} or {@code /api/health%00} that
 * Tomcat rejects before Spring MVC is reached) with the contract's unified JSON error
 * envelope.
 *
 * <p>Only uncommitted error responses with no body written yet are rewritten. Responses
 * produced by Spring MVC (controllers, {@link GlobalExceptionHandler} and
 * {@link ApiErrorController}) always write a JSON body, so {@code getContentWritten()}
 * is greater than zero and this valve leaves them untouched. The valve is mounted on the
 * embedded Tomcat Host via {@code TomcatErrorConfig}.</p>
 */
public class JsonErrorReportValve extends ErrorReportValve {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FALLBACK_JSON =
            "{\"schema_version\":1,\"data\":null,\"error\":{\"code\":\"INTERNAL_ERROR\",\"message\":\"服务暂时不可用\"}}";

    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
            return;
        }

        int httpStatus;
        String code;
        String message;
        switch (status) {
            case 401 -> {
                httpStatus = 401;
                code = ErrorCodes.UNAUTHORIZED;
                message = ErrorCodes.MSG_UNAUTHORIZED;
            }
            case 403 -> {
                httpStatus = 403;
                code = ErrorCodes.FORBIDDEN;
                message = ErrorCodes.MSG_FORBIDDEN;
            }
            case 404 -> {
                httpStatus = 404;
                code = ErrorCodes.NOT_FOUND;
                message = ErrorCodes.MSG_NOT_FOUND;
            }
            case 409 -> {
                httpStatus = 409;
                code = ErrorCodes.GENERATION_IN_PROGRESS;
                message = ErrorCodes.MSG_GENERATION_IN_PROGRESS;
            }
            default -> {
                if (status >= 500) {
                    httpStatus = 500;
                    code = ErrorCodes.INTERNAL_ERROR;
                    message = ErrorCodes.MSG_INTERNAL_ERROR;
                } else {
                    // 400 and any other container-level 4xx (for example 414/431) map to
                    // the contract's 400 INVALID_REQUEST response.
                    httpStatus = 400;
                    code = ErrorCodes.INVALID_REQUEST;
                    message = "请求格式无效";
                }
            }
        }

        String json;
        try {
            json = MAPPER.writeValueAsString(ApiEnvelope.error(code, message));
        } catch (JsonProcessingException e) {
            httpStatus = 500;
            json = FALLBACK_JSON;
        }

        try {
            response.setStatus(httpStatus);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.setHeader("Cache-Control", "no-store");
            response.setContentLength(json.getBytes(StandardCharsets.UTF_8).length);
            PrintWriter writer = response.getReporter();
            if (writer != null) {
                writer.write(json);
                response.finishResponse();
            }
        } catch (IOException | IllegalStateException e) {
            // The response is no longer writable (for example the client disconnected).
            // Swallow the failure: never fall back to Tomcat's HTML error page.
        }
    }
}
