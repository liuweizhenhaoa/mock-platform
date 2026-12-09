package e2e;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.time.Duration;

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
            print("RC_HIT", restClientGet(base + "/api/e2e/rc-hit"));
            print("RC_MISS", restClientGet(base + "/api/e2e/rc-miss"));
            print("WC_HIT", webClientGet(base + "/api/e2e/web-hit"));
            print("WC_MISS", webClientGet(base + "/api/e2e/web-miss"));
            return;
        }
        if ("gate".equals(mode)) {
            print("PROD_GATE", restTemplateGet(base + "/api/e2e/gate"));
            return;
        }
        throw new IllegalArgumentException("unknown mode: " + mode);
    }

    private static String restTemplateGet(String url) {
        return new RestTemplate().getForObject(url, String.class);
    }

    private static String okHttpGet(String url) throws IOException {
        OkHttpClient client = new OkHttpClient();
        try (Response response = client.newCall(new Request.Builder().url(url).build()).execute()) {
            return response.body() == null ? "" : response.body().string();
        }
    }

    private static String restClientGet(String url) {
        return RestClient.create().get().uri(url).retrieve().body(String.class);
    }

    private static String webClientGet(String url) {
        return WebClient.create().get().uri(url).retrieve().bodyToMono(String.class)
                .block(Duration.ofSeconds(10));
    }

    private static void print(String key, String value) {
        System.out.println(key + "=" + value);
    }
}
