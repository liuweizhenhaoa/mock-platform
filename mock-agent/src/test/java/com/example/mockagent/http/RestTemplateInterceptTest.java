package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RestTemplateInterceptTest {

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
    void matchedCallIsRewrittenToThePlatform() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/users/1",
                HttpMethod.GET, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(response)).isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.lastMockPath).isEqualTo("/mock/DEMO/api/users/1");
        assertThat(env.downstreamHits.get()).isZero();
    }

    @Test
    void unmatchedCallPassesThroughToTheRealService() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/orders/9",
                HttpMethod.GET, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(response)).isEqualTo("REAL");
        assertThat(env.mockHits.get()).isZero();
        assertThat(env.downstreamHits.get()).isEqualTo(1);
        assertThat(env.lastDownstreamPath).isEqualTo("/api/orders/9");
    }

    @Test
    void headerQueryAndBodyConditionsAreEvaluatedBeforeRewriting() throws Exception {
        Map<String, String> bodyRule = new LinkedHashMap<>();
        bodyRule.put("tenant", "ACME");
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/orders", "POST",
                        Map.of("X-Tenant", "acme"), bodyRule, "CONTAINS", "\"amount\":10")));

        ClientHttpResponse hit = execute(env.downstreamUrl() + "/api/orders?tenant=acme",
                HttpMethod.POST, request -> {
                    request.getHeaders().add("X-Tenant", "ACME-EU");
                    request.getBody().write("{\"amount\":10}".getBytes(StandardCharsets.UTF_8));
                });
        assertThat(body(hit)).isEqualTo("{\"mocked\":true}");
        assertThat(env.lastMockQuery).isEqualTo("tenant=acme");
        assertThat(env.lastMockBody).isEqualTo("{\"amount\":10}");

        ClientHttpResponse miss = execute(env.downstreamUrl() + "/api/orders?tenant=other",
                HttpMethod.POST, request -> {
                    request.getHeaders().add("X-Tenant", "ACME-EU");
                    request.getBody().write("{\"amount\":10}".getBytes(StandardCharsets.UTF_8));
                });
        assertThat(body(miss)).isEqualTo("REAL");
    }

    @Test
    void platformMissIsTreatedAsPassthrough() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        // The local rule is stale: the platform answers without X-Mock-Result: HIT.
        env.mockResult = "MISS";
        env.mockStatus = 404;

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/users/1",
                HttpMethod.GET, null);

        assertThat(body(response)).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void unreachablePlatformFallsBackToTheRealService() throws Exception {
        HttpForwarder.configure(env.configWithPlatform("http://127.0.0.1:1", "dev"));
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/users/1",
                HttpMethod.GET, null);

        assertThat(body(response)).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    /**
     * RestTemplateBuilder.defaultHeader is implemented as an interceptor. The final request is
     * created by the concrete factory after the interceptor chain has run, so wrapping the
     * factory (not HttpAccessor) is what makes this header visible to rule matching.
     */
    @Test
    void factoryLevelHeadersAreVisibleOnARewrite() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET",
                        Map.of("X-Default", "builder-value"), Map.of(), "NONE", null)));

        RestTemplate template = new RestTemplate();
        template.setRequestFactory(new InstrumentedFactory());
        template.getInterceptors().add((request, body, execution) -> {
            request.getHeaders().add("X-Default", "builder-value");
            return execution.execute(request, body);
        });

        String response = template.getForObject(env.downstreamUrl() + "/api/users/1",
                String.class);

        assertThat(response).isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();
        assertThat(env.lastMockHeaders.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("X-Default"))
                .flatMap(entry -> entry.getValue().stream())
                .toList()).contains("builder-value");
    }

    @Test
    void responseAboveTheCapFallsBackToTheRealService() throws Exception {
        HttpForwarder.configure(env.configWithResponseLimit("dev", 1024));
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        env.chunkedResponses = true;
        env.mockBody = "x".repeat(4096);

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/users/1",
                HttpMethod.GET, null);

        assertThat(body(response)).isEqualTo("REAL");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void streamingResponseFallsBackToTheRealService() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        env.mockContentType = "text/event-stream";
        env.mockBody = "data: first\n\n";

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/users/1",
                HttpMethod.GET, null);

        assertThat(body(response)).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @FunctionalInterface
    private interface BodyWriter {
        void write(ClientHttpRequest request) throws Exception;
    }

    private ClientHttpResponse execute(String url, HttpMethod method,
                                       BodyWriter writer) throws Exception {
        URI uri = URI.create(url);
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        ClientHttpRequest real = factory.createRequest(uri, method);
        ClientHttpRequest request = (ClientHttpRequest) RestTemplateInterceptor.createRequest(
                null, new Object[]{uri, method}, () -> real);
        if (writer != null) {
            writer.write(request);
        }
        return request.execute();
    }

    private String body(ClientHttpResponse response) throws Exception {
        return new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Stand-in for the ByteBuddy weave around the concrete factory's createRequest. */
    private static final class InstrumentedFactory extends SimpleClientHttpRequestFactory {
        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) throws IOException {
            ClientHttpRequest real = super.createRequest(uri, httpMethod);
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
