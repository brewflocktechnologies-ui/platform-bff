package com.brewflock.platformbff.session;

import com.brewflock.platformbff.config.BffException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Who is signed in, signing in, and signing out. The only place a password arrives. */
@RestController
@RequestMapping("/bff")
class SessionController {

    private static final Logger log = LoggerFactory.getLogger(SessionController.class);

    record LoginRequest(@NotBlank @Size(max = 254) String username, @NotBlank @Size(max = 256) String password) {
        // A password must never reach a log through a request that is printed
        @Override
        public String toString() {
            return "LoginRequest[...]";
        }
    }

    record Anonymous(boolean authenticated) {
    }

    record SignedIn(boolean authenticated, SignedInUser user, boolean platformAdmin) {
        SignedIn(SignedInUser user) {
            this(true, user, user.platformAdmin());
        }
    }

    private final KeycloakClient keycloak;
    private final CoreClient core;
    private final Sessions sessions;

    SessionController(KeycloakClient keycloak, CoreClient core, Sessions sessions) {
        this.keycloak = keycloak;
        this.core = core;
        this.sessions = sessions;
    }

    /** Always 200, so the app can ask on every page load. Sets the CSRF cookie the writes need. */
    @GetMapping("/session")
    Object session(HttpServletRequest request) {
        return sessions.user(request).<Object>map(SignedIn::new).orElseGet(() -> new Anonymous(false));
    }

    @PostMapping("/login")
    SignedIn login(@Valid @RequestBody LoginRequest login, HttpServletRequest request) {
        TokenSet tokens = keycloak.login(login.username().strip(), login.password());
        SignedInUser user;
        try {
            user = core.me(tokens.accessToken());
        } catch (BffException e) {
            // Signed in at Keycloak but not usable here: do not leave that session behind
            keycloak.logout(tokens.refreshToken());
            throw e;
        }
        sessions.start(request, tokens, user);
        log.info("Signed in");
        return new SignedIn(user);
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest request) {
        sessions.end(request);
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }
}
