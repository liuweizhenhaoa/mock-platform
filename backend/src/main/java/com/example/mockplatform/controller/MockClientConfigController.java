package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MockClientConfigView;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.service.MockClientConfigService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-only frontend bootstrap config: which paths a project/environment currently mocks.
 *
 * <p>Local single-user mode keeps it open — the platform already only answers loopback traffic there
 * and the payload is a path hint, not business data. When login is enabled the browser still cannot
 * easily carry a session cookie across origins, so access is gated by a read-only token instead:
 * set {@code MOCK_CLIENT_CONFIG_TOKEN} and put the same value in {@code mock.config.json} as
 * {@code configToken}. The Vite plugin injects {@code X-Mock-Client-Token} while proxying, so the
 * token never reaches the browser bundle. A logged-in session is accepted too, and
 * {@code MOCK_CLIENT_CONFIG_REQUIRE_TOKEN=false} restores the previous public behaviour for teams
 * that accept exposing project codes and rule path hints.</p>
 */
@RestController
@RequestMapping("/api/mock-client")
public class MockClientConfigController {

    public static final String TOKEN_HEADER = "X-Mock-Client-Token";
    public static final String INVALID_TOKEN_CODE = "MOCK_CLIENT_TOKEN_INVALID";
    public static final String TOKEN_NOT_CONFIGURED_CODE = "MOCK_CLIENT_TOKEN_NOT_CONFIGURED";

    private final MockClientConfigService configService;
    private final AuthMode authMode;
    private final String clientToken;
    private final boolean requireToken;

    public MockClientConfigController(MockClientConfigService configService,
                                      AuthMode authMode,
                                      @Value("${mock.client-config.token:}") String clientToken,
                                      @Value("${mock.client-config.require-token:true}") boolean requireToken) {
        this.configService = configService;
        this.authMode = authMode;
        this.clientToken = clientToken == null ? "" : clientToken.trim();
        this.requireToken = requireToken;
    }

    @GetMapping("/config")
    public Object config(@RequestParam(required = false) String projectCode,
                         @RequestParam(required = false) String envCode,
                         @RequestHeader(value = TOKEN_HEADER, required = false) String providedToken,
                         Authentication authentication,
                         HttpServletResponse response) {
        // Periodic SDK refreshes must observe rule changes immediately.
        response.setHeader("Cache-Control", "no-store");
        ResponseEntity<Map<String, Object>> denied = checkAccess(providedToken, authentication);
        if (denied != null) {
            return denied;
        }
        return configService.config(projectCode, envCode);
    }

    private ResponseEntity<Map<String, Object>> checkAccess(String providedToken,
                                                            Authentication authentication) {
        if (!clientToken.isEmpty()) {
            // The token is for the browser/SDK; a person who is actually logged in (admin console,
            // mockctl with a session cookie) must keep working without being handed the token.
            if (matches(providedToken) || isAuthenticated(authentication)) {
                return null;
            }
            return error(HttpStatus.UNAUTHORIZED, INVALID_TOKEN_CODE,
                    "前端配置接口的只读 token 缺失或不匹配",
                    "在 mock.config.json 填 configToken（Vite 插件会在服务端代理时带上 "
                            + "X-Mock-Client-Token，浏览器不会看到 token）；SDK 直连平台时请改用 Vite 插件代理。");
        }
        if (authMode.isLocalMode() || !requireToken || isAuthenticated(authentication)) {
            return null;
        }
        return error(HttpStatus.FORBIDDEN, TOKEN_NOT_CONFIGURED_CODE,
                "平台已开启登录认证，前端配置接口需要只读 token",
                "设置 MOCK_CLIENT_CONFIG_TOKEN=<随机串>，并在 mock.config.json 写同样的 configToken；"
                        + "或显式设 MOCK_CLIENT_CONFIG_REQUIRE_TOKEN=false 保留公开读取"
                        + "（会暴露项目 code 是否存在与规则路径）。");
    }

    private boolean matches(String providedToken) {
        if (providedToken == null || providedToken.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(clientToken.getBytes(StandardCharsets.UTF_8),
                providedToken.trim().getBytes(StandardCharsets.UTF_8));
    }

    private boolean isAuthenticated(Authentication authentication) {
        return authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
    }

    private ResponseEntity<Map<String, Object>> error(HttpStatus status, String code,
                                                     String message, String hint) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status.value());
        payload.put("error", status.getReasonPhrase());
        payload.put("code", code);
        payload.put("message", message);
        payload.put("hint", hint);
        return ResponseEntity.status(status)
                // Chinese message: without an explicit charset a client reading the header mojibakes it.
                .contentType(MediaType.valueOf("application/json;charset=UTF-8"))
                .body(payload);
    }
}
