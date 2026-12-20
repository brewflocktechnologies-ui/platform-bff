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
import java.util.Locale;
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
 * answer is written into it token by token. Every GET is therefore opened without reading the body first, and
 * what the agent says it is deciding what happens next: an event stream is written to the browser and flushed as
 * the bytes arrive, anything else is read whole as before. The caller's `Accept` header does not come into it —
 * a client that sends none still gets its stream.
 *
 * <p>While a stream runs, writing blocks when the browser is slow, which stops the reading, which is the flow
 * control; when the browser goes away the write fails and the upstream stream is closed, which cancels the
 * upstream request. A watchdog closes it too when nothing has arrived for the idle timeout, or when the whole
 * stream has run past the total one.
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
        if (!"GET".equals(request.getMethod())) {
            return forwarder.forward(request, agent, target, Forwarder.readBody(request), REQUEST_HEADERS);
        }
        HttpResponse<InputStream> upstream = get(request, target);
        if (!isEventStream(upstream)) {
            return Forwarder.respond(upstream.statusCode(), header(upstream), readWhole(upstream.body()));
        }
        write(response, upstream);
        return null; // the answer has been written already
    }

    private static boolean isEventStream(HttpResponse<InputStream> upstream) {
        return upstream.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("").toLowerCase(Locale.ROOT)
                .startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
    }

    private static java.util.function.Function<String, String> header(HttpResponse<InputStream> upstream) {
        return name -> upstream.headers().firstValue(name).orElse(null);
    }

    /** The upstream answer's status and headers; a token the agent refuses is refreshed once and tried again. */
    private HttpResponse<InputStream> get(HttpServletRequest request, String target) throws IOException {
        HttpResponse<InputStream> upstream = open(request, target, sessions.accessToken(request));
        if (upstream.statusCode() == 401) {
            upstream.body().close();
            upstream = open(request, target, sessions.refreshNow(request));
            if (upstream.statusCode() == 401) {
                upstream.body().close();
                throw BffException.sessionExpired();
            }
        }
        return upstream;
    }

    private HttpResponse<InputStream> open(HttpServletRequest request, String target, String token) {
        HttpHeaders headers = new HttpHeaders();
        Forwarder.requestHeaders(request, REQUEST_HEADERS, headers, token);
        HttpRequest.Builder up = HttpRequest.newBuilder(URI.create(base + target)).GET()
                // Time to the first byte only; what follows is governed by the watchdog below
                .timeout(Duration.ofSeconds(10));
        headers.forEach((name, values) -> up.header(name, values.getFirst()));
        try {
            return streams.send(up.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("platform-aiagent did not answer: {}", e.getClass().getSimpleName());
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_UNAVAILABLE",
                    "The service is not available right now.");
        }
    }

    private void write(HttpServletResponse response, HttpResponse<InputStream> upstream) throws IOException {
        Forwarder.responseHeaders(header(upstream))
                .forEach((name, values) -> response.setHeader(name, values.getFirst()));
        // No proxy on the way may hold these bytes back either
        response.setHeader("X-Accel-Buffering", "no");
        response.setStatus(upstream.statusCode());
        response.flushBuffer();
        pump(upstream.body(), response.getOutputStream());
    }

    /** Upstream bytes to the browser, flushed as they arrive, until either end stops or a timeout bites. */
    private void pump(InputStream from, OutputStream to) {
        long[] lastByteAt = {System.nanoTime()};
        ScheduledFuture<?> watchdog = watchdog(from, lastByteAt, totalTimeout);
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

    /** An ordinary answer, with the idle timeout as its deadline so a silent agent cannot hold the thread. */
    private byte[] readWhole(InputStream from) {
        ScheduledFuture<?> watchdog = watchdog(from, new long[]{System.nanoTime()}, idleTimeout);
        try (from) {
            return from.readNBytes(Forwarder.MAX_RESPONSE + 1);
        } catch (IOException e) {
            log.warn("platform-aiagent stopped answering: {}", e.getClass().getSimpleName());
            throw new BffException(HttpStatus.BAD_GATEWAY, "UPSTREAM_UNAVAILABLE",
                    "The service is not available right now.");
        } finally {
            watchdog.cancel(false);
        }
    }

    /** Closes the upstream stream after `total` in all, or after the idle timeout with nothing arriving. */
    private ScheduledFuture<?> watchdog(InputStream from, long[] lastByteAt, Duration total) {
        long endBy = System.nanoTime() + total.toNanos();
        return watchdogs.scheduleWithFixedDelay(() -> {
            long now = System.nanoTime();
            if (now - lastByteAt[0] > idleTimeout.toNanos() || now > endBy) {
                log.info("closing an idle or overlong call to platform-aiagent");
                closeQuietly(from); // makes the read fail, which ends the call
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // nothing left to do
        }
    }
}
