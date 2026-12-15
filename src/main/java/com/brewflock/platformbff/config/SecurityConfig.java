package com.brewflock.platformbff.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;

/**
 * This service decides who is signed in itself (the session holds the tokens), so Spring Security only has three
 * jobs here: CSRF protection with a cookie the page can read and a header it must send back, the Origin check, and
 * strict response headers. Nothing is authenticated by Spring Security, and no page is served.
 */
@Configuration
class SecurityConfig {

    @Bean
    SecurityFilterChain chain(HttpSecurity http, BffProperties properties,
                              @Value("${server.servlet.session.cookie.secure:false}") boolean secure) throws Exception {
        CookieCsrfTokenRepository csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookieCustomizer(cookie -> cookie.sameSite("Strict").secure(secure));
        http
                .csrf(c -> {
                    c.spa();
                    c.csrfTokenRepository(csrf);
                })
                .addFilterBefore(new OriginFilter(properties.allowedOrigins()), CsrfFilter.class)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .exceptionHandling(e -> e.accessDeniedHandler((request, response, denied) -> Problems.write(response,
                        HttpStatus.FORBIDDEN, "Forbidden", "The request could not be verified. Reload and try again.",
                        "CSRF_INVALID")))
                .headers(h -> h
                        .contentSecurityPolicy(c -> c.policyDirectives("default-src 'none'; frame-ancestors 'none'"))
                        .cacheControl(Customizer.withDefaults())
                        .referrerPolicy(r -> r.policy(
                                org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)));
        return http.build();
    }
}
