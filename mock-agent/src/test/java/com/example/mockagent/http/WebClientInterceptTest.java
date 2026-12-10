package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeFunctions;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WebClientInterceptTest {

    private HttpTestSupport env;
    private WebClient client;

    @BeforeEach
    void setUp() throws Exception {
        env = new HttpTestSupport();
        HttpForwarder.configure(env.config("dev"));
        ExchangeFunction delegate = ExchangeFunctions.create(new ReactorClientHttpConnector());
        ExchangeFunction intercepted = request -> {
            try {
                @SuppressWarnings("unchecked")
                Mono<ClientResponse> result = (Mono<ClientResponse>) WebClientInterceptor.exchange(
                        null, new Object[]{request}, () -> delegate.exchange(request));
                return result;
            } catch (Exception e) {
                return Mono.error(e);
            }
        };
        client = WebClient.builder().exchangeFunction(intercepted).build();
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void hitIsRewrittenAndMissPassesThrough() {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        assertThat(client.get().uri(env.downstreamUrl() + "/api/users/1")
                .retrieve().bodyToMono(String.class).block())
                .isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();

        assertThat(client.get().uri(env.downstreamUrl() + "/api/orders/2")
                .retrieve().bodyToMono(String.class).block())
                .isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void asynchronousSubscriptionStillUsesTheMock() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/async", "GET")));

        String body = client.get().uri(env.downstreamUrl() + "/api/async")
                .retrieve().bodyToMono(String.class)
                .toFuture().get(10, TimeUnit.SECONDS);

        assertThat(body).isEqualTo("{\"mocked\":true}");
        assertThat(env.downstreamHits.get()).isZero();
    }

    @Test
    void requestHeadersAndBodyTakePartInMatching() {
        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule(
                env.downstreamTargetHost(), "/api/orders", "POST",
                Map.of("X-Tenant", "acme"), Map.of(), "JSON", "{\"amount\":10}")));

        String body = client.post().uri(env.downstreamUrl() + "/api/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Tenant", "acme")
                .bodyValue("{\"amount\":10}")
                .retrieve().bodyToMono(String.class).block();

        assertThat(body).isEqualTo("{\"mocked\":true}");
        assertThat(env.lastMockBody).isEqualTo("{\"amount\":10}");
        assertThat(env.lastMockHeaders.keySet())
                .anyMatch(name -> name.equalsIgnoreCase("X-Tenant"));
        assertThat(env.downstreamHits.get()).isZero();
    }

    @Test
    void cancellingTheSubscriptionDoesNotStartTheRealRequest() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/cancel", "GET")));
        env.mockDelayMs = 500;
        AtomicReference<String> value = new AtomicReference<>();

        Disposable subscription = client.get().uri(env.downstreamUrl() + "/api/cancel")
                .retrieve().bodyToMono(String.class)
                .subscribe(value::set, error -> { });

        // Wait until the platform confirmation is actually in flight, then cancel the caller.
        for (int i = 0; i < 100 && env.mockHits.get() == 0; i++) {
            Thread.sleep(10);
        }
        assertThat(env.mockHits.get()).isEqualTo(1);
        subscription.dispose();
        Thread.sleep(700);

        assertThat(value.get()).isNull();
        assertThat(env.downstreamHits.get()).as("cancellation must not fall through to the real call")
                .isZero();
    }

    @Test
    void platformTimeoutFallsBackToTheRealRequest() {
        HttpForwarder.configure(env.configWithTimeout("dev", 100));
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/slow", "GET")));
        env.mockDelayMs = 500;

        String body = client.get().uri(env.downstreamUrl() + "/api/slow")
                .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(10));

        // A platform confirmation timeout is a miss: the caller still gets the real service.
        assertThat(body).isEqualTo("REAL");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void streamingResponseFallsBackToTheRealService() {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/events", "GET")));
        env.mockContentType = "text/event-stream";
        env.mockBody = "data: mocked\n\n";

        String marker = client.get().uri(env.downstreamUrl() + "/api/events")
                .exchangeToMono(response -> Mono.justOrEmpty(
                        response.headers().asHttpHeaders().getFirst("X-Downstream")))
                .block(Duration.ofSeconds(10));

        assertThat(marker).isEqualTo("real");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void platformOriginIsNeverRewritten() {
        String platformHost = java.net.URI.create(env.platformUrl()).getHost() + ":"
                + java.net.URI.create(env.platformUrl()).getPort();
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(platformHost, "/api/agent/http-rules", "GET")));

        String body = client.get().uri(env.platformUrl() + "/api/agent/http-rules")
                .retrieve().bodyToMono(String.class).block();

        assertThat(body).isEqualTo("[]");
        assertThat(env.mockHits.get()).isZero();
    }
}
