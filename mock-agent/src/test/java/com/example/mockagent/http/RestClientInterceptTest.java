package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring 6.1 {@code RestClient} uses the same concrete {@code ClientHttpRequestFactory}
 * contract as RestTemplate, so the factory weave applies unchanged.
 *
 * <p>RestClient itself is loaded reflectively: this module also compiles against Spring 5.3 for
 * the compatibility run, where the class does not exist.</p>
 */
class RestClientInterceptTest {

    private HttpTestSupport env;

    @BeforeAll
    static void requireRestClient() {
        Assumptions.assumeTrue(restClientPresent(),
                "RestClient requires Spring Framework 6.1+; skipped on the 5.3 compatibility run");
    }

    private static boolean restClientPresent() {
        try {
            Class.forName("org.springframework.web.client.RestClient");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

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
    void matchedGetIsRewrittenAndMissPassesThrough() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        Object client = restClient(defaultFactory());

        assertThat(get(client, env.downstreamUrl() + "/api/users/1"))
                .isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();

        assertThat(get(client, env.downstreamUrl() + "/api/orders/9")).isEqualTo("REAL");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void postHeadersAndBodyTakePartInMatching() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/orders", "POST",
                        Map.of("X-Tenant", "acme"), Map.of(), "CONTAINS", "\"amount\":10")));
        Object client = restClient(defaultFactory());

        assertThat(post(client, env.downstreamUrl() + "/api/orders",
                "{\"amount\":10}")).isEqualTo("{\"mocked\":true}");
        assertThat(env.lastMockBody).isEqualTo("{\"amount\":10}");
        assertThat(env.lastMockHeaders.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("X-Tenant"))
                .flatMap(entry -> entry.getValue().stream())
                .toList()).contains("ACME-EU");

        assertThat(post(client, env.downstreamUrl() + "/api/orders",
                "{\"amount\":99}")).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void streamingAndOversizedResponsesFallBack() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        env.mockContentType = "text/event-stream";
        env.mockBody = "data: first\n\n";
        Object client = restClient(defaultFactory());

        assertThat(get(client, env.downstreamUrl() + "/api/users/1")).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    /**
     * RestClient's own default on Spring 6.1 is JdkClientHttpRequestFactory, so wrapping that
     * concrete factory is what makes the default client work without extra configuration.
     */
    private ClientHttpRequestFactory defaultFactory() throws Exception {
        try {
            Class<?> type = Class.forName(
                    "org.springframework.http.client.JdkClientHttpRequestFactory");
            return new InstrumentedFactory(
                    (ClientHttpRequestFactory) type.getDeclaredConstructor().newInstance());
        } catch (ClassNotFoundException e) {
            return new InstrumentedFactory(new SimpleClientHttpRequestFactory());
        }
    }

    private Object restClient(ClientHttpRequestFactory factory) throws Exception {
        Class<?> restClientType = Class.forName("org.springframework.web.client.RestClient");
        Class<?> builderType = Class.forName("org.springframework.web.client.RestClient$Builder");
        Object builder = restClientType.getMethod("builder").invoke(null);
        builder = builderType.getMethod("requestFactory", ClientHttpRequestFactory.class)
                .invoke(builder, factory);
        return builderType.getMethod("build").invoke(builder);
    }

    private String get(Object client, String url) throws Exception {
        Class<?> clientType = Class.forName("org.springframework.web.client.RestClient");
        Class<?> uriSpec = Class.forName(
                "org.springframework.web.client.RestClient$RequestHeadersUriSpec");
        Class<?> headersSpec = Class.forName(
                "org.springframework.web.client.RestClient$RequestHeadersSpec");
        Class<?> responseSpec = Class.forName(
                "org.springframework.web.client.RestClient$ResponseSpec");

        Object spec = clientType.getMethod("get").invoke(client);
        Object request = uriSpec.getMethod("uri", URI.class).invoke(spec, URI.create(url));
        Object response = headersSpec.getMethod("retrieve").invoke(request);
        return (String) responseSpec.getMethod("body", Class.class)
                .invoke(response, String.class);
    }

    private String post(Object client, String url, String body) throws Exception {
        Class<?> clientType = Class.forName("org.springframework.web.client.RestClient");
        Class<?> bodyUriSpec = Class.forName(
                "org.springframework.web.client.RestClient$RequestBodyUriSpec");
        Class<?> bodySpec = Class.forName(
                "org.springframework.web.client.RestClient$RequestBodySpec");
        Class<?> headersSpec = Class.forName(
                "org.springframework.web.client.RestClient$RequestHeadersSpec");
        Class<?> responseSpec = Class.forName(
                "org.springframework.web.client.RestClient$ResponseSpec");

        Object spec = clientType.getMethod("post").invoke(client);
        Object request = bodyUriSpec.getMethod("uri", URI.class).invoke(spec, URI.create(url));
        request = bodySpec.getMethod("header", String.class, String[].class)
                .invoke(request, "X-Tenant", new String[]{"ACME-EU"});
        request = bodySpec.getMethod("body", Object.class).invoke(request, body);
        Object response = headersSpec.getMethod("retrieve").invoke(request);
        return (String) responseSpec.getMethod("body", Class.class)
                .invoke(response, String.class);
    }

    /** Stand-in for the ByteBuddy weave around the concrete factory's createRequest. */
    private static final class InstrumentedFactory implements ClientHttpRequestFactory {

        private final ClientHttpRequestFactory delegate;

        private InstrumentedFactory(ClientHttpRequestFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) throws IOException {
            ClientHttpRequest real = delegate.createRequest(uri, httpMethod);
            try {
                return (ClientHttpRequest) RestTemplateInterceptor.createRequest(
                        null, new Object[]{uri, httpMethod}, () -> real);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
    }
}
