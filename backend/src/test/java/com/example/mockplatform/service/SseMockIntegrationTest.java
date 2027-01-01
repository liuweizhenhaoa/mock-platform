package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSE 流式 mock（R42）：Content-Type 为 text/event-stream 的规则按空行切块逐帧渲染、逐帧 flush
 * 流式写出；X-Mock-Sse-Count / X-Mock-Sse-Interval 控制事件数与间隔；无字段前缀的块自动包成
 * data: 帧；{{seq}} 每帧递增；无 servlet 通道时折叠为单帧应答；故障注入优先于流。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:sse-mock;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class SseMockIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;

    @Test
    void streamsCountEventsWithIntervalAndDataPrefixWrapping() throws Exception {
        Project project = project("SSEWRAP");
        httpRuleService.create(project.getId(), request(project, "/sse", "text/event-stream",
                "{ \"step\": {{seq}} }\n\n{ \"step\": {{seq}} }\n\n{ \"step\": {{seq}} }",
                headers(Map.of("X-Mock-Sse-Count", "4", "X-Mock-Sse-Interval", "50"))));

        MockHttpServletResponse servlet = new MockHttpServletResponse();
        long started = System.nanoTime();
        ResponseEntity<byte[]> result = hit(project, "/sse", servlet);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody()).isNull();
        assertThat(servlet.getStatus()).isEqualTo(200);
        assertThat(servlet.getContentType()).contains("text/event-stream");
        assertThat(servlet.getHeader("X-Mock-Result")).isEqualTo("HIT");
        assertThat(servlet.getHeader("X-Mock-Sse-Count")).isEqualTo("4");
        assertThat(servlet.getHeader("X-Mock-Sse-Interval")).isEqualTo("50");
        String content = servlet.getContentAsString(StandardCharsets.UTF_8);
        // 4 帧循环取模：帧模板 3 个，第 4 帧回到第一帧
        assertThat(content.split("\n\n")).hasSize(4);
        assertThat(content).contains("data: { \"step\": ");
        // 无字段前缀的块被包成 data: 帧；seq 是进程级计数，逐帧应连续递增
        java.util.List<Integer> steps = new java.util.ArrayList<>();
        for (String line : content.split("\n")) {
            if (line.startsWith("data: {")) {
                steps.add(Integer.parseInt(line.replaceAll("[^0-9]", "")));
            }
        }
        assertThat(steps).hasSize(4);
        for (int i = 1; i < steps.size(); i++) {
            assertThat(steps.get(i)).isEqualTo(steps.get(i - 1) + 1);
        }
        // 3 次间隔 × 50ms：流式至少花掉约一个间隔的时间
        assertThat(elapsedMs).isGreaterThanOrEqualTo(50);
    }

    @Test
    void defaultsToBlockCountAndKeepsPrefixedFramesUntouched() throws Exception {
        Project project = project("SSEDEF");
        httpRuleService.create(project.getId(), request(project, "/sse", "text/event-stream",
                "event: start\ndata: begin\n\nid: 2\ndata: {{seq}}", null));

        MockHttpServletResponse servlet = new MockHttpServletResponse();
        ResponseEntity<byte[]> result = hit(project, "/sse", servlet);
        assertThat(result.getStatusCode().value()).isEqualTo(200);

        String content = servlet.getContentAsString(StandardCharsets.UTF_8);
        // 缺省事件数 = 体里的块数（2），已有 SSE 字段的块不做 data: 包装
        assertThat(content.split("\n\n")).hasSize(2);
        assertThat(content).startsWith("event: start\ndata: begin\n\n");
        // {{seq}} 是进程级计数，帧内取到的具体值取决于此前请求量，只断言已渲染为数字
        assertThat(content).matches("(?s).*id: 2\ndata: \\d+\n\n.*");
        assertThat(servlet.getHeader("X-Mock-Sse-Count")).isEqualTo("2");
        assertThat(servlet.getHeader("X-Mock-Sse-Interval")).isEqualTo("200");
    }

    @Test
    void nonSseContentTypeStaysSingleShot() throws Exception {
        Project project = project("SSEOFF");
        httpRuleService.create(project.getId(), request(project, "/plain", "application/json",
                "{\"a\":1}\n\n{\"b\":2}", null));
        MockHttpServletResponse servlet = new MockHttpServletResponse();
        ResponseEntity<byte[]> result = hit(project, "/plain", servlet);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody()).isNotNull();
        assertThat(new String(result.getBody(), StandardCharsets.UTF_8)).contains("\n\n");
        assertThat(servlet.getHeader("X-Mock-Sse-Count")).isNull();
    }

    @Test
    void noServletConnectionFoldsToFirstFrame() throws Exception {
        Project project = project("SSEFOLD");
        httpRuleService.create(project.getId(), request(project, "/sse", "text/event-stream",
                "data: first\n\ndata: second",
                headers(Map.of("X-Mock-Sse-Count", "3"))));

        ResponseEntity<byte[]> result = hit(project, "/sse", null);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getHeaders().getFirst("X-Mock-Sse-Folded")).isEqualTo("true");
        String body = new String(result.getBody(), StandardCharsets.UTF_8);
        assertThat(body).isEqualTo("data: first\n\n");
    }

    // ------------------------------------------------------------------ helpers

    private HttpRuleRequest request(Project project, String path, String contentType,
                                    String responseBody, Map<String, java.util.List<String>> headers) {
        return new HttpRuleRequest("sse-" + path, path, "GET", null, null,
                "NONE", null, 200, contentType, responseBody,
                headers, 0, 0, true, null, null, true, null, null, null, null, null);
    }

    private Map<String, java.util.List<String>> headers(Map<String, String> single) {
        Map<String, java.util.List<String>> map = new LinkedHashMap<>();
        single.forEach((k, v) -> map.put(k, java.util.List.of(v)));
        return map;
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private ResponseEntity<byte[]> hit(Project project, String path,
                                       MockHttpServletResponse servletResponse) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        return httpMockService.handle(project.getCode(), request, servletResponse);
    }
}
