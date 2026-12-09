package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import feign.Client;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FeignInterceptTest {

    private HttpTestSupport env;
    private final Client.Default client = new Client.Default(null, null);

    @BeforeEach
    void setUp() throws Exception {
        env = new HttpTestSupport();
        HttpForwarder.configure(env.config("dev"));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void hitIsRewrittenAndMissPassesThrough() throws Throwable {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        assertThat(execute("/api/users/1")).isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();

        assertThat(execute("/api/orders/2")).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    private String execute(String path) throws Throwable {
        Request request = Request.create(Request.HttpMethod.GET,
                env.downstreamUrl() + path, Map.of(), null, StandardCharsets.UTF_8);
        Request.Options options = new Request.Options(2_000, 5_000);
        Response response = (Response) FeignInterceptor.execute(
                new Object[]{request, options}, () -> client.execute(request, options));
        try (InputStream body = response.body() == null ? InputStream.nullInputStream()
                : response.body().asInputStream()) {
            assertThat(response.status()).isEqualTo(200);
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
