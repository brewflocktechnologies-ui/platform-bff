package com.brewflock.platformbff;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.io.OutputStream;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/** A tiny HTTP server for the tests: records what it was sent and answers with what the test says. */
final class FakeServer implements AutoCloseable {

    record Seen(String method, String uri, String authorization, String contentType, String idempotencyKey,
                String tenant, String cookie, String body) {
    }

    /** `stream` instead of `body` answers chunked: the test writes and flushes what it likes, when it likes. */
    record Answer(int status, String contentType, String body, Consumer<OutputStream> stream) {
        Answer(int status, String contentType, String body) {
            this(status, contentType, body, null);
        }

        static Answer json(int status, String body) {
            return new Answer(status, "application/json", body);
        }

        static Answer streamed(String contentType, Consumer<OutputStream> stream) {
            return new Answer(200, contentType, "", stream);
        }
    }

    final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    volatile Function<Seen, Answer> handler = s -> Answer.json(404, "{}");

    FakeServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    List<Seen> seenOn(String uriPart) {
        return new ArrayList<>(seen.stream().filter(s -> s.uri().contains(uriPart)).toList());
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        var h = exchange.getRequestHeaders();
        Seen request = new Seen(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                h.getFirst("Authorization"), h.getFirst("Content-Type"), h.getFirst("Idempotency-Key"),
                h.getFirst("X-Tenant-ID"), h.getFirst("Cookie"), body);
        seen.add(request);
        Answer answer = handler.apply(request);
        if (answer.stream() != null) {
            exchange.getResponseHeaders().set("Content-Type", answer.contentType());
            exchange.sendResponseHeaders(answer.status(), 0); // 0: chunked, as long as the test keeps writing
            try (OutputStream out = exchange.getResponseBody()) {
                answer.stream().accept(out);
            } catch (IOException ending) {
                // the reader went away; the test asserts on that
            }
            exchange.close();
            return;
        }
        byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", answer.contentType());
        exchange.getResponseHeaders().set("Set-Cookie", "upstream=secret");
        exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
