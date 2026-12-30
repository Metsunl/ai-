package com.team.briefing.web;

import com.team.briefing.security.LocalTokenValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Local service boundary for all requests:
 * <ul>
 *   <li>{@code TRACE} is always rejected here and never forwarded to Spring MVC or any
 *       Servlet, so there is no TRACE reflection / cross-site tracing risk. Priority:
 *       {@code Origin} header present -&gt; 403 FORBIDDEN; for {@code /api/*} a missing or
 *       invalid token -&gt; 401 UNAUTHORIZED; otherwise 404 NOT_FOUND (applies to
 *       {@code /api/*} with a valid token and to non-{@code /api} paths). Responses are
 *       fixed JSON envelopes and never echo request headers.</li>
 *   <li>For all other methods, {@code /api/*} requests: any {@code Origin} header -&gt; 403
 *       FORBIDDEN (checked first, so it wins over 401 and also applies to health and
 *       OPTIONS); {@code GET /api/health} is allowed without a token; everything else
 *       requires a matching {@code X-Briefing-Token} header, else 401.</li>
 *   <li>Authenticated {@code OPTIONS} requests are rejected with the JSON error envelope
 *       (404 NOT_FOUND): Spring's default OPTIONS handling would otherwise answer 200 with
 *       an empty body, which is not a JSON envelope.</li>
 *   <li>Non-{@code /api} requests with other methods pass through to Spring MVC.</li>
 * </ol>
 * No CORS headers are ever emitted.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AuthOriginFilter extends OncePerRequestFilter {

    private final LocalTokenValidator tokenValidator;
    private final ObjectMapper objectMapper;

    public AuthOriginFilter(LocalTokenValidator tokenValidator, ObjectMapper objectMapper) {
        this.tokenValidator = tokenValidator;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();

        if ("TRACE".equalsIgnoreCase(method)) {
            // Never forward TRACE to the Servlet pipeline (prevents header echo / XST).
            if (request.getHeader("Origin") != null) {
                writeError(response, HttpServletResponse.SC_FORBIDDEN,
                        ErrorCodes.FORBIDDEN, ErrorCodes.MSG_FORBIDDEN);
                return;
            }
            if (isApiPath(path) && !tokenValidator.matches(request.getHeader("X-Briefing-Token"))) {
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                        ErrorCodes.UNAUTHORIZED, ErrorCodes.MSG_UNAUTHORIZED);
                return;
            }
            writeError(response, HttpServletResponse.SC_NOT_FOUND,
                    ErrorCodes.NOT_FOUND, ErrorCodes.MSG_NOT_FOUND);
            return;
        }

        if (!isApiPath(path)) {
            filterChain.doFilter(request, response);
            return;
        }
        if (request.getHeader("Origin") != null) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN,
                    ErrorCodes.FORBIDDEN, ErrorCodes.MSG_FORBIDDEN);
            return;
        }
        if (isHealth(method, path)) {
            filterChain.doFilter(request, response);
            return;
        }
        if (!tokenValidator.matches(request.getHeader("X-Briefing-Token"))) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    ErrorCodes.UNAUTHORIZED, ErrorCodes.MSG_UNAUTHORIZED);
            return;
        }
        // No CORS preflight is supported; an authenticated OPTIONS request must still get
        // the unified JSON error envelope instead of Spring's 200 empty-body response.
        if ("OPTIONS".equalsIgnoreCase(method)) {
            writeError(response, HttpServletResponse.SC_NOT_FOUND,
                    ErrorCodes.NOT_FOUND, ErrorCodes.MSG_NOT_FOUND);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean isApiPath(String path) {
        return path.equals("/api") || path.startsWith("/api/");
    }

    private boolean isHealth(String method, String path) {
        return "GET".equals(method) && "/api/health".equals(path);
    }

    private void writeError(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        objectMapper.writeValue(response.getOutputStream(), ApiEnvelope.error(code, message));
        response.flushBuffer();
    }
}
