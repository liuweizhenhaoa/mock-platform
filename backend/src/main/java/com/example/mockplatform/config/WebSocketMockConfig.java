package com.example.mockplatform.config;

import com.example.mockplatform.controller.MockWebSocketEndpoint;
import jakarta.servlet.ServletContext;
import jakarta.websocket.server.ServerContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * WebSocket mock 注册（R43）：不加 spring-boot-starter-websocket，直接用 spring-boot-starter-web
 * 自带的 tomcat-embed-websocket —— 从 ServletContext 取 {@link ServerContainer} 手工注册端点。
 *
 * <p>注册时机：Tomcat 的 WsSci 在容器启动过程中才写入 {@code jakarta.websocket.server.ServerContainer}
 * 属性，ServletContextInitializer 回调阶段取不到；因此先借 ServletContextInitializer 捕获
 * ServletContext，再到 ContextRefreshedEvent（内嵌容器已就绪）里注册——Tomcat 支持启动后
 * 动态 addEndpoint。WS 通道只服务 /mock-ws/**，与 HTTP /mock/** 互不影响。</p>
 */
@Configuration
public class WebSocketMockConfig implements ApplicationListener<ApplicationEvent> {

    private static final Logger log = LoggerFactory.getLogger(WebSocketMockConfig.class);
    private static final String SERVER_CONTAINER_ATTRIBUTE = "jakarta.websocket.server.ServerContainer";

    /** 借 ServletContextInitializer 捕获 ServletContext 供后续注册使用。 */
    static volatile ServletContext capturedContext;
    private volatile boolean registered;

    @Bean
    public ServletContextInitializer mockWebSocketCapture() {
        return servletContext -> capturedContext = servletContext;
    }

    @Override
    public void onApplicationEvent(ApplicationEvent event) {
        if (registered || !(event instanceof ContextRefreshedEvent)) {
            return;
        }
        ServletContext servletContext = capturedContext;
        if (servletContext == null) {
            return;
        }
        try {
            ServerContainer container = (ServerContainer) servletContext
                    .getAttribute(SERVER_CONTAINER_ATTRIBUTE);
            if (container == null) {
                log.warn("WebSocket mock 未启用：ServerContainer 属性不可用");
                return;
            }
            container.addEndpoint(MockWebSocketEndpoint.class);
            // 容器默认文本缓冲仅 8KB；调到 128KB，让 64KB 上限由 mock 桥自己判定（返回 1009 + 明确原因）。
            container.setDefaultMaxTextMessageBufferSize(Integer.getInteger(
                    "mock.websocket.buffer-bytes", 128 * 1024));
            container.setDefaultMaxBinaryMessageBufferSize(Integer.getInteger(
                    "mock.websocket.buffer-bytes", 128 * 1024));
            registered = true;
            log.info("WebSocket mock 已注册：/mock-ws/{{projectCode}}/{{env}}?path=/room/1");
        } catch (Exception e) {
            log.warn("WebSocket mock 注册失败：{}", e.getMessage());
        }
    }
}
