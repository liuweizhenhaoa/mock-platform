package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fault injection has to be proven on a real socket: MockMvc commits nothing, so only an actual
 * connection shows that the caller receives the status line plus evidence headers and then a
 * truncated body. These tests also pin the placement of the fault — after matching, Case selection,
 * the sequence step reservation and {@code delayMs}, immediately before the response leaves.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:fault-injection;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class HttpFaultInjectionIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private ResponseSequenceService responseSequenceService;
    @Autowired
    private LogService logService;

    @Test
    void resetPresetBreaksTheConnectionRightAfterTheEvidenceHeaders() throws IOException {
        Project project = project("FAULTRESET");
        httpRuleService.create(project.getId(), rule("reset", "/pay/reset", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("reset", 42000)));

        RawResponse response = call("GET", "/mock/" + project.getCode() + "/pay/reset", Map.of());

        // The rule did hit: the status line and the evidence headers are on the wire.
        assertThat(response.statusLine).contains("200");
        assertThat(response.header("x-mock-result")).isEqualTo("HIT");
        assertThat(response.header("x-mock-fault")).isEqualTo("reset");
        // 断连没有「挂起时长」：服务端把上一档残留的数字清掉了，所以这里必须是 0。
        assertThat(response.header("x-mock-fault-hold-ms")).isEqualTo("0");
        // ...and nothing else arrives: the body was promised but never written.
        assertThat(response.declaredLength()).isGreaterThan(0);
        assertThat(response.bodyLength()).isZero();
        assertThat(response.truncated()).isTrue();
        assertThat(response.header("connection")).isEqualTo("close");
        // "immediately" is part of the contract, otherwise timeout and reset would be the same preset.
        assertThat(response.elapsedMs()).isLessThan(3000);
    }

    @Test
    void timeoutPresetHoldsTheCallerBeforeBreakingTheConnection() throws IOException {
        Project project = project("FAULTTIMEOUT");
        httpRuleService.create(project.getId(), rule("timeout", "/pay/timeout", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("timeout", 1200)));

        RawResponse response = call("GET", "/mock/" + project.getCode() + "/pay/timeout", Map.of());

        assertThat(response.elapsedMs()).isGreaterThanOrEqualTo(1000);
        assertThat(response.header("x-mock-fault")).isEqualTo("timeout");
        assertThat(response.header("x-mock-fault-hold-ms")).isEqualTo("1200");
        assertThat(response.header("x-mock-result")).isEqualTo("HIT");
        assertThat(response.bodyLength()).isZero();
        assertThat(response.truncated()).isTrue();
    }

    @Test
    void slowDelayStillAnswersInFullSoTheThreePresetsStayDistinct() throws IOException {
        Project project = project("FAULTSLOW");
        httpRuleService.create(project.getId(), rule("slow", "/pay/slow", 200,
                "{\"order\":\"created\"}", 700, null));

        RawResponse response = call("GET", "/mock/" + project.getCode() + "/pay/slow", Map.of());

        assertThat(response.elapsedMs()).isGreaterThanOrEqualTo(600);
        assertThat(new String(response.body, StandardCharsets.UTF_8)).contains("created");
        assertThat(response.truncated()).isFalse();
        assertThat(response.header("x-mock-delay-ms")).isEqualTo("700");
        assertThat(response.header("x-mock-fault")).isNull();
    }

    @Test
    void normalPresetAndUnmatchedRequestsKeepAnsweringExactlyAsBefore() throws IOException {
        Project project = project("FAULTNONE");
        httpRuleService.create(project.getId(), rule("plain", "/pay/plain", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("none", 5000)));

        RawResponse hit = call("GET", "/mock/" + project.getCode() + "/pay/plain", Map.of());
        assertThat(hit.truncated()).isFalse();
        assertThat(hit.header("x-mock-fault")).isNull();
        assertThat(new String(hit.body, StandardCharsets.UTF_8)).isEqualTo("{\"order\":\"created\"}");

        // A path no rule covers must not inherit anything from the neighbouring fault rule.
        RawResponse miss = call("GET", "/mock/" + project.getCode() + "/pay/other", Map.of());
        assertThat(miss.statusLine).contains("404");
        assertThat(miss.header("x-mock-result")).isEqualTo("MISS");
        assertThat(miss.header("x-mock-fault")).isNull();
        assertThat(miss.truncated()).isFalse();
    }

    @Test
    void faultsCooperateWithCaseSelectionAndAdvanceTheResponseSequence() throws IOException {
        Project project = project("FAULTSEQ");
        HttpMockRule rule = httpRuleService.create(project.getId(), new HttpRuleRequest(
                "seq-fault", "/pay/seq", "GET", Map.of("X-Mock-Case", "boom"), null, "NONE", null,
                200, "application/json", "{\"state\":\"default\"}", null, 0, 0, true, null, null, true,
                null, null, null,
                new ResponseSequence(ResponseSequence.MODE_LOOP, List.of(
                        new ResponseStep(200, "application/json", "{\"state\":\"first\"}", null, null, null),
                        new ResponseStep(500, "application/json", "{\"state\":\"second\"}", null, null, null))),
                null, new FaultInjection("reset", null)));

        // The caller never sees a body, yet the sequence still consumed a step per call: the fault
        // breaks the connection, it does not rewind the rule.
        RawResponse first = call("GET", "/mock/" + project.getCode() + "/pay/seq",
                Map.of("X-Mock-Case", "boom"));
        assertThat(first.header("x-mock-fault")).isEqualTo("reset");
        assertThat(first.header("x-mock-case")).isEqualTo("boom");
        assertThat(first.header("x-mock-sequence-step")).isEqualTo("1");
        assertThat(first.header("x-mock-sequence-calls")).isEqualTo("1");
        assertThat(first.bodyLength()).isZero();

        RawResponse second = call("GET", "/mock/" + project.getCode() + "/pay/seq",
                Map.of("X-Mock-Case", "boom"));
        assertThat(second.header("x-mock-sequence-step")).isEqualTo("2");
        assertThat(second.header("x-mock-sequence-calls")).isEqualTo("2");
        assertThat(responseSequenceService.state(rule)).containsEntry("calls", 2L);
    }

    @Test
    void aBrokenConnectionIsVisibleInTheInvocationLogAsNoUsableStatus() throws IOException {
        Project project = project("FAULTLOG");
        httpRuleService.create(project.getId(), rule("logged", "/pay/logged", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("timeout", 1000)));

        call("GET", "/mock/" + project.getCode() + "/pay/logged", Map.of());

        List<InvocationLog> logs = logService.query(project.getId(), "HTTP", null, null, null, 0, 20)
                .getContent();
        assertThat(logs).hasSize(1);
        // 000 keeps the console status badge honest, and the wording says who broke it.
        assertThat(logs.get(0).getResponseSummary())
                .startsWith("000 ")
                .contains("mock 故障注入「超时中断」")
                .contains("响应体（19 字节）未返回")
                .contains("先挂起 1000 ms");
    }

    @Test
    void aRetryAfterAFaultIsNotReplayedAsIfItHadSucceeded() throws IOException {
        Project project = project("FAULTIDEM");
        httpRuleService.create(project.getId(), rule("idem", "/pay/idem", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("reset", null)));

        RawResponse first = call("POST", "/mock/" + project.getCode() + "/pay/idem", Map.of(
                "Idempotency-Key", "order-1",
                "Content-Type", "application/json"), "{\"n\":1}");
        assertThat(first.header("x-mock-fault")).isEqualTo("reset");

        // The claim is released, so the retry runs the rule again and breaks again instead of
        // replaying a response the caller could never read.
        RawResponse retry = call("POST", "/mock/" + project.getCode() + "/pay/idem", Map.of(
                "Idempotency-Key", "order-1",
                "Content-Type", "application/json"), "{\"n\":1}");
        assertThat(retry.header("x-mock-idempotent-replay")).isNull();
        assertThat(retry.header("x-mock-fault")).isEqualTo("reset");
        assertThat(retry.truncated()).isTrue();
    }

    @Test
    void inProcessCallsDegradToAnEmptyBodyInsteadOfHanging() {
        // The agent path has no servlet response to break, so it must still say a fault fired.
        Project project = project("FAULTAGENT");
        httpRuleService.create(project.getId(), rule("agent", "/pay/agent", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("reset", null)));

        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/mock/" + project.getCode() + "/pay/agent");
        request.addHeader("X-Mock-Env", "default");
        var response = httpMockService.handle(project.getCode(), request);

        assertThat(response.getHeaders().getFirst("X-Mock-Fault")).isEqualTo("reset");
        assertThat(response.getBody()).isEmpty();
    }

    @Test
    void illegalHoldTimesAndProductionEnvironmentsAreRejectedBeforeSaving() {
        Project project = project("FAULTGUARD");
        EnvironmentRequest dev = new EnvironmentRequest("faultdev", "Fault dev", null, false);
        Long environmentId = projectService.createEnvironment(project.getId(), dev).getId();

        assertThatThrownBy(() -> httpRuleService.create(project.getId(),
                rule("too-short", "/pay/short", 200, "{}", 0, new FaultInjection("timeout", 999))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超时挂起时长需在 1000-60000 毫秒之间");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(),
                rule("bad-mode", "/pay/bad", 200, "{}", 0, new FaultInjection("explode", null))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("故障注入只支持 none");

        // 生产环境：写故障和写响应序列走同一套规矩 —— 带着故障保存被拒，清掉故障仍可收尾。
        HttpMockRule existing = httpRuleService.create(project.getId(),
                rule("prod-fault", "/pay/prod", 200, "{}", 0, null, environmentId, true));
        assertThat(existing.getFaultInjection()).isNull();
        projectService.updateEnvironment(environmentId,
                new EnvironmentUpdateRequest("Fault dev", null, true));
        assertThatThrownBy(() -> httpRuleService.update(existing.getId(),
                rule("prod-fault", "/pay/prod", 200, "{}", 0, new FaultInjection("reset", null),
                        environmentId, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("配置故障注入");

        HttpMockRule cleaned = httpRuleService.update(existing.getId(),
                rule("prod-fault", "/pay/prod", 200, "{}", 0, null, environmentId, false));
        assertThat(cleaned.isEnabled()).isFalse();
        assertThat(cleaned.getFaultInjection()).isNull();
    }

    private HttpRuleRequest rule(String name, String path, int statusCode, String body,
                                 int delayMs, FaultInjection fault) {
        return rule(name, path, statusCode, body, delayMs, fault, null, true);
    }

    private HttpRuleRequest rule(String name, String path, int statusCode, String body,
                                 int delayMs, FaultInjection fault, Long environmentId,
                                 boolean enabled) {
        return new HttpRuleRequest(name, path, "ANY", null, null, "NONE", null, statusCode,
                "application/json", body, null, delayMs, 0, enabled, environmentId, null, true,
                null, null, null, null, null, fault);
    }

    private Project project(String code) {
        return projectService.create(new ProjectRequest(code + System.nanoTime(), "fault test", null));
    }

    /**
     * Minimal HTTP/1.1 client on a bare socket: enough to see the status line, the headers and
     * whether the promised body ever arrives, which is the whole point of these tests.
     */
    private RawResponse call(String method, String path, Map<String, String> extraHeaders)
            throws IOException {
        return call(method, path, extraHeaders, null);
    }

    private RawResponse call(String method, String path, Map<String, String> extraHeaders,
                             String body) throws IOException {
        long startedAt = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(8000);
            StringBuilder request = new StringBuilder();
            request.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                    .append("Host: 127.0.0.1:").append(port).append("\r\n")
                    .append("X-Mock-Env: default\r\n");
            extraHeaders.forEach((name, value) -> request.append(name).append(": ")
                    .append(value).append("\r\n"));
            if (body != null) {
                request.append("Content-Length: ")
                        .append(body.getBytes(StandardCharsets.UTF_8).length).append("\r\n");
            }
            request.append("Accept: */*\r\nConnection: close\r\n\r\n");
            if (body != null) {
                request.append(body);
            }
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();

            InputStream in = socket.getInputStream();
            String statusLine = readLine(in);
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int separator = line.indexOf(':');
                if (separator > 0) {
                    headers.put(line.substring(0, separator).trim().toLowerCase(Locale.ROOT),
                            line.substring(separator + 1).trim());
                }
            }
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            boolean cleanEnd = true;
            try {
                int read;
                while ((read = in.read(chunk)) != -1) {
                    received.write(chunk, 0, read);
                }
            } catch (IOException e) {
                // A reset can surface as an early EOF or as a read error; both mean "no body".
                cleanEnd = false;
            }
            long elapsed = (System.nanoTime() - startedAt) / 1_000_000;
            return new RawResponse(statusLine, headers, received.toByteArray(), cleanEnd, elapsed);
        }
    }

    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int current;
        while ((current = in.read()) != -1) {
            if (current == '\n') {
                break;
            }
            if (current != '\r') {
                buffer.write(current);
            }
        }
        if (current == -1 && buffer.size() == 0) {
            return null;
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private record RawResponse(String statusLine, Map<String, String> headers, byte[] body,
                               boolean cleanEnd, long elapsedMs) {

        String header(String name) {
            return headers.get(name);
        }

        int declaredLength() {
            String value = headers.get("content-length");
            return value == null ? -1 : Integer.parseInt(value);
        }

        int bodyLength() {
            return body.length;
        }

        /** The server promised more bytes than it ever sent — a caller sees a truncated reply. */
        boolean truncated() {
            int declared = declaredLength();
            return !cleanEnd || (declared >= 0 && body.length < declared);
        }
    }
}
