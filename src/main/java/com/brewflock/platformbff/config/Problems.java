package com.brewflock.platformbff.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** The one shape of an error: RFC 9457, with a machine-readable code the web app can act on. */
public final class Problems {

    public static final String SESSION_EXPIRED = "SESSION_EXPIRED";

    public static ProblemDetail of(HttpStatus status, String title, String detail, String code) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setProperty("code", code);
        return problem;
    }

    /** For filters, which run before Spring MVC can map an exception. Text is fixed, never from the request. */
    public static void write(HttpServletResponse response, HttpStatus status, String title, String detail, String code)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType("application/problem+json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status.value()
                + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}");
    }

    private Problems() {
    }
}
