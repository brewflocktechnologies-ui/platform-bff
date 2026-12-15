package com.brewflock.platformbff.session;

import com.brewflock.platformbff.config.BffException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** platform-core's `/api/v1/me`: who this token belongs to. The first call also creates the platform user. */
@Component
class CoreClient {

    private static final Logger log = LoggerFactory.getLogger(CoreClient.class);

    private final RestClient core;

    CoreClient(RestClient coreRestClient) {
        this.core = coreRestClient;
    }

    SignedInUser me(String accessToken) {
        try {
            return core.get().uri("/api/v1/me").headers(h -> h.setBearerAuth(accessToken))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 403) {
                            throw new BffException(HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ACTIVE",
                                    "This account is not active.");
                        }
                        if (status != 200) {
                            log.warn("platform-core answered {} to /api/v1/me", status);
                            throw unavailable();
                        }
                        Map<String, Object> me = JsonParserFactory.getJsonParser()
                                .parseMap(new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
                        String email = (String) me.get("email");
                        String name = (String) me.get("displayName");
                        return new SignedInUser(String.valueOf(me.get("userId")),
                                name != null && !name.isBlank() ? name : email != null ? email : "Signed-in user",
                                email == null ? "" : email, Claims.platformAdmin(accessToken));
                    });
        } catch (RestClientException e) {
            log.warn("platform-core did not answer /api/v1/me: {}", e.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private static BffException unavailable() {
        return new BffException(HttpStatus.SERVICE_UNAVAILABLE, "SIGN_IN_UNAVAILABLE",
                "Sign-in is not available right now. Try again in a moment.");
    }
}
