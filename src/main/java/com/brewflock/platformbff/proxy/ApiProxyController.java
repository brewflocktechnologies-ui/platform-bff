package com.brewflock.platformbff.proxy;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.util.List;

/**
 * `/bff/api/**` is `/api/**` of platform-core, called with the bearer token this service holds for the session.
 * The browser never sends or sees a token. Only `/api/v1/` is reachable, only these methods and headers pass, and
 * what the upstream answers is returned as it is (RFC 9457 problems included). The rules are in {@link Forwarder}.
 */
@RestController
class ApiProxyController {

    private static final String PREFIX = "/bff/api";
    /** What the app may set. The Authorization header is this service's, and cookies never go upstream. */
    private static final List<String> REQUEST_HEADERS = List.of(HttpHeaders.ACCEPT, HttpHeaders.CONTENT_TYPE,
            "Idempotency-Key", "X-Tenant-ID");

    private final RestClient core;
    private final Forwarder forwarder;

    ApiProxyController(RestClient coreRestClient, Forwarder forwarder) {
        this.core = coreRestClient;
        this.forwarder = forwarder;
    }

    @RequestMapping("/bff/api/**")
    ResponseEntity<byte[]> forward(HttpServletRequest request) throws IOException {
        Forwarder.checkMethod(request);
        String target = Forwarder.target(request, PREFIX, "/v1/", "/api");
        byte[] body = Forwarder.readBody(request);
        return forwarder.forward(request, core, target, body, REQUEST_HEADERS);
    }
}
