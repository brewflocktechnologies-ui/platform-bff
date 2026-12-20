package com.brewflock.platformbff.proxy;

import com.brewflock.platformbff.config.BffException;
import com.brewflock.platformbff.config.BffProperties;
import com.brewflock.platformbff.session.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * `/bff/agent/**` is `/api/v1/**` of platform-aiagent, called with the bearer token this service holds for the
 * session. Same discipline as `/bff/api/**` ({@link Forwarder}): the path is checked on the raw text, only the
 * allowed methods and headers pass, the browser's own Authorization and cookies never go upstream, and no session
 * means 401 SESSION_EXPIRED.
 *
 * <p>One thing is different. The agent answers `GET /conversations/{id}/events` with `text/event-stream`, and the
 * answer is written into it token by token. A request that asks for that media type is not buffered: the upstream
 * bytes are written to the browser and flushed as they arrive. Writing blocks when the browser is slow, which
 * stops the reading, which is the flow control; when the browser goes away the write fails and the upstream
 * stream is closed, which cancels the upstream request. A watchdog closes it too when nothing has arrived for
 * the idle timeout, or when the whole stream has run past the total one.
 */
@RestController
class AgentProxyController {

    private static final Logger log = LoggerFactory.getLogger(AgentProxyController.class);

    private static final String PREFIX = "/bff/agent";
    private static final String BASE = "/api/v1";
    /** As for platform-core, plus the header a browser sends when it reconnects to a stream. */
    private static final List<String> REQUEST_HEADERS = List.of(HttpHeaders.ACCEPT, HttpHeaders.CONTENT_TYPE,
            "Idempotency-Key", "X-Tenant-ID", "Last-Event-ID");
    private static final int CHUNK = 4 * 1024;

    private final RestClient agent;
    private final HttpClient streams;
    private final ScheduledExecutorService watchdogs;
    private final Forwarder forwarder;
    private final Sessions sessions;
    private final String base;
    private final Duration idleTimeout;
    private final Duration totalTimeout;

    AgentProxyController(RestClient agentRestClient, HttpClient agentStreamHttpClient,
                         ScheduledExecutorService streamWatchdogs, Forwarder forwarder, Sessions sessions,
                         BffProperties properties) {
        this.agent = agentRestClient;
        this.streams = agentStreamHttpClient;
        this.watchdogs = streamWatchdogs;
        this.forwarder = forwarder;
        this.sessions = sessions;
        this.base = properties.agent().base();
        this.idleTimeout = properties.agent().streamIdleTimeout();
        this.totalTimeout = properties.agent().streamTimeout();
    }

    @RequestMapping("/bff/agent/**")
    ResponseEntity<byte[]> forward(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Forwarder.checkMethod(request);
        String target = Forwarder.target(request, PREFIX, "/", BASE);
        if (wantsEvents(request)) {
            stream(request, response, target);
            return null; // the answer has been written already
        }
        return forwarder.forward(request, agent, target, Forwarder.readBody(request), REQUEST_HEADERS);
    }

    private static boolean wantsEvents(HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return "GET".equals(request.getMethod()) && accept != null
                && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
    }

    /** Opens the upstream stream (one refresh and retry if the token is refused), then pumps it to the browser. */
    private void stream(HttpServletRequest request, HttpServletResponse response, String target) throws IOException {
        HttpResponse<InputStream> upstream = open(request, target, sessions.accessToken(request));
        if (upstream.statusCode() == 401) {
            upstream.body().close();
            upstream = open(request, target, sessions.refreshNow(request));
            if (upstream.statusCode() == 401) {
                upstream.body().close();
                throw BffException.sessionExpired();
            }
        }
        HttpResponse<InputStream> opened = upstream;
        HttpHeaders headers = Forwarder.responseHeaders(name -> opened.headers().firstValue(name).orElse(null));
        headers.forEach((name, values) -> response.setHeader(name, values.getFirst()));
        if (response.getContentType() == null) {
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        }
        // No proxy on the way may hold these bytes back either
        response.setHeader("X-Accel-Buffering", "no");
        response.setStatus(opened.statusCode());
        response.flushBuffer();
        pump(opened.body(), response.getOutputStream());
    }

    private HttpResponse<InputStream> open(HttpServletRequest request, String target, String token) {
        HttpHeaders headers = new HttpHeaders();
        Forwarder.requestHeaders(request, REQUEST_HEADERS, headers, token);
        HttpRequest.Builder up = HttpRequest.newBuilder(URI.create(base + target)).GET()
                // Time to the first byte only; the stream itself is governed by the watchdog below
                .timeout(Duration.ofSeconds(10));
        headers.forEach((name, values) -> up.header(name, values.getFirst()));
        try {
            return streams.send(up.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("platform-aiagent did not answer the stream: {}", e.getClass().getSimpleName());
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_UNAVAILABLE",
                    "The service is not available right now.");
        }
    }

    /** Upstream bytes to the browser, flushed as they arrive, until either end stops or a timeout bites. */
    private void pump(InputStream from, OutputStream to) {
        long[] lastByteAt = {System.nanoTime()};
        long endBy = System.nanoTime() + totalTimeout.toNanos();
        ScheduledFuture<?> watchdog = watchdogs.scheduleWithFixedDelay(() -> {
            long now = System.nanoTime();
            if (now - lastByteAt[0] > idleTimeout.toNanos() || now > endBy) {
                log.info("closing an idle or overlong agent stream");
                closeQuietly(from); // makes the read below fail, which ends the pump
            }
        }, 1, 1, TimeUnit.SECONDS);
        try (from) {
            byte[] buffer = new byte[CHUNK];
            int read;
            while ((read = from.read(buffer)) >= 0) {
                to.write(buffer, 0, read);
                to.flush();
                lastByteAt[0] = System.nanoTime();
            }
        } catch (IOException e) {
            // The browser left, the upstream ended, or the watchdog closed it. Closing `from` cancels the
            // upstream request; nothing is left running.
            log.debug("agent stream ended: {}", e.getClass().getSimpleName());
        } finally {
            watchdog.cancel(false);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // nothing left to do
        }
    }
}
