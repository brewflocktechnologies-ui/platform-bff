package com.brewflock.platformbff.proxy;

import com.brewflock.platformbff.config.BffException;
import com.brewflock.platformbff.session.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The rules every proxied call obeys, and the buffered call itself. Shared by `/bff/api/**` (platform-core) and
 * `/bff/agent/**` (platform-aiagent): one discipline, not two.
 */
@Component
public class Forwarder {

    private static final Logger log = LoggerFactory.getLogger(Forwarder.class);

    static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    static final List<String> RESPONSE_HEADERS = List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.RETRY_AFTER,
            HttpHeaders.ETAG);
    /** No JSON of either API is larger; the gateway enforces the same limit. */
    static final int MAX_REQUEST = 64 * 1024;
    static final int MAX_RESPONSE = 8 * 1024 * 1024;

    private final Sessions sessions;

    Forwarder(Sessions sessions) {
        this.sessions = sessions;
    }

    private record Upstream(int status, HttpHeaders headers, byte[] body) {
    }

    static void checkMethod(HttpServletRequest request) {
        if (!METHODS.contains(request.getMethod())) {
            throw new BffException(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "This method is not allowed.");
        }
    }

    static byte[] readBody(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST + 1);
        if (body.length > MAX_REQUEST) {
            throw new BffException(HttpStatus.CONTENT_TOO_LARGE, "REQUEST_TOO_LARGE", "The request is too large.");
        }
        return body;
    }

    /**
     * The path and query for the upstream, or a refusal. Checked on the raw text, before any decoding:
     * what is left after {@code prefix} must start with {@code required}, and {@code base} is put in front of it.
     */
    static String target(HttpServletRequest request, String prefix, String required, String base) {
        String uri = request.getRequestURI();
        String rest = uri.startsWith(prefix) ? uri.substring(prefix.length()) : uri;
        String lower = rest.toLowerCase(Locale.ROOT);
        boolean bad = !rest.startsWith(required) || lower.contains("..") || lower.contains("%2e")
                || lower.contains("%2f") || lower.contains("%5c") || lower.contains("//") || lower.contains("\\")
                || lower.contains(";") || rest.chars().anyMatch(c -> c < 0x20 || c == 0x7f);
        if (bad) {
            throw new BffException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such resource.");
        }
        String query = request.getQueryString();
        return base + rest + (query == null ? "" : "?" + query);
    }

    /** The named request headers, and this service's own bearer token. Never the browser's. */
    static void requestHeaders(HttpServletRequest request, List<String> allowed, HttpHeaders headers, String token) {
        for (String name : allowed) {
            String value = request.getHeader(name);
            if (value != null) {
                headers.set(name, value);
            }
        }
        headers.setBearerAuth(token);
    }

    /** A whole answer, read into memory. A token the upstream refuses is refreshed once and the call repeated. */
    ResponseEntity<byte[]> forward(HttpServletRequest request, RestClient client, String target, byte[] body,
                                   List<String> allowedHeaders) {
        String token = sessions.accessToken(request);
        Upstream answer = call(request, client, target, body, allowedHeaders, token);
        if (answer.status() == 401) {
            answer = call(request, client, target, body, allowedHeaders, sessions.refreshNow(request));
            if (answer.status() == 401) {
                throw BffException.sessionExpired();
            }
        }
        return respond(answer.status(), answer.headers()::getFirst, answer.body());
    }

    private Upstream call(HttpServletRequest request, RestClient client, String target, byte[] body,
                          List<String> allowedHeaders, String token) {
        try {
            return client.method(HttpMethod.valueOf(request.getMethod())).uri(URI.create(target))
                    .headers(headers -> requestHeaders(request, allowedHeaders, headers, token))
                    .body(body.length == 0 && !hasBody(request) ? new byte[0] : body)
                    .exchange((req, res) -> new Upstream(res.getStatusCode().value(), res.getHeaders(),
                            res.getBody().readNBytes(MAX_RESPONSE + 1)));
        } catch (RestClientException e) {
            log.warn("the upstream did not answer: {}", e.getClass().getSimpleName());
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_UNAVAILABLE",
                    "The service is not available right now.");
        }
    }

    private static boolean hasBody(HttpServletRequest request) {
        return !"GET".equals(request.getMethod()) && !"DELETE".equals(request.getMethod());
    }

    /** A whole answer as this service returns it: only the allowed headers, and never more than MAX_RESPONSE. */
    static ResponseEntity<byte[]> respond(int status, java.util.function.Function<String, String> upstream,
                                          byte[] body) {
        if (body.length > MAX_RESPONSE) {
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_TOO_LARGE", "The answer is too large.");
        }
        HttpHeaders headers = responseHeaders(upstream);
        if (headers.getContentType() == null && body.length > 0) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return new ResponseEntity<>(body, headers, status);
    }

    /** Only the named headers come back. An upstream Set-Cookie never does. */
    static HttpHeaders responseHeaders(java.util.function.Function<String, String> upstream) {
        HttpHeaders headers = new HttpHeaders();
        for (String name : RESPONSE_HEADERS) {
            String value = upstream.apply(name);
            if (value != null) {
                headers.set(name, value);
            }
        }
        headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        return headers;
    }
}
