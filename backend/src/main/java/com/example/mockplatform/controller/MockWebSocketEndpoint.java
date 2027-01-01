package com.example.mockplatform.controller;

import com.example.mockplatform.service.WebSocketMockBridge;
import jakarta.websocket.CloseReason;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * WebSocket mock 入口（R43）：{@code /mock-ws/{projectCode}/{env}?path=/room/1}。浏览器
 * WebSocket 握手带不了自定义头，环境编码走 URL 段（与 /mock 的 X-Mock-Env 对应）；mock 路径
 * 走查询参数（WS 的 URI 模板不支持跨斜杠段）。规则匹配与回复渲染全部委托 {@link WebSocketMockBridge}。
 */
@Component
@ServerEndpoint("/mock-ws/{projectCode}/{env}")
public class MockWebSocketEndpoint {

    @OnOpen
    public void onOpen(Session session,
                       @PathParam("projectCode") String projectCode,
                       @PathParam("env") String env) {
        String reason = WebSocketMockBridge.get().validateOpen(projectCode, env);
        if (reason != null) {
            try {
                session.close(new CloseReason(CloseReason.CloseCodes.CANNOT_ACCEPT, reason));
            } catch (Exception ignored) {
                // 连接可能已被对端关闭
            }
        }
    }

    @OnMessage
    public String onTextMessage(String message, Session session,
                                @PathParam("projectCode") String projectCode,
                                @PathParam("env") String env) {
        String path = wsPath(session);
        String reply = WebSocketMockBridge.get()
                .onTextMessage(projectCode, env, path, message);
        if (reply == null) {
            try {
                session.close(new CloseReason(CloseReason.CloseCodes.TOO_BIG,
                        WebSocketMockBridge.CLOSE_TOO_LARGE));
            } catch (Exception ignored) {
                // 同上
            }
            return null;
        }
        return reply;
    }

    /** mock 路径来自查询参数（缺省空串）；WS 的 URI 模板段不含斜杠，子路径规则只能走这里。 */
    static String wsPath(Session session) {
        java.util.List<String> values = session.getRequestParameterMap().get("path");
        String raw = values == null || values.isEmpty() ? "" : values.get(0).trim();
        if (raw.isEmpty()) {
            return "/";
        }
        return raw.startsWith("/") ? raw : "/" + raw;
    }

    @OnMessage
    public void onBinaryMessage(ByteBuffer message, Session session) {
        // 二进制消息原样回显（v1 不做模板渲染）。
        session.getAsyncRemote().sendBinary(message);
    }

    @OnClose
    public void onClose(Session session) {
        // 无状态会话：无需清理
    }

    @OnError
    public void onError(Session session, Throwable throwable) {
        try {
            session.close(new CloseReason(CloseReason.CloseCodes.UNEXPECTED_CONDITION,
                    "MOCK_WS_ERROR"));
        } catch (Exception ignored) {
            // 同上
        }
    }
}
