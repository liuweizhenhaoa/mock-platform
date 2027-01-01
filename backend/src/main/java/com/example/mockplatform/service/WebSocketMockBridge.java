package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * WebSocket mock（R43）的会话处理内核：验证项目 / 环境守卫（生产环境禁止）、按路径选规则、
 * 渲染回复、写调用日志。{@code @ServerEndpoint} 实例由 WS 容器创建、不经 Spring 装配，
 * 因此本桥以单例静态引用的方式暴露给端点类。
 *
 * <p>语义：收到的每条文本消息 → 找「ANY/GET + 路径匹配」的生效规则 → 命中则把规则响应体当
 * 消息模板渲染后回发（{@code {{request.body}}} 是收到的消息原文）；未命中规则则原样回显
 * （echo），调用日志记 MISS。消息上限 64KB，超限断开。二进制消息原样回显。</p>
 */
@Component
public class WebSocketMockBridge {

    public static final int MAX_MESSAGE_BYTES = 64 * 1024;
    public static final String CLOSE_NO_PROJECT = "MOCK_PROJECT_NOT_FOUND";
    public static final String CLOSE_NO_ENV = "MOCK_ENV_NOT_FOUND";
    public static final String CLOSE_PRODUCTION = ProductionGuard.REASON;
    public static final String CLOSE_TOO_LARGE = "MOCK_MESSAGE_TOO_LARGE";

    private static volatile WebSocketMockBridge instance;

    private final ProjectService projectService;
    private final HttpMockService httpMockService;
    private final ResponseTemplateRenderer templateRenderer;
    private final LogService logService;

    public WebSocketMockBridge(ProjectService projectService,
                               HttpMockService httpMockService,
                               ResponseTemplateRenderer templateRenderer,
                               LogService logService) {
        this.projectService = projectService;
        this.httpMockService = httpMockService;
        this.templateRenderer = templateRenderer;
        this.logService = logService;
        instance = this;
    }

    public static WebSocketMockBridge get() {
        WebSocketMockBridge ref = instance;
        if (ref == null) {
            throw new IllegalStateException("WebSocketMockBridge 尚未初始化");
        }
        return ref;
    }

    /** 打开校验：返回 null 表示通过；否则返回应据此关闭会话的原因码。 */
    public String validateOpen(String projectCode, String envCode) {
        Project project = httpMockService.findWebSocketProject(projectCode);
        if (project == null) {
            return CLOSE_NO_PROJECT;
        }
        Environment environment = projectService.findEnvironment(project.getId(), envCode)
                .orElse(null);
        if (environment == null) {
            return CLOSE_NO_ENV;
        }
        if (environment.isProduction()) {
            return CLOSE_PRODUCTION;
        }
        return null;
    }

    /**
     * 处理一条文本消息：返回应回发的文本（未命中规则时为原样回显）。规则命中即写调用日志。
     */
    public String onTextMessage(String projectCode, String envCode, String path, String message) {
        long startedAt = System.nanoTime();
        String target = "WS " + path;
        if (message.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES) {
            return null;
        }
        Project project = httpMockService.findWebSocketProject(projectCode);
        Environment environment = project == null ? null
                : projectService.findEnvironment(project.getId(), envCode).orElse(null);
        if (project == null || environment == null) {
            return message;
        }
        HttpMockRule rule = httpMockService.matchWebSocketRule(project, environment, path);
        String reply;
        if (rule == null) {
            reply = message;
            logService.recordDetailed(project.getId(), environment.getCode(), "WS", target,
                    false, null, null, "NO_RULE",
                    "WS message " + message.length() + " chars", "{}",
                    LogSanitizer.body(null, message.getBytes(StandardCharsets.UTF_8)),
                    "WS 未命中规则：原样回显（echo）", elapsedMs(startedAt),
                    "WS", path, null, null);
            return reply;
        }
        String rendered = templateRenderer.render(
                rule.getResponseBody() == null ? "" : rule.getResponseBody(),
                httpMockService.webSocketTemplateContext(path, message), null);
        logService.recordDetailed(project.getId(), environment.getCode(), "WS", target,
                true, rule.getId(), rule.getName(), null,
                "WS message " + message.length() + " chars", "{}",
                LogSanitizer.body(null, message.getBytes(StandardCharsets.UTF_8)),
                "WS 回复：「" + snippet(rendered) + "」（规则 " + rule.getName() + "）",
                elapsedMs(startedAt), "WS", path, null, null);
        return rendered;
    }

    private static String snippet(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= 120 ? oneLine : oneLine.substring(0, 120) + "…";
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000);
    }

    /** 环境编码只收 URL 段（WS 握手带不了自定义头），统一大写无关。 */
    public static String normalizeEnv(String raw) {
        return raw == null ? null : raw.trim().toLowerCase(Locale.ROOT);
    }
}
