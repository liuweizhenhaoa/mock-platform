package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import feign.Client;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class FeignInterceptTest {

    private HttpTestSupport env;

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
    void defaultClientHitIsRewrittenAndMissPassesThrough() throws Throwable {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        Client.Default client = new Client.Default(null, null);

        assertThat(execute(client, "/api/users/1")).isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();

        assertThat(execute(client, "/api/orders/2")).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void anyCustomClientImplementationIsIntercepted() throws Throwable {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        CustomClient client = new CustomClient(new Client.Default(null, null));

        assertThat(execute(client, "/api/users/1")).isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();
    }

    @Test
    void oversizedMockResponseFallsBackToTheRealService() throws Throwable {
        HttpForwarder.configure(env.configWithResponseLimit("dev", 1024));
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        Client.Default client = new Client.Default(null, null);
        env.chunkedResponses = true;
        env.mockBody = "x".repeat(4096);

        assertThat(execute(client, "/api/users/1")).isEqualTo("REAL");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    /**
     * A Feign client whose URL is the platform origin must never be rewritten; otherwise a rule
     * targeting the platform would bounce the forwarding call back into the platform.
     */
    @Test
    void requestsToThePlatformOriginAlwaysPassThrough() throws Throwable {
        String platformHost = URI.create(env.platformUrl()).getHost() + ":"
                + URI.create(env.platformUrl()).getPort();
        String platformPath = "/mock/DEMO/api/users/1";
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(platformHost, platformPath, "GET")));

        Request request = request(env.platformUrl() + platformPath);
        Request.Options options = new Request.Options(2_000, 5_000);
        AtomicInteger originalCalls = new AtomicInteger();
        Response sentinel = Response.builder()
                .status(299).reason("ORIGINAL")
                .request(request).headers(Map.of())
                .build();

        Response response = (Response) FeignInterceptor.execute(
                new Object[]{request, options}, () -> {
                    originalCalls.incrementAndGet();
                    return sentinel;
                });

        assertThat(response.status()).isEqualTo(299);
        assertThat(originalCalls.get()).isEqualTo(1);
        assertThat(env.mockHits.get()).isZero();
    }

    private String execute(Client client, String path) throws Throwable {
        Request request = request(env.downstreamUrl() + path);
        Request.Options options = new Request.Options(2_000, 5_000);
        Response response = (Response) FeignInterceptor.execute(
                new Object[]{request, options}, () -> client.execute(request, options));
        try (InputStream body = response.body() == null ? InputStream.nullInputStream()
                : response.body().asInputStream()) {
            assertThat(response.status()).isEqualTo(200);
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Request request(String url) {
        return Request.create(Request.HttpMethod.GET, url, Map.of(), null,
                StandardCharsets.UTF_8);
    }

    private static final class CustomClient implements Client {

        private final Client delegate;

        private CustomClient(Client delegate) {
            this.delegate = delegate;
        }

        @Override
        public Response execute(Request request, Request.Options options) throws IOException {
            return delegate.execute(request, options);
        }
    }
}
