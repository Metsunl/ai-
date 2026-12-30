package com.team.briefing.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps every failure to the contract envelope. Internal error details are logged on the
 * server only and never returned to the client.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiEnvelope<Void>> handleApiException(ApiException ex) {
        return error(ex.status(), ex.code(), ex.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiEnvelope<Void>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return error(HttpStatus.BAD_REQUEST, ErrorCodes.INVALID_REQUEST, "请求体格式无效");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiEnvelope<Void>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex) {
        return error(HttpStatus.BAD_REQUEST, ErrorCodes.INVALID_REQUEST, "请求体必须为 JSON");
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiEnvelope<Void>> handleNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        return error(HttpStatus.BAD_REQUEST, ErrorCodes.INVALID_REQUEST, ErrorCodes.MSG_INVALID_REQUEST);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, ServletRequestBindingException.class})
    public ResponseEntity<ApiEnvelope<Void>> handleBadParameter(Exception ex) {
        return error(HttpStatus.BAD_REQUEST, ErrorCodes.INVALID_REQUEST, ErrorCodes.MSG_INVALID_REQUEST);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class,
            HttpRequestMethodNotSupportedException.class})
    public ResponseEntity<ApiEnvelope<Void>> handleNotFound(Exception ex) {
        return error(HttpStatus.NOT_FOUND, ErrorCodes.NOT_FOUND, ErrorCodes.MSG_NOT_FOUND);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiEnvelope<Void>> handleUnexpected(Exception ex) {
        // Privacy: log only the exception class name; raw messages and stack traces can
        // contain local paths, SQL details or user data. The client gets a generic message.
        log.error("Unhandled error while processing request ({})", ex.getClass().getName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR, ErrorCodes.MSG_INTERNAL_ERROR);
    }

    private static ResponseEntity<ApiEnvelope<Void>> error(HttpStatus status, String code, String message) {
        String safeMessage = (message == null || message.isBlank()) ? ErrorCodes.MSG_INVALID_REQUEST : message;
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiEnvelope.error(code, safeMessage));
    }
}
