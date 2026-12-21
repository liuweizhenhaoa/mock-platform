package com.example.mockplatform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.DefaultCorsProcessor;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Same CORS rules as Spring's default processor, but a rejected preflight/actual request answers with
 * a JSON body that says what to do next.
 *
 * <p>The container default is a bare {@code 403 Invalid CORS request}, which a first-time frontend
 * developer reads as "the mock platform is broken". The payload below names the rejected Origin, the
 * environment variable to edit, the ready-to-paste value and the restart requirement, and it points
 * at the Vite plugin, which avoids CORS entirely by proxying through the dev server. {@code "*"} is
 * deliberately not offered as a fix: the platform sends session cookies, and credentialed CORS cannot
 * use a wildcard.</p>
 */
public class JsonCorsProcessor extends DefaultCorsProcessor {

    public static final String ERROR_CODE = "CORS_ORIGIN_NOT_ALLOWED";

    /** The environment variable an operator must extend; quoted in the 403 payload. */
    public static final String CONFIG_KEY = "MOCK_CORS_ALLOWED_ORIGINS";

    /** Where the full 现象/原因/处置 write-up lives. */
    public static final String DOCS_ANCHOR = "docs/mock-client-errors.md#c";

    /**
     * {@code rejectRequest} is handed only the response, so the Origin header travels on the thread.
     * Set and cleared inside one {@link #processRequest} call, i.e. one request per thread.
     */
    private static final ThreadLocal<String> PENDING_ORIGIN = new ThreadLocal<>();

    private final ObjectMapper objectMapper;
    private final Supplier<MockCorsConfigurationSource> sourceSupplier;

    public JsonCorsProcessor(ObjectMapper objectMapper,
                             Supplier<MockCorsConfigurationSource> sourceSupplier) {
        this.objectMapper = objectMapper;
        this.sourceSupplier = sourceSupplier;
    }

    @Override
    public boolean processRequest(CorsConfiguration config, HttpServletRequest request,
                                  HttpServletResponse response) throws IOException {
        PENDING_ORIGIN.set(request == null ? null : request.getHeader(HttpHeaders.ORIGIN));
        try {
            return super.processRequest(config, request, response);
        } finally {
            PENDING_ORIGIN.remove();
        }
    }

    @Override
    protected void rejectRequest(ServerHttpResponse response) throws IOException {
        MockCorsConfigurationSource source = sourceSupplier.get();
        List<String> configured = source == null ? List.of() : source.getConfiguredOrigins();
        boolean loopbackAnyPort = source != null && source.isLoopbackAnyPort();
        String rejectedOrigin = PENDING_ORIGIN.get();

        response.setStatusCode(HttpStatus.FORBIDDEN);
        // Explicit UTF-8: the message is Chinese and a bare "application/json" makes a caller that
        // trusts the header (or a terminal) decode the body as ISO-8859-1.
        response.getHeaders().setContentType(MediaType.valueOf("application/json;charset=UTF-8"));
        response.getHeaders().add(HttpHeaders.CACHE_CONTROL, "no-store");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", HttpStatus.FORBIDDEN.value());
        payload.put("code", ERROR_CODE);
        payload.put("message", buildMessage(loopbackAnyPort));
        payload.put("rejectedOrigin", rejectedOrigin);
        payload.put("configKey", CONFIG_KEY);
        payload.put("allowedOrigins", configured);
        payload.put("loopbackOriginsAllowed", loopbackAnyPort);
        payload.put("remediation", buildRemediation(loopbackAnyPort, rejectedOrigin, configured));
        payload.put("hint", loopbackAnyPort
                ? "本机 dev server 的任意端口都已放行；若仍被拒绝，请确认页面地址不是 127.0.0.1/localhost"
                        + "（例如用 LAN IP 或域名访问），并把该 origin 写入 MOCK_CORS_ALLOWED_ORIGINS。"
                : "推荐改用 Vite 插件（server.proxy）走同源代理，浏览器不会发跨域请求；"
                        + "确需直连平台时把页面 origin 追加到 MOCK_CORS_ALLOWED_ORIGINS（逗号分隔）后重启后端。"
                        + "不要使用 *：平台响应带 Cookie，凭据模式下的通配 Origin 会被浏览器拒绝。");
        payload.put("docs", DOCS_ANCHOR);
        objectMapper.writeValue(response.getBody(), payload);
        response.flush();
    }

    private String buildMessage(boolean loopbackAnyPort) {
        return "浏览器 Origin 不在跨域允许列表内，请求已被 CORS 拦截"
                + (loopbackAnyPort
                ? "（本机模式已放行任意 loopback 端口，说明当前页面不是本机地址）"
                : "（认证模式只放行 MOCK_CORS_ALLOWED_ORIGINS 列出的地址）");
    }

    /**
     * Step-by-step fix, in order of preference. The rejected origin is quoted back verbatim so the
     * operator pastes the exact value into the environment variable instead of guessing a scheme, a
     * host spelling or a port.
     */
    private List<String> buildRemediation(boolean loopbackAnyPort, String rejectedOrigin,
                                          List<String> configured) {
        String next = rejectedOrigin == null || rejectedOrigin.isBlank()
                ? "<页面 origin，如 http://dev.example.com:8080>"
                : rejectedOrigin;
        String pasteValue = configured.isEmpty() ? next : String.join(",", configured) + "," + next;
        if (loopbackAnyPort) {
            return List.of(
                    "本机模式已放行任意 loopback 端口，被拒绝说明页面不是本机地址（LAN IP / 域名 / 容器内地址）。",
                    "首选：让前端通过 Vite 插件访问平台（mockPlatformPlugin 会把平台调用代理成同源），"
                            + "浏览器不再发跨域请求，也无需改平台配置。",
                    "确需跨域直连时：把 " + next + " 追加进平台环境变量 " + CONFIG_KEY
                            + "（逗号分隔，含 scheme 与端口）后重启后端：" + CONFIG_KEY + "=" + pasteValue,
                    "不要把值写成 *：平台响应带 Cookie，浏览器会拒绝凭据模式下的通配 Origin。");
        }
        return List.of(
                "认证模式只放行 " + CONFIG_KEY + " 精确列出的 origin；本次被拒绝的是 " + next + "。",
                "首选：用 Vite 插件把平台调用代理成同源（mockPlatformPlugin / server.proxy），不依赖 CORS 白名单。",
                "确需跨域直连时：把 " + next + " 追加进 " + CONFIG_KEY + " 并重启后端（该变量只在启动时读取）："
                        + CONFIG_KEY + "=" + pasteValue,
                "只加页面实际使用的 origin：不要写 *，也不要放整段网段。");
    }
}
