package com.brewflock.platformbff.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/** The two services this one calls. Short timeouts: a slow upstream must not hold a request thread for long. */
@Configuration
class HttpClients {

    private static JdkClientHttpRequestFactory factory(Duration read) {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(read);
        return factory;
    }

    @Bean
    RestClient keycloakRestClient() {
        return RestClient.builder().requestFactory(factory(Duration.ofSeconds(10))).build();
    }

    /** platform-core answers in under a minute at worst (its own statement timeout). */
    @Bean
    RestClient coreRestClient(BffProperties properties) {
        return RestClient.builder().baseUrl(properties.core().base()).requestFactory(factory(Duration.ofSeconds(65)))
                .build();
    }
}
