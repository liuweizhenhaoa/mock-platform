package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.protocol.HttpContext;
import org.apache.http.util.EntityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Apache4InterceptTest {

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
        HttpHost target = new HttpHost(uri.getHost(), uri.getPort(), "http");
        HttpRequest request = new HttpGet(uri);
        HttpContext context = HttpClientContext.create();

        CloseableHttpClient client = HttpClients.createDefault();
        Method doExecute = findDoExecute(client.getClass(),
                HttpHost.class, HttpRequest.class, HttpContext.class);
        CloseableHttpResponse response = (CloseableHttpResponse) Apache4Interceptor.doExecute(
                doExecute, new Object[]{target, request, context},
                () -> doExecute.invoke(client, target, request, context));
        try {
            return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        } finally {
            response.close();
            client.close();
        }
    }

    static Method findDoExecute(Class<?> type, Class<?>... parameterTypes) throws Exception {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod("doExecute", parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Keep walking up; the concrete implementation may live in a package-private base.
            }
        }
        throw new NoSuchMethodException("doExecute on " + type);
    }
}
