package com.example.mockplatform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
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
 * developer reads as "the mock platform is broken". The payload below names the offending
 * configuration key and points at the Vite plugin, which avoids CORS entirely by proxying through
 * the dev server. {@code "*"} is deliberately not offered as a fix: the platform sends session
 * cookies, and credentialed CORS cannot use a wildcard.</p>
 */
public class JsonCorsProcessor extends DefaultCorsProcessor {

    public static final String ERROR_CODE = "CORS_ORIGIN_NOT_ALLOWED";

    private final ObjectMapper objectMapper;
    private final Supplier<MockCorsConfigurationSource> sourceSupplier;

    public JsonCorsProcessor(ObjectMapper objectMapper,
                             Supplier<MockCorsConfigurationSource> sourceSupplier) {
        this.objectMapper = objectMapper;
        this.sourceSupplier = sourceSupplier;
    }

    @Override
    protected void rejectRequest(ServerHttpResponse response) throws IOException {
        MockCorsConfigurationSource source = sourceSupplier.get();
        List<String> configured = source == null ? List.of() : source.getConfiguredOrigins();
        boolean loopbackAnyPort = source != null && source.isLoopbackAnyPort();

        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
        response.getHeaders().add(HttpHeaders.CACHE_CONTROL, "no-store");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", HttpStatus.FORBIDDEN.value());
        payload.put("code", ERROR_CODE);
        payload.put("message", buildMessage(loopbackAnyPort));
        payload.put("allowedOrigins", configured);
        payload.put("loopbackOriginsAllowed", loopbackAnyPort);
        payload.put("hint", loopbackAnyPort
                ? "本机 dev server 的任意端口都已放行；若仍被拒绝，请确认页面地址不是 127.0.0.1/localhost"
                        + "（例如用 LAN IP 或域名访问），并把该 origin 写入 MOCK_CORS_ALLOWED_ORIGINS。"
                : "推荐改用 Vite 插件（server.proxy）走同源代理，浏览器不会发跨域请求；"
                        + "确需直连平台时把页面 origin 追加到 MOCK_CORS_ALLOWED_ORIGINS（逗号分隔）后重启后端。"
                        + "不要使用 *：平台响应带 Cookie，凭据模式下的通配 Origin 会被浏览器拒绝。");
        objectMapper.writeValue(response.getBody(), payload);
        response.flush();
    }

    private String buildMessage(boolean loopbackAnyPort) {
        return "浏览器 Origin 不在跨域允许列表内，请求已被 CORS 拦截"
                + (loopbackAnyPort
                ? "（本机模式已放行任意 loopback 端口，说明当前页面不是本机地址）"
                : "（认证模式只放行 MOCK_CORS_ALLOWED_ORIGINS 列出的地址）");
    }
}
