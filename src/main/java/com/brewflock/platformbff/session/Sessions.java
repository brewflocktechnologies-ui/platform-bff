package com.brewflock.platformbff.session;

import com.brewflock.platformbff.config.BffException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Optional;

/**
 * The server-side session: who is signed in and the tokens behind them, in Valkey. The browser only holds the
 * session cookie. A person's tokens are refreshed here, so the page never sees one.
 */
@Component
public class Sessions {

    private static final String TOKENS = "bff.tokens";
    private static final String USER = "bff.user";

    private final KeycloakClient keycloak;
    private final Clock clock;

    Sessions(KeycloakClient keycloak, Clock clock) {
        this.keycloak = keycloak;
        this.clock = clock;
    }

    /** A new session id for every sign-in, so one planted before the sign-in is worthless afterwards. */
    void start(HttpServletRequest request, TokenSet tokens, SignedInUser user) {
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setAttribute(TOKENS, tokens);
        session.setAttribute(USER, user);
    }

    Optional<SignedInUser> user(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session != null && session.getAttribute(USER) instanceof SignedInUser user && tokens(session) != null
                ? Optional.of(user) : Optional.empty();
    }

    /** An access token good for the next call, refreshed first when it is about to expire. */
    public String accessToken(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        TokenSet tokens = session == null ? null : tokens(session);
        if (tokens == null) {
            throw BffException.sessionExpired();
        }
        if (!tokens.accessExpired(clock.instant())) {
            return tokens.accessToken();
        }
        return refresh(session, tokens);
    }

    /** For a token platform-core refused although it looked good: one refresh, then the caller retries once. */
    public String refreshNow(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        TokenSet tokens = session == null ? null : tokens(session);
        if (tokens == null) {
            throw BffException.sessionExpired();
        }
        return refresh(session, tokens);
    }

    private String refresh(HttpSession session, TokenSet tokens) {
        if (tokens.refreshToken() == null || tokens.refreshExpired(clock.instant())) {
            session.invalidate();
            throw BffException.sessionExpired();
        }
        try {
            TokenSet fresh = keycloak.refresh(tokens.refreshToken());
            session.setAttribute(TOKENS, fresh);
            return fresh.accessToken();
        } catch (BffException e) {
            if (isExpired(e)) {
                session.invalidate();
            }
            throw e;
        }
    }

    private static boolean isExpired(BffException e) {
        return com.brewflock.platformbff.config.Problems.SESSION_EXPIRED.equals(e.code());
    }

    /** Ends this sign-in here and at Keycloak. Safe to call without a session. */
    void end(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return;
        }
        TokenSet tokens = tokens(session);
        session.invalidate();
        if (tokens != null && tokens.refreshToken() != null) {
            keycloak.logout(tokens.refreshToken());
        }
    }

    private static TokenSet tokens(HttpSession session) {
        return session.getAttribute(TOKENS) instanceof TokenSet tokens ? tokens : null;
    }
}
