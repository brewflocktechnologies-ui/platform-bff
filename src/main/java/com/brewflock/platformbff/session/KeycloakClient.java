package com.brewflock.platformbff.session;

import com.brewflock.platformbff.config.BffException;
import com.brewflock.platformbff.config.BffProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;

/** Keycloak's token endpoint, as this service's own confidential client. Passwords go only here, and only once. */
@Component
class KeycloakClient {

    private static final Logger log = LoggerFactory.getLogger(KeycloakClient.class);

    private final RestClient http;
    private final BffProperties.Keycloak keycloak;
    private final Clock clock;

    KeycloakClient(RestClient keycloakRestClient, BffProperties properties, Clock clock) {
        this.http = keycloakRestClient;
        this.keycloak = properties.keycloak();
        this.clock = clock;
    }

    /** Wrong credentials, a locked account and a disabled one all look the same to the caller. */
    TokenSet login(String username, String password) {
        MultiValueMap<String, String> form = client();
        form.add("grant_type", "password");
        form.add("username", username);
        form.add("password", password);
        form.add("scope", "openid");
        Reply reply = post(keycloak.tokenUri(), form);
        if (reply.status() == 200) {
            return tokens(reply.body());
        }
        // Only invalid_grant is about the person; a refused client or request is this service's own fault
        if (invalidGrant(reply)) {
            throw new BffException(HttpStatus.UNAUTHORIZED, "LOGIN_FAILED", "Wrong e-mail or password.");
        }
        throw unavailable(reply.status());
    }

    /** A refresh token that is no longer good ends the session; Keycloak being down does not. */
    TokenSet refresh(String refreshToken) {
        MultiValueMap<String, String> form = client();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", refreshToken);
        Reply reply = post(keycloak.tokenUri(), form);
        if (reply.status() == 200) {
            return tokens(reply.body());
        }
        if (invalidGrant(reply)) {
            throw BffException.sessionExpired();
        }
        throw unavailable(reply.status());
    }

    /** Ends the Keycloak session of this sign-in. Best effort: the service's own session is ended regardless. */
    void logout(String refreshToken) {
        MultiValueMap<String, String> form = client();
        form.add("refresh_token", refreshToken);
        try {
            post(keycloak.logoutUri(), form);
        } catch (BffException e) {
            log.warn("Keycloak logout failed: {}", e.code());
        }
    }

    private MultiValueMap<String, String> client() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", keycloak.clientId());
        form.add("client_secret", keycloak.clientSecret());
        return form;
    }

    private record Reply(int status, String body) {
    }

    private Reply post(String uri, MultiValueMap<String, String> form) {
        try {
            return http.post().uri(uri).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                    .exchange((request, response) -> new Reply(response.getStatusCode().value(),
                            new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8)));
        } catch (RestClientException e) {
            throw unavailable(-1);
        }
    }

    private static boolean invalidGrant(Reply reply) {
        if (reply.status() < 400 || reply.status() >= 500) {
            return false;
        }
        try {
            return "invalid_grant".equals(JsonParserFactory.getJsonParser().parseMap(reply.body()).get("error"));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private TokenSet tokens(String body) {
        try {
            Map<String, Object> json = JsonParserFactory.getJsonParser().parseMap(body);
            Instant now = clock.instant();
            long refreshLifetime = number(json.get("refresh_expires_in"));
            return new TokenSet((String) json.get("access_token"), (String) json.get("refresh_token"),
                    now.plusSeconds(number(json.get("expires_in"))),
                    refreshLifetime > 0 ? now.plusSeconds(refreshLifetime) : null);
        } catch (RuntimeException e) {
            throw unavailable(-2);
        }
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0;
    }

    private static BffException unavailable(int status) {
        log.warn("Keycloak did not answer as expected (status {})", status);
        return new BffException(HttpStatus.SERVICE_UNAVAILABLE, "SIGN_IN_UNAVAILABLE",
                "Sign-in is not available right now. Try again in a moment.");
    }
}
