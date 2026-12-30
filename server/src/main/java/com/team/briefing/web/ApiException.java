package com.team.briefing.web;

import org.springframework.http.HttpStatus;

/** Application error carrying the HTTP status and stable contract error code. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ErrorCodes.INVALID_REQUEST, message);
    }

    public static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.NOT_FOUND, ErrorCodes.MSG_NOT_FOUND);
    }

    public static ApiException generationInProgress() {
        return new ApiException(HttpStatus.CONFLICT, ErrorCodes.GENERATION_IN_PROGRESS,
                ErrorCodes.MSG_GENERATION_IN_PROGRESS);
    }
}
