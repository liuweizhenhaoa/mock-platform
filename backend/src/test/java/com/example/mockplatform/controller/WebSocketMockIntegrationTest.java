package com.example.mockplatform.controller;

import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WebSocket mock（R43）：/mock-ws/{projectCode}/{env}/{path} —— 未命中规则原样回显；命中
 * 「ANY 方法 + 路径匹配」规则时把规则响应体当消息模板渲染（{{request.body}} 为收到的消息）；
 * 生产环境连接在打开时被拒；未知项目/环境同样拒开；通配路径规则可覆盖子路径。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:ws-mock;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class WebSocketMockIntegrationTest {

    @LocalServerPort
    private int port;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;

    @Test
    void echoWhenNoRuleMatchesAndTemplateReplyWhenRuleHits() throws Exception {
        Project project = project("WSECHO");
        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "ws-chat", "/chat", "ANY", null, null,
                "NONE", null, 200, "text/plain", "reply:{\"echo\":{{request.body}}}",
                null, 0, 0, true, null, null, true, null, null, null, null, null));

        try (Socket socket = new Socket()) {
            socket.open(wsUri(project.getCode(), "default", "chat"));
            socket.send("hello");
            assertThat(socket.next(5)).isEqualTo("reply:{\"echo\":hello}");
            socket.send("again");
            assertThat(socket.next(5)).isEqualTo("reply:{\"echo\":again}");
        }

        // 未命中规则的路径：原样回显
        try (Socket socket = new Socket()) {
            socket.open(wsUri(project.getCode(), "default", "other"));
            socket.send("ping");
            assertThat(socket.next(5)).isEqualTo("ping");
        }
    }

    @Test
    void wildcardPathRuleCoversSubPaths() throws Exception {
        Project project = project("WSWILD");
        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "ws-wild", "/room/**", "GET", null, null,
                "NONE", null, 200, "text/plain", "room-{{request.body}}",
                null, 0, 0, true, null, null, true, null, null, null, null, null));

        try (Socket socket = new Socket()) {
            socket.open(wsUri(project.getCode(), "default", "room/1"));
            socket.send("hi");
            assertThat(socket.next(5)).isEqualTo("room-hi");
        }
    }

    @Test
    void unknownProjectAndProductionEnvAreRejectedOnOpen() throws Exception {
        try (Socket socket = new Socket()) {
            socket.open(URI.create(wsBase() + "mock-ws/no-such-project/default"));
            assertThat(socket.closedByServer(5)).isTrue();
        }
        Project project = project("WSPROD");
        projectService.createEnvironment(project.getId(),
                new com.example.mockplatform.dto.EnvironmentRequest("prodrun", "prod", null, true));
        try (Socket socket = new Socket()) {
            socket.open(wsUri(project.getCode(), "prodrun", "chat"));
            assertThat(socket.closedByServer(5)).isTrue();
        }
    }

    // ------------------------------------------------------------------ helpers

    private String wsBase() {
        return "ws://127.0.0.1:" + port + "/";
    }

    private URI wsUri(String projectCode, String env, String path) {
        return URI.create(wsBase() + "mock-ws/" + projectCode + "/" + env
                + "?path=" + java.net.URLEncoder.encode(path, java.nio.charset.StandardCharsets.UTF_8));
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    /** JDK 内建 WebSocket 的同步化封装。 */
    private static final class Socket implements AutoCloseable, WebSocket.Listener {
        private final HttpClient client = HttpClient.newHttpClient();
        private final LinkedBlockingQueue<String> incoming = new LinkedBlockingQueue<>();
        private volatile boolean closedByServer = false;
        private volatile WebSocket ws;
        private final StringBuilder partial = new StringBuilder();

        void open(URI uri) throws Exception {
            ws = client.newWebSocketBuilder().buildAsync(uri, this).join();
        }

        void send(String text) {
            ws.sendText(text, true).join();
        }

        String next(int seconds) throws InterruptedException {
            return incoming.poll(seconds, TimeUnit.SECONDS);
        }

        boolean closedByServer(int seconds) throws InterruptedException {
            long deadline = System.currentTimeMillis() + seconds * 1000L;
            while (System.currentTimeMillis() < deadline) {
                if (closedByServer) {
                    return true;
                }
                Thread.sleep(100);
            }
            return closedByServer;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                incoming.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closedByServer = statusCode != 1000;
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closedByServer = true;
        }

        @Override
        public void close() {
            if (ws != null) {
                try {
                    ws.sendClose(1000, "done").join();
                } catch (Exception ignored) {
                    // 已关闭
                }
            }
        }
    }
}
