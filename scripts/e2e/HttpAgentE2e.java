package e2e;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Application side of the real {@code -javaagent} end-to-end test.
 *
 * <p>Runs in a fresh JVM so the agent weaves the HTTP clients at class-load time, exactly as it
 * would in a user application. Output is line based so the shell driver can assert on it.</p>
 */
public final class HttpAgentE2e {

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String base = args[1];
        if ("dev".equals(mode)) {
            print("RT_HIT", restTemplateGet(base + "/api/e2e/rt-hit"));
            print("RT_MISS", restTemplateGet(base + "/api/e2e/rt-miss"));
            print("OK_HIT", okHttpGet(base + "/api/e2e/ok-hit"));
            print("OK_MISS", okHttpGet(base + "/api/e2e/ok-miss"));
            print("OK_ASYNC_HIT", okHttpEnqueueGet(base + "/api/e2e/ok-async-hit"));
            print("OK_ASYNC_MISS", okHttpEnqueueGet(base + "/api/e2e/ok-async-miss"));
            print("RC_HIT", restClientGet(base + "/api/e2e/rc-hit"));
            print("RC_MISS", restClientGet(base + "/api/e2e/rc-miss"));
            print("WC_HIT", webClientGet(base + "/api/e2e/web-hit"));
            print("WC_MISS", webClientGet(base + "/api/e2e/web-miss"));
            print("WC_MONO_HIT", webClientMonoGet(base + "/api/e2e/web-mono-hit"));
            print("WC_MONO_MISS", webClientMonoGet(base + "/api/e2e/web-mono-miss"));
            print("WC_FLUX_HIT", webClientFluxGet(base + "/api/e2e/web-flux-hit"));
            print("WC_FLUX_MISS", webClientFluxGet(base + "/api/e2e/web-flux-miss"));
            print("SSE_FALLBACK", restTemplateGet(base + "/api/e2e/sse"));
            print("NDJSON_FALLBACK", restTemplateGet(base + "/api/e2e/ndjson"));
            print("SSE_WC_FALLBACK", webClientFluxGet(base + "/api/e2e/sse-web"));
            print("NDJSON_WC_FALLBACK", webClientFluxGet(base + "/api/e2e/ndjson-web"));
            return;
        }
        if ("large".equals(mode)) {
            print("LARGE_FALLBACK", restTemplateGet(base + "/api/e2e/large"));
            return;
        }
        if ("gate".equals(mode)) {
            print("PROD_GATE", restTemplateGet(base + "/api/e2e/gate"));
            print("PROD_GATE_OK_ASYNC", okHttpEnqueueGet(base + "/api/e2e/gate"));
            print("PROD_GATE_WC_MONO", webClientMonoGet(base + "/api/e2e/gate"));
            print("PROD_GATE_WC_FLUX", webClientFluxGet(base + "/api/e2e/gate"));
            return;
        }
        if ("fault".equals(mode)) {
            print("CAP_CHUNKED_FALLBACK",
                    restTemplateGet(base + "/api/e2e/cap-chunked"));
            return;
        }
        throw new IllegalArgumentException("unknown mode: " + mode);
    }

    private static String restTemplateGet(String url) {
        return new RestTemplate().getForObject(url, String.class);
    }

    private static String restClientGet(String url) {
        return RestClient.create().get().uri(url).retrieve().body(String.class);
    }

    private static String okHttpGet(String url) throws IOException {
        OkHttpClient client = new OkHttpClient();
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            return response.body() == null ? "" : response.body().string();
        }
    }

    private static String okHttpEnqueueGet(String url) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        new OkHttpClient().newCall(new Request.Builder().url(url).build())
                .enqueue(new Callback() {
                    @Override
                    public void onFailure(Call call, IOException e) {
                        failure.set(e);
                        done.countDown();
                    }

                    @Override
                    public void onResponse(Call call, Response response) {
                        try (Response closable = response) {
                            body.set(closable.body() == null ? "" : closable.body().string());
                        } catch (Throwable t) {
                            failure.set(t);
                        } finally {
                            done.countDown();
                        }
                    }
                });
        if (!done.await(15, TimeUnit.SECONDS)) {
            throw new IOException("OkHttp enqueue timed out: " + url);
        }
        if (failure.get() != null) {
            throw new IOException("OkHttp enqueue failed: " + url, failure.get());
        }
        return body.get();
    }

    private static String webClientGet(String url) {
        return WebClient.create().get().uri(url).retrieve().bodyToMono(String.class)
                .block(Duration.ofSeconds(15));
    }

    private static String webClientMonoGet(String url) throws Exception {
        return WebClient.create().get().uri(url).retrieve().bodyToMono(String.class)
                .toFuture().get(15, TimeUnit.SECONDS);
    }

    private static String webClientFluxGet(String url) {
        List<String> parts = WebClient.create().get().uri(url).retrieve()
                .bodyToFlux(String.class).collectList().block(Duration.ofSeconds(15));
        return parts == null ? "" : String.join("", parts);
    }

    private static void print(String key, String value) {
        System.out.println(key + "=" + value);
    }
}
