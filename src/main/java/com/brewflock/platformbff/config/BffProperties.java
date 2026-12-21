package com.brewflock.platformbff.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/** Everything environment-specific, from the environment (see .env.example). The application fails to start without it. */
@Validated
@ConfigurationProperties(prefix = "app")
public record BffProperties(@Valid Keycloak keycloak, @Valid Core core, @Valid Agent agent,
                            List<String> allowedOrigins) {

    /** The realm URL is reached directly; the client is this service's own confidential one. */
    public record Keycloak(@NotBlank String realmUrl, @NotBlank String clientId, @NotBlank String clientSecret) {
        public String tokenUri() {
            return trimmed(realmUrl) + "/protocol/openid-connect/token";
        }

        public String logoutUri() {
            return trimmed(realmUrl) + "/protocol/openid-connect/logout";
        }
    }

    public record Core(@NotBlank String url) {
        public String base() {
            return trimmed(url);
        }
    }

    /**
     * platform-aiagent, reached directly on the Docker network. The two timeouts govern the event stream:
     * nothing for `streamIdleTimeout` ends it, and so does `streamTimeout` from its start.
     */
    public record Agent(@NotBlank String url, Duration streamIdleTimeout, Duration streamTimeout) {
        public String base() {
            return trimmed(url);
        }
    }

    private static String trimmed(String url) {
        return url.replaceAll("/+$", "");
    }
}
