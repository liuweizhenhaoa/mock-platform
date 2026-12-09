package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Apache5InterceptTest {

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
    void hitIsRewrittenAndMissPassesThrough() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        assertThat(execute("/api/users/1")).isEqualTo("{\"mocked\":true}");
        assertThat(env.mockHits.get()).isEqualTo(1);
        assertThat(env.downstreamHits.get()).isZero();

        assertThat(execute("/api/orders/2")).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    private String execute(String path) throws Exception {
        URI uri = URI.create(env.downstreamUrl() + path);
        HttpHost target = new HttpHost(uri.getScheme(), uri.getHost(), uri.getPort());
        ClassicHttpRequest request = new HttpGet(uri);
        HttpContext context = HttpClientContext.create();

        try (CloseableHttpClient client = HttpClients.createDefault()) {
            Method doExecute = Apache4InterceptTest.findDoExecute(client.getClass(),
                    HttpHost.class, ClassicHttpRequest.class, HttpContext.class);
            try (org.apache.hc.client5.http.impl.classic.CloseableHttpResponse response =
                         (org.apache.hc.client5.http.impl.classic.CloseableHttpResponse)
                                 Apache5Interceptor.doExecute(doExecute,
                                         new Object[]{target, request, context},
                                         () -> doExecute.invoke(client, target, request, context))) {
                return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            }
        }
    }
}
