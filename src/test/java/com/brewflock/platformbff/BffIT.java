package com.brewflock.platformbff;

import com.brewflock.platformbff.FakeServer.Answer;
import com.brewflock.platformbff.FakeServer.Seen;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The BFF over real HTTP with a real Valkey; Keycloak and platform-core are fakes the test controls. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BffIT {

    private static final String ORIGIN = "http://agentweb.test";
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(DockerImageName.parse("valkey/valkey:9.2.2-alpine"))
            .withExposedPorts(6379);
    private static FakeServer keycloak;
    private static FakeServer core;
    private static FakeServer agent;

    @LocalServerPort
    private int port;

    private final AtomicInteger issued = new AtomicInteger();
    private CookieManager cookies;
    private HttpClient http;

    @BeforeAll
    static void start() throws IOException {
        VALKEY.start();
        keycloak = new FakeServer();
        core = new FakeServer();
        agent = new FakeServer();
    }

    @AfterAll
    static void stop() {
        keycloak.close();
        core.close();
        agent.close();
        VALKEY.stop();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        if (!VALKEY.isRunning()) {
            VALKEY.start();
        }
        if (keycloak == null) {
            keycloak = new FakeServer();
            core = new FakeServer();
            agent = new FakeServer();
        }
        registry.add("app.keycloak.realm-url", () -> keycloak.url() + "/realms/test");
        registry.add("app.keycloak.client-id", () -> "platform-bff");
        registry.add("app.keycloak.client-secret", () -> "test-secret");
        registry.add("app.core.url", core::url);
        registry.add("app.agent.url", agent::url);
        registry.add("app.agent.stream-idle-timeout", () -> "3s");
        registry.add("app.agent.stream-timeout", () -> "30s");
        registry.add("app.allowed-origins", () -> ORIGIN);
        registry.add("spring.data.redis.host", VALKEY::getHost);
        registry.add("spring.data.redis.port", () -> VALKEY.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "");
    }

    @BeforeEach
    void fresh() {
        keycloak.seen.clear();
        core.seen.clear();
        agent.seen.clear();
        issued.set(0);
        cookies = new CookieManager();
        http = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();
        keycloak.handler = this::keycloakAnswer;
        core.handler = this::coreAnswer;
        agent.handler = s -> Answer.json(200, "[]");
    }

    // ---- fakes ----

    private static String jwt(String role) {
        String payload = "{\"realm_access\":{\"roles\":[\"" + role + "\"]}}";
        return "h." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".s";
    }

    private Answer keycloakAnswer(Seen request) {
        if (request.uri().endsWith("/logout")) {
            return new Answer(204, "application/json", "");
        }
        String form = request.body();
        if (form.contains("grant_type=password")) {
            if (form.contains("password=wrong")) {
                return Answer.json(401, "{\"error\":\"invalid_grant\"}");
            }
            String role = form.contains("username=admin") ? "platform-admin" : "user";
            return Answer.json(200, token(role, 300, 1800));
        }
        if (form.contains("grant_type=refresh_token")) {
            if (form.contains("refresh_token=revoked")) {
                return Answer.json(400, "{\"error\":\"invalid_grant\"}");
            }
            return Answer.json(200, token("platform-admin", 300, 1800));
        }
        return Answer.json(400, "{\"error\":\"unsupported_grant_type\"}");
    }

    private String token(String role, int expiresIn, int refreshExpiresIn) {
        int n = issued.incrementAndGet();
        return "{\"access_token\":\"" + jwt(role).replace(".s", ".sig" + n) + "\",\"refresh_token\":\"refresh-" + n
                + "\",\"expires_in\":" + expiresIn + ",\"refresh_expires_in\":" + refreshExpiresIn + "}";
    }

    private Answer coreAnswer(Seen request) {
        if (request.uri().equals("/api/v1/me")) {
            return Answer.json(200, "{\"userId\":\"11111111-1111-4111-8111-111111111111\",\"displayName\":\"Pat Admin\","
                    + "\"email\":\"pat@example.test\",\"status\":\"ACTIVE\"}");
        }
        return Answer.json(200, "{\"items\":[],\"page\":0,\"size\":20,\"total\":0}");
    }

    // ---- client helpers ----

    private record Reply(int status, String body, HttpResponse<String> raw) {
        @SuppressWarnings("unchecked")
        Map<String, Object> json() {
            return JsonParserFactory.getJsonParser().parseMap(body);
        }

        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }
    }

    private String csrf() {
        return cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElse(null);
    }

    private Reply send(String method, String path, String body, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body(), response);
    }

    private Reply get(String path) throws Exception {
        return send("GET", path, null, Map.of());
    }

    /** A write as the web app makes it: with the CSRF header, from its origin. */
    private Reply write(String method, String path, String body, Map<String, String> extra) throws Exception {
        if (csrf() == null) {
            get("/bff/session");
        }
        var headers = new java.util.HashMap<>(Map.of("X-XSRF-TOKEN", csrf(), "Origin", ORIGIN, "Content-Type", "application/json"));
        headers.putAll(extra);
        return send(method, path, body, headers);
    }

    private Reply login(String user, String password) throws Exception {
        return write("POST", "/bff/login", "{\"username\":\"" + user + "\",\"password\":\"" + password + "\"}", Map.of());
    }

    // ---- tests ----

    @Test
    void anAnonymousSessionAnswers200AndHandsOutTheCsrfCookie() throws Exception {
        Reply reply = get("/bff/session");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.json()).containsEntry("authenticated", false);
        assertThat(csrf()).isNotBlank();
        assertThat(reply.raw().headers().allValues("Set-Cookie")).anyMatch(c -> c.startsWith("XSRF-TOKEN=") && c.contains("SameSite=Strict"))
                .noneMatch(c -> c.startsWith("XSRF-TOKEN=") && c.contains("HttpOnly"));
    }

    @Test
    void signingInGivesAnHttpOnlySessionCookieAndNeverATokenInTheBody() throws Exception {
        Reply reply = login("admin@example.test", "right");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.json()).containsEntry("authenticated", true).containsEntry("platformAdmin", true);
        assertThat(reply.body()).contains("Pat Admin").doesNotContain("access_token").doesNotContain(".sig").doesNotContain("refresh");
        String session = reply.raw().headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("BFFSESSION=")).findFirst().orElseThrow();
        assertThat(session).contains("HttpOnly").contains("SameSite=Strict").contains("Path=/bff");
        // Keycloak got the client's own credentials and the person's, once
        Seen asked = keycloak.seenOn("/token").getFirst();
        assertThat(asked.body()).contains("client_id=platform-bff").contains("client_secret=test-secret").contains("grant_type=password");
        // The session now answers for the person
        assertThat(get("/bff/session").json()).containsEntry("authenticated", true);
    }

    @Test
    void anOrdinaryUserIsNotAPlatformAdmin() throws Exception {
        assertThat(login("someone@example.test", "right").json()).containsEntry("platformAdmin", false);
    }

    @Test
    void wrongCredentialsAreRefusedWithoutSayingWhy() throws Exception {
        Reply reply = login("admin@example.test", "wrong");

        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.header("Content-Type")).contains("application/problem+json");
        assertThat(reply.json()).containsEntry("code", "LOGIN_FAILED").containsEntry("detail", "Wrong e-mail or password.");
        assertThat(get("/bff/session").json()).containsEntry("authenticated", false);
    }

    @Test
    void aWriteWithoutTheCsrfHeaderOrFromAnotherSiteIsRefused() throws Exception {
        get("/bff/session");
        String body = "{\"username\":\"a\",\"password\":\"b\"}";

        assertThat(send("POST", "/bff/login", body, Map.of("Content-Type", "application/json", "Origin", ORIGIN)).status()).isEqualTo(403);
        assertThat(send("POST", "/bff/login", body, Map.of("Content-Type", "application/json", "Origin", ORIGIN, "X-XSRF-TOKEN", "forged")).status()).isEqualTo(403);
        Reply foreign = send("POST", "/bff/login", body, Map.of("Content-Type", "application/json", "Origin", "http://evil.test", "X-XSRF-TOKEN", csrf()));
        assertThat(foreign.status()).isEqualTo(403);
        assertThat(foreign.json()).containsEntry("code", "ORIGIN_NOT_ALLOWED");
        assertThat(keycloak.seen).isEmpty();
    }

    @Test
    void aMalformedLoginIsA400() throws Exception {
        assertThat(write("POST", "/bff/login", "{\"username\":\"\",\"password\":\"x\"}", Map.of()).status()).isEqualTo(400);
        assertThat(write("POST", "/bff/login", "not json", Map.of()).status()).isEqualTo(400);
        assertThat(keycloak.seen).isEmpty();
    }

    @Test
    void theProxyCallsCoreWithTheBearerTokenAndOnlyTheAllowedHeaders() throws Exception {
        login("admin@example.test", "right");
        core.seen.clear();

        Reply reply = write("POST", "/bff/api/v1/tenants?x=1", "{\"name\":\"Acme\"}",
                Map.of("Idempotency-Key", "key-12345678", "X-Tenant-ID", "t-1", "Authorization", "Bearer forged", "X-Evil", "1"));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.header("Cache-Control")).isEqualTo("no-store");
        assertThat(reply.raw().headers().allValues("Set-Cookie")).noneMatch(c -> c.contains("upstream"));
        Seen forwarded = core.seen.getFirst();
        assertThat(forwarded.method()).isEqualTo("POST");
        assertThat(forwarded.uri()).isEqualTo("/api/v1/tenants?x=1");
        assertThat(forwarded.authorization()).startsWith("Bearer h.").doesNotContain("forged");
        assertThat(forwarded.idempotencyKey()).isEqualTo("key-12345678");
        assertThat(forwarded.tenant()).isEqualTo("t-1");
        assertThat(forwarded.cookie()).isNull();
        assertThat(forwarded.body()).isEqualTo("{\"name\":\"Acme\"}");
    }

    @Test
    void theProxyPassesCoresRefusalsOnAsTheyAre() throws Exception {
        login("admin@example.test", "right");
        core.handler = s -> new Answer(409, "application/problem+json", "{\"title\":\"Conflict\",\"detail\":\"The tenant key is taken\"}");

        Reply reply = write("POST", "/bff/api/v1/tenants", "{}", Map.of());

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.header("Content-Type")).contains("application/problem+json");
        assertThat(reply.body()).contains("The tenant key is taken");
    }

    @Test
    void withoutASessionTheProxyAnswers401SessionExpiredAndCallsNothing() throws Exception {
        Reply reply = get("/bff/api/v1/tenants");

        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.json()).containsEntry("code", "SESSION_EXPIRED");
        assertThat(core.seen).isEmpty();
    }

    @Test
    void theProxyReachesOnlyTheVersionedApiAndNeverClimbsOut() throws Exception {
        login("admin@example.test", "right");
        core.seen.clear();
        for (String path : List.of("/bff/api/actuator/env", "/bff/api/v1/../../actuator", "/bff/api/v1/%2e%2e/x", "/bff/api/v1//x",
                "/bff/api/v1/a%2Fb", "/bff/api/v2/x", "/bff/api/v1;x=1/y")) {
            assertThat(get(path).status()).as(path).isIn(400, 404);
        }
        assertThat(core.seen).isEmpty();
        assertThat(send("TRACE", "/bff/api/v1/tenants", null, Map.of()).status()).isNotEqualTo(200);
    }

    @Test
    void anOversizedRequestIsRefusedBeforeItReachesCore() throws Exception {
        login("admin@example.test", "right");
        core.seen.clear();

        assertThat(write("POST", "/bff/api/v1/tenants", "x".repeat(70_000), Map.of()).status()).isEqualTo(413);
        assertThat(core.seen).isEmpty();
    }

    @Test
    void aTokenCoreRefusesIsRefreshedOnceAndTheCallRepeated() throws Exception {
        login("admin@example.test", "right");
        core.seen.clear();
        keycloak.seen.clear();
        AtomicInteger calls = new AtomicInteger();
        core.handler = s -> calls.incrementAndGet() == 1 ? Answer.json(401, "{}") : Answer.json(200, "{\"items\":[]}");

        Reply reply = get("/bff/api/v1/tenants");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(keycloak.seenOn("/token")).hasSize(1);
        assertThat(keycloak.seenOn("/token").getFirst().body()).contains("grant_type=refresh_token").contains("refresh_token=refresh-1");
        assertThat(core.seen).hasSize(2);
        assertThat(core.seen.get(0).authorization()).isNotEqualTo(core.seen.get(1).authorization());
    }

    @Test
    void whenTheRefreshTokenIsRevokedTheSessionEnds() throws Exception {
        keycloak.handler = s -> {
            String form = s.body();
            if (form.contains("grant_type=password")) {
                return Answer.json(200, "{\"access_token\":\"" + jwt("user") + "\",\"refresh_token\":\"revoked\",\"expires_in\":300,\"refresh_expires_in\":1800}");
            }
            return keycloakAnswer(s);
        };
        login("someone@example.test", "right");
        core.handler = s -> s.uri().equals("/api/v1/me") ? coreAnswer(s) : Answer.json(401, "{}");

        Reply reply = get("/bff/api/v1/tenants");

        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.json()).containsEntry("code", "SESSION_EXPIRED");
        assertThat(get("/bff/session").json()).containsEntry("authenticated", false);
    }

    @Test
    void anAccessTokenAboutToExpireIsRefreshedBeforeTheCall() throws Exception {
        keycloak.handler = s -> s.body().contains("grant_type=password")
                ? Answer.json(200, token("platform-admin", 5, 1800)) : keycloakAnswer(s);
        login("admin@example.test", "right");
        core.seen.clear();

        assertThat(get("/bff/api/v1/tenants").status()).isEqualTo(200);

        assertThat(keycloak.seenOn("/token").stream().filter(s -> s.body().contains("refresh_token"))).hasSize(1);
        assertThat(core.seen).hasSize(1);
    }

    @Test
    void signingOutEndsTheSessionHereAndAtKeycloak() throws Exception {
        login("admin@example.test", "right");

        assertThat(write("POST", "/bff/logout", null, Map.of()).status()).isEqualTo(204);

        assertThat(keycloak.seenOn("/logout")).hasSize(1);
        assertThat(keycloak.seenOn("/logout").getFirst().body()).contains("refresh_token=refresh-1").contains("client_secret=test-secret");
        assertThat(get("/bff/session").json()).containsEntry("authenticated", false);
        assertThat(get("/bff/api/v1/tenants").status()).isEqualTo(401);
        // Again, with no session: still fine
        assertThat(write("POST", "/bff/logout", null, Map.of()).status()).isEqualTo(204);
    }

    @Test
    void everySignInGetsANewSessionId() throws Exception {
        get("/bff/session");
        login("admin@example.test", "right");
        String first = cookieValue("BFFSESSION");
        write("POST", "/bff/logout", null, Map.of());
        login("admin@example.test", "right");

        assertThat(cookieValue("BFFSESSION")).isNotBlank().isNotEqualTo(first);
    }

    @Test
    void anAccountCoreRefusesIsNotLeftSignedIn() throws Exception {
        core.handler = s -> Answer.json(403, "{}");

        Reply reply = login("admin@example.test", "right");

        assertThat(reply.status()).isEqualTo(403);
        assertThat(reply.json()).containsEntry("code", "ACCOUNT_NOT_ACTIVE");
        assertThat(keycloak.seenOn("/logout")).hasSize(1);
        assertThat(get("/bff/session").json()).containsEntry("authenticated", false);
    }

    @Test
    void keycloakBeingDownIsA503NotAnInvalidPassword() throws Exception {
        keycloak.handler = s -> Answer.json(500, "{}");

        Reply reply = login("admin@example.test", "right");

        assertThat(reply.status()).isEqualTo(503);
        assertThat(reply.json()).containsEntry("code", "SIGN_IN_UNAVAILABLE");
    }

    @Test
    void aRefusedClientIsAnOutageNotAWrongPassword() throws Exception {
        keycloak.handler = s -> Answer.json(401, "{\"error\":\"unauthorized_client\"}");

        Reply reply = login("admin@example.test", "right");

        assertThat(reply.status()).isEqualTo(503);
        assertThat(reply.json()).containsEntry("code", "SIGN_IN_UNAVAILABLE");
    }

    @Test
    void healthIsOpenAndSaysNothingElse() throws Exception {
        Reply reply = get("/actuator/health");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(get("/actuator/env").status()).isEqualTo(404);
    }

    // ---- the AI agent (PRODUCTOPS-52) ----

    @Test
    void theAgentProxyCallsTheAgentsApiWithTheBearerTokenAndOnlyTheAllowedHeaders() throws Exception {
        login("admin@example.test", "right");
        agent.seen.clear();
        core.seen.clear();

        Reply reply = write("POST", "/bff/agent/conversations?x=1", "{\"title\":\"Hi\"}",
                Map.of("X-Tenant-ID", "t-1", "Idempotency-Key", "key-12345678", "Authorization", "Bearer forged",
                        "X-Evil", "1"));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.header("Cache-Control")).isEqualTo("no-store");
        assertThat(reply.raw().headers().allValues("Set-Cookie")).noneMatch(c -> c.contains("upstream"));
        Seen forwarded = agent.seen.getFirst();
        assertThat(forwarded.method()).isEqualTo("POST");
        assertThat(forwarded.uri()).isEqualTo("/api/v1/conversations?x=1");
        assertThat(forwarded.authorization()).startsWith("Bearer h.").doesNotContain("forged");
        assertThat(forwarded.tenant()).isEqualTo("t-1");
        assertThat(forwarded.idempotencyKey()).isEqualTo("key-12345678");
        assertThat(forwarded.cookie()).isNull();
        assertThat(forwarded.body()).isEqualTo("{\"title\":\"Hi\"}");
        assertThat(core.seen).isEmpty();
    }

    @Test
    void theAgentProxyReachesOnlyTheAgentsApiAndNeverClimbsOut() throws Exception {
        login("admin@example.test", "right");
        agent.seen.clear();
        for (String path : List.of("/bff/agent", "/bff/agent/../actuator", "/bff/agent/%2e%2e/x", "/bff/agent//x",
                "/bff/agent/a%2Fb", "/bff/agent/x;y=1")) {
            assertThat(get(path).status()).as(path).isIn(400, 404);
        }
        assertThat(agent.seen).isEmpty();
        assertThat(send("TRACE", "/bff/agent/conversations", null, Map.of()).status()).isNotEqualTo(200);
    }

    @Test
    void withoutASessionTheAgentProxyAnswers401SessionExpiredAndCallsNothing() throws Exception {
        Reply reply = get("/bff/agent/conversations");

        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.json()).containsEntry("code", "SESSION_EXPIRED");
        assertThat(agent.seen).isEmpty();
    }

    @Test
    void anOversizedAgentRequestIsRefusedBeforeItReachesTheAgent() throws Exception {
        login("admin@example.test", "right");
        agent.seen.clear();

        assertThat(write("POST", "/bff/agent/conversations", "x".repeat(70_000), Map.of()).status()).isEqualTo(413);
        assertThat(agent.seen).isEmpty();
    }

    @Test
    void anEventStreamReachesTheBrowserInPiecesWhileItIsStillBeingWritten() throws Exception {
        login("admin@example.test", "right");
        agent.handler = s -> Answer.streamed("text/event-stream", out -> writeDeltas(out, 5, 150));

        long started = System.nanoTime();
        HttpResponse<InputStream> response = openStream("/bff/agent/conversations/c-1/events");
        List<Long> arrivedAfter = new java.util.ArrayList<>();
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data:")) {
                    arrivedAfter.add((System.nanoTime() - started) / 1_000_000);
                }
            }
        }

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).contains("text/event-stream");
        assertThat(response.headers().firstValue("Content-Length")).isEmpty(); // chunked, not buffered
        assertThat(arrivedAfter).hasSize(5);
        // The first delta is in the browser's hands long before the last one is written
        assertThat(arrivedAfter.getFirst()).isLessThan(arrivedAfter.getLast() / 2);
        assertThat(arrivedAfter.getLast() - arrivedAfter.getFirst()).isGreaterThan(400L);
        assertThat(agent.seen.getLast().uri()).isEqualTo("/api/v1/conversations/c-1/events");
        assertThat(agent.seen.getLast().authorization()).startsWith("Bearer h.");
    }

    @Test
    void whatTheAgentSaysItIsDecidesTheStreaming_notWhatTheCallerAsksedFor() throws Exception {
        login("admin@example.test", "right");
        agent.handler = s -> Answer.streamed("text/event-stream", out -> writeDeltas(out, 4, 150));

        long started = System.nanoTime();
        // No Accept header at all: the console's own checker sends none, and a stream must still stream
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/bff/agent/conversations/c-2/events"))
                .GET().build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        long firstByteAfter;
        try (InputStream body = response.body()) {
            assertThat(body.read()).isNotEqualTo(-1);
            firstByteAfter = (System.nanoTime() - started) / 1_000_000;
            body.readAllBytes();
        }
        long allAfter = (System.nanoTime() - started) / 1_000_000;

        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).contains("text/event-stream");
        assertThat(response.headers().firstValue("Content-Length")).isEmpty();
        assertThat(firstByteAfter).isLessThan(allAfter / 2);
        assertThat(allAfter).isGreaterThan(400L);
    }

    @Test
    void whenTheBrowserLeavesMidStreamTheUpstreamRequestIsCancelled() throws Exception {
        login("admin@example.test", "right");
        java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        agent.handler = s -> Answer.streamed("text/event-stream", out -> {
            try {
                for (int i = 0; i < 400; i++) {
                    out.write(("event: message.delta\ndata: {\"n\":" + i + "}\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(25);
                }
            } catch (IOException gone) {
                cancelled.countDown(); // the proxy closed the upstream stream when the browser left
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        HttpResponse<InputStream> response = openStream("/bff/agent/conversations/c-1/events");
        InputStream body = response.body();
        assertThat(body.read()).isNotEqualTo(-1); // the stream is running
        body.close();                             // the browser goes away

        assertThat(cancelled.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aStreamThatFallsSilentIsEndedByTheIdleTimeout() throws Exception {
        login("admin@example.test", "right");
        agent.handler = s -> Answer.streamed("text/event-stream", out -> {
            try {
                out.write("event: message.delta\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(30_000); // silence, far past the 3s idle timeout the test configured
            } catch (IOException | InterruptedException ending) {
                Thread.currentThread().interrupt();
            }
        });

        long started = System.currentTimeMillis();
        HttpResponse<InputStream> response = openStream("/bff/agent/conversations/c-1/events");
        try (InputStream body = response.body()) {
            body.readAllBytes(); // ends when the proxy closes the stream
        }
        long took = System.currentTimeMillis() - started;

        assertThat(took).isGreaterThan(2_500L).isLessThan(15_000L);
    }

    /** `count` server-sent events, `gapMillis` apart, as the agent writes an answer token by token. */
    private static void writeDeltas(java.io.OutputStream out, int count, long gapMillis) {
        try {
            for (int i = 0; i < count; i++) {
                out.write(("event: message.delta\ndata: {\"text\":\"token-" + i + "\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(gapMillis);
            }
        } catch (IOException | InterruptedException ending) {
            Thread.currentThread().interrupt();
        }
    }

    private HttpResponse<InputStream> openStream(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Accept", "text/event-stream").GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private String cookieValue(String name) {
        return cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals(name)).map(HttpCookie::getValue)
                .findFirst().orElse(null);
    }
}
