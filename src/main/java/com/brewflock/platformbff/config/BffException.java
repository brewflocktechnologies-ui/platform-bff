package com.brewflock.platformbff.config;

import org.springframework.http.HttpStatus;

/** A refusal with its status and code; mapped to a problem by {@link ErrorHandler}. */
public class BffException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public BffException(HttpStatus status, String code, String message) {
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

    public static BffException sessionExpired() {
        return new BffException(HttpStatus.UNAUTHORIZED, Problems.SESSION_EXPIRED, "Sign in again.");
    }
}
