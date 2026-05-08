package com.example.resilience.config;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * WebClient used for async / reactive calls to the downstream service.
 *
 * Timeouts are configured here at the HTTP-transport level.  Resilience4j
 * time-limiters (if used) operate one level higher: they race against the
 * Mono/Flux publisher and cancel if the configured duration elapses.
 *
 * Production best practice: always set connect + read timeouts.  Without
 * them a slow downstream can exhaust the thread pool silently.
 */
@Configuration
public class WebClientConfig {

    @Value("${clients.product-service.url:http://localhost:9090}")
    private String productServiceBaseUrl;

    @Bean
    public WebClient productServiceWebClient() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2_000)   // connection timeout
                .responseTimeout(Duration.ofSeconds(5))                  // overall response timeout
                .doOnConnected(conn -> conn
                        .addHandlerLast(new ReadTimeoutHandler(5, TimeUnit.SECONDS))
                        .addHandlerLast(new WriteTimeoutHandler(2, TimeUnit.SECONDS))
                );

        return WebClient.builder()
                .baseUrl(productServiceBaseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader("X-Source", "resilience4j-demo")
                .build();
    }
}
