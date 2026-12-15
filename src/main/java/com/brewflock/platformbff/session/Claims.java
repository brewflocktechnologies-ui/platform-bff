package com.brewflock.platformbff.session;

import org.springframework.boot.json.JsonParserFactory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Reads the claims of an access token that Keycloak has just handed this service over its own authenticated
 * connection. It is not a validation: platform-core validates every token it receives, and this only decides what
 * the screens may show.
 */
final class Claims {

    private static final String ADMIN_ROLE = "platform-admin";

    static boolean platformAdmin(String accessToken) {
        try {
            String[] parts = accessToken.split("\\.");
            String json = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            Object access = JsonParserFactory.getJsonParser().parseMap(json).get("realm_access");
            return access instanceof Map<?, ?> map && map.get("roles") instanceof List<?> roles
                    && roles.contains(ADMIN_ROLE);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Claims() {
    }
}
