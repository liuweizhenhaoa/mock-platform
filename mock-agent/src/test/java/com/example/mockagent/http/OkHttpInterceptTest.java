package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class OkHttpInterceptTest {

    private HttpTestSupport env;
    private final OkHttpClient client = new OkHttpClient();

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
    void synchronousHitIsRewrittenAndMissPassesThrough() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        Response hit = execute(env.downstreamUrl() + "/api/users/1");
        assertThat(hit.code()).isEqualTo(200);
        assertThat(hit.body().string()).isEqualTo("{\"mocked\":true}");
        assertThat(env.downstreamHits.get()).isZero();

        Response miss = execute(env.downstreamUrl() + "/api/orders/2");
        assertThat(miss.body().string()).isEqualTo("REAL");
        assertThat(env.downstreamHits.get()).isEqualTo(1);
    }

    @Test
    void asynchronousHitIsDeliveredOnTheCallback() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/users/1", "GET")));

        Call call = wrap(client.newCall(new Request.Builder()
                .url(env.downstreamUrl() + "/api/users/1").build()));
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Response> delivered = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                failure.set(e);
                done.countDown();
            }

            @Override
            public void onResponse(Call call, Response response) {
                delivered.set(response);
                done.countDown();
            }
        });

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(failure.get()).isNull();
        assertThat(delivered.get().body().string()).isEqualTo("{\"mocked\":true}");
        assertThat(env.downstreamHits.get()).isZero();
    }

    @Test
    void bodyRuleReadsTheRequestBodyWithoutConsumingTheRealCall() throws Exception {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule(env.downstreamTargetHost(), "/api/orders", "POST",
                        java.util.Map.of(), java.util.Map.of(), "CONTAINS", "needle")));
        // Old argument order is the only form available in both OkHttp 3.x and 4.x.
        okhttp3.RequestBody body = okhttp3.RequestBody.create(
                okhttp3.MediaType.parse("application/json"), "payload with needle");
        Request request = new Request.Builder()
                .url(env.downstreamUrl() + "/api/orders").post(body).build();

        Response response = wrap(client.newCall(request)).execute();

        assertThat(response.body().string()).isEqualTo("{\"mocked\":true}");
        assertThat(env.lastMockBody).contains("needle");
    }

    private Response execute(String url) throws Exception {
        return wrap(client.newCall(new Request.Builder().url(url).build())).execute();
    }

    private Call wrap(Call real) throws Exception {
        return (Call) OkHttpInterceptor.newCall(client, new Object[]{real.request()}, () -> real);
    }
}
