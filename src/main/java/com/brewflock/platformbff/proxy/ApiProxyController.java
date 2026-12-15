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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * `/bff/api/**` is `/api/**` of platform-core, called with the bearer token this service holds for the session.
 * The browser never sends or sees a token. Only `/api/v1/` is reachable, only these methods and headers pass, and
 * what the upstream answers is returned as it is (RFC 9457 problems included).
 */
@RestController
class ApiProxyController {

    private static final Logger log = LoggerFactory.getLogger(ApiProxyController.class);

    private static final String PREFIX = "/bff";
    private static final String ALLOWED_PATH = "/api/v1/";
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    /** What the app may set. The Authorization header is this service's, and cookies never go upstream. */
    private static final List<String> REQUEST_HEADERS = List.of(HttpHeaders.ACCEPT, HttpHeaders.CONTENT_TYPE,
            "Idempotency-Key", "X-Tenant-ID");
    private static final List<String> RESPONSE_HEADERS = List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.RETRY_AFTER,
            HttpHeaders.ETAG);
    /** No JSON of the API is larger; the gateway enforces the same limit. */
    private static final int MAX_REQUEST = 64 * 1024;
    private static final int MAX_RESPONSE = 8 * 1024 * 1024;

    private final RestClient core;
    private final Sessions sessions;

    ApiProxyController(RestClient coreRestClient, Sessions sessions) {
        this.core = coreRestClient;
        this.sessions = sessions;
    }

    private record Upstream(int status, HttpHeaders headers, byte[] body) {
    }

    @RequestMapping("/bff/api/**")
    ResponseEntity<byte[]> forward(HttpServletRequest request) throws IOException {
        if (!METHODS.contains(request.getMethod())) {
            throw new BffException(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "This method is not allowed.");
        }
        String target = target(request);
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST + 1);
        if (body.length > MAX_REQUEST) {
            throw new BffException(HttpStatus.CONTENT_TOO_LARGE, "REQUEST_TOO_LARGE", "The request is too large.");
        }

        String token = sessions.accessToken(request);
        Upstream answer = call(request, target, body, token);
        if (answer.status() == 401) {
            // The token looked good here but platform-core refused it: refresh once and try once more
            answer = call(request, target, body, sessions.refreshNow(request));
            if (answer.status() == 401) {
                throw BffException.sessionExpired();
            }
        }
        return respond(answer);
    }

    /** The path and query for platform-core, or a refusal. Checked on the raw text, before any decoding. */
    private static String target(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String path = uri.startsWith(PREFIX) ? uri.substring(PREFIX.length()) : uri;
        String lower = path.toLowerCase(Locale.ROOT);
        boolean bad = !path.startsWith(ALLOWED_PATH) || lower.contains("..") || lower.contains("%2e")
                || lower.contains("%2f") || lower.contains("%5c") || lower.contains("//") || lower.contains("\\")
                || lower.contains(";") || path.chars().anyMatch(c -> c < 0x20 || c == 0x7f);
        if (bad) {
            throw new BffException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such resource.");
        }
        String query = request.getQueryString();
        return query == null ? path : path + "?" + query;
    }

    private Upstream call(HttpServletRequest request, String target, byte[] body, String token) {
        try {
            return core.method(HttpMethod.valueOf(request.getMethod())).uri(URI.create(target)).headers(headers -> {
                for (String name : REQUEST_HEADERS) {
                    String value = request.getHeader(name);
                    if (value != null) {
                        headers.set(name, value);
                    }
                }
                headers.setBearerAuth(token);
            }).body(body.length == 0 && !hasBody(request) ? new byte[0] : body)
                    .exchange((req, res) -> new Upstream(res.getStatusCode().value(), res.getHeaders(),
                            res.getBody().readNBytes(MAX_RESPONSE + 1)));
        } catch (RestClientException e) {
            log.warn("platform-core did not answer: {}", e.getClass().getSimpleName());
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_UNAVAILABLE",
                    "The service is not available right now.");
        }
    }

    private static boolean hasBody(HttpServletRequest request) {
        return !"GET".equals(request.getMethod()) && !"DELETE".equals(request.getMethod());
    }

    private static ResponseEntity<byte[]> respond(Upstream answer) {
        if (answer.body().length > MAX_RESPONSE) {
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_TOO_LARGE", "The answer is too large.");
        }
        HttpHeaders headers = new HttpHeaders();
        for (String name : RESPONSE_HEADERS) {
            String value = answer.headers().getFirst(name);
            if (value != null) {
                headers.set(name, value);
            }
        }
        headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        if (headers.getContentType() == null && answer.body().length > 0) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return new ResponseEntity<>(answer.body(), headers, answer.status());
    }
}
