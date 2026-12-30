package com.team.briefing.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Fallback for errors that bypass {@link GlobalExceptionHandler} (for example container
 * level failures). Always writes the unified JSON envelope and never exposes exception
 * messages, stack traces, request paths or headers.
 */
@Controller
public class ApiErrorController implements ErrorController {

    private final ObjectMapper objectMapper;

    public ApiErrorController(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @RequestMapping("${server.error.path:${error.path:/error}}")
    public void handleError(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Object attribute = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = attribute instanceof Integer code ? code : HttpServletResponse.SC_INTERNAL_SERVER_ERROR;

        int mappedStatus;
        String code;
        String message;
        switch (status) {
            case 400 -> {
                mappedStatus = 400;
                code = ErrorCodes.INVALID_REQUEST;
                message = ErrorCodes.MSG_INVALID_REQUEST;
            }
            case 401 -> {
                mappedStatus = 401;
                code = ErrorCodes.UNAUTHORIZED;
                message = ErrorCodes.MSG_UNAUTHORIZED;
            }
            case 403 -> {
                mappedStatus = 403;
                code = ErrorCodes.FORBIDDEN;
                message = ErrorCodes.MSG_FORBIDDEN;
            }
            case 404 -> {
                mappedStatus = 404;
                code = ErrorCodes.NOT_FOUND;
                message = ErrorCodes.MSG_NOT_FOUND;
            }
            case 409 -> {
                mappedStatus = 409;
                code = ErrorCodes.GENERATION_IN_PROGRESS;
                message = ErrorCodes.MSG_GENERATION_IN_PROGRESS;
            }
            default -> {
                mappedStatus = 500;
                code = ErrorCodes.INTERNAL_ERROR;
                message = ErrorCodes.MSG_INTERNAL_ERROR;
            }
        }
        response.setStatus(mappedStatus);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        objectMapper.writeValue(response.getOutputStream(), ApiEnvelope.error(code, message));
    }
}
