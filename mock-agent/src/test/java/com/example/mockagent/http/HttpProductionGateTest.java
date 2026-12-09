package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import com.example.mockagent.MockGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Production is enforced on the agent side, independently of the platform's empty response. */
class HttpProductionGateTest {

    private HttpTestSupport env;

    @BeforeEach
    void setUp() throws Exception {
        env = new HttpTestSupport();
        HttpForwarder.configure(env.config("prod"));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void productionVerdictClearsCachedRulesAndBlocksRewriting() throws Exception {
        // Simulate a stale cache left over from before the environment became production.
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        env.mockAllowed = false;
        env.mockReason = "PRODUCTION_ENVIRONMENT";
        HttpRuleRegistry.FetchResult result = HttpRuleRegistry.fetch(env.config("prod"));
        assertThat(result.allowed()).isFalse();
        HttpRuleRegistry.apply(result);

        assertThat(HttpRuleRegistry.getRules()).isEmpty();
        assertThat(MockGate.isAllowed()).isFalse();
        assertThat(MockGate.reason()).isEqualTo("PRODUCTION_ENVIRONMENT");

        ClientHttpResponse response = execute(env.downstreamUrl() + "/api/users/1");
        assertThat(body(response)).isEqualTo("REAL");
        assertThat(env.mockHits.get()).isZero();
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void productionEnvCodeAloneBlocksOldPlatformsWithoutTheHeader() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));
        // An old platform omits the capability header, so only the configured environment code
        // remains as evidence.
        env.announceAllowed = false;
        HttpRuleRegistry.FetchResult result = HttpRuleRegistry.fetch(env.config("production"));
        assertThat(result.allowed()).isFalse();
        HttpRuleRegistry.apply(result);
        assertThat(MockGate.isAllowed()).isFalse();
        assertThat(HttpForwarder.active()).isFalse();
    }

    private ClientHttpResponse execute(String url) throws Exception {
        RestTemplate template = new RestTemplate();
        Method createRequest = org.springframework.http.client.support.HttpAccessor.class.getDeclaredMethod(
                "createRequest", URI.class, HttpMethod.class);
        createRequest.setAccessible(true);
        URI uri = URI.create(url);
        ClientHttpRequest real = (ClientHttpRequest) createRequest.invoke(
                template, uri, HttpMethod.GET);
        ClientHttpRequest request = (ClientHttpRequest) RestTemplateInterceptor.createRequest(
                createRequest, new Object[]{uri, HttpMethod.GET}, () -> real);
        return request.execute();
    }

    private String body(ClientHttpResponse response) throws Exception {
        return new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
    }
}
