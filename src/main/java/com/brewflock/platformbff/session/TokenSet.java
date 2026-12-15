package com.brewflock.platformbff.session;

import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;

/** What Keycloak issued for one sign-in. Kept in the session in Valkey; never sent to the browser. */
record TokenSet(String accessToken, String refreshToken, Instant accessExpiresAt, Instant refreshExpiresAt)
        implements Serializable {

    private static final Duration SKEW = Duration.ofSeconds(20);

    /** True when the access token is gone or about to be, so a call made now could arrive expired. */
    boolean accessExpired(Instant now) {
        return !now.isBefore(accessExpiresAt.minus(SKEW));
    }

    boolean refreshExpired(Instant now) {
        return refreshExpiresAt != null && !now.isBefore(refreshExpiresAt);
    }
}
