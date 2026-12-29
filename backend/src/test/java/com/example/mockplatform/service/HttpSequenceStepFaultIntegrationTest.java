package com.example.mockplatform.service;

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

/**
 * Per-step fault injection for stateful response sequences: a step may declare its own timeout /
 * reset, an explicit {@code none} step must answer normally even while the rule itself is faulted,
 * and a step without a fault setting must keep inheriting the rule-level fault. Like the rule-level
 * tests these run against a real socket, because only a real connection shows the promised body
 * never arrives.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:seq-step-fault;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class HttpSequenceStepFaultIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private com.example.mockplatform.repository.HttpMockRuleRepository ruleRepository;
    @Autowired
    private LogService logService;

    @Test
    void eachStepCarriesItsOwnFaultAndLoopKeepsRotating() throws IOException {
        Project project = project("SEQFAULTA");
        httpRuleService.create(project.getId(), rule("/pay/step", null,
                new ResponseSequence(ResponseSequence.MODE_LOOP, List.of(
                        new ResponseStep(200, "application/json", "{\"state\":\"ok\"}", null, null,
                                null, null),
                        new ResponseStep(500, "application/json", "{\"state\":\"dead\"}", null, null,
                                null, new FaultInjection("reset", null)),
                        new ResponseStep(503, "application/json", "{\"state\":\"cold\"}", null, null,
                                null, new FaultInjection("timeout", 1000))))));

        // Step 1: no rule fault, no step fault — a complete answer, nothing truncated.
        RawResponse first = call(project, "/pay/step");
        assertThat(first.header("x-mock-sequence-step")).isEqualTo("1");
        assertThat(first.header("x-mock-fault")).isNull();
        assertThat(new String(first.body, StandardCharsets.UTF_8)).contains("ok");
        assertThat(first.truncated()).isFalse();

        // Step 2: the step's own reset breaks the connection; the rule itself never had a fault.
        RawResponse second = call(project, "/pay/step");
        assertThat(second.header("x-mock-sequence-step")).isEqualTo("2");
        assertThat(second.header("x-mock-fault")).isEqualTo("reset");
        assertThat(second.header("x-mock-fault-hold-ms")).isEqualTo("0");
        assertThat(second.header("x-mock-result")).isEqualTo("HIT");
        assertThat(second.bodyLength()).isZero();
        assertThat(second.truncated()).isTrue();
        assertThat(second.elapsedMs()).isLessThan(3000);

        // Step 3: the step's timeout holds first, then breaks — held, not immediate.
        RawResponse third = call(project, "/pay/step");
        assertThat(third.header("x-mock-sequence-step")).isEqualTo("3");
        assertThat(third.header("x-mock-fault")).isEqualTo("timeout");
        assertThat(third.header("x-mock-fault-hold-ms")).isEqualTo("1000");
        assertThat(third.elapsedMs()).isGreaterThanOrEqualTo(900);
        assertThat(third.truncated()).isTrue();

        // Loop wraps: step 1 answers in full again, so the fault does not stick to the rule.
        RawResponse fourth = call(project, "/pay/step");
        assertThat(fourth.header("x-mock-sequence-step")).isEqualTo("1");
        assertThat(fourth.header("x-mock-fault")).isNull();
        assertThat(new String(fourth.body, StandardCharsets.UTF_8)).contains("ok");
        assertThat(fourth.truncated()).isFalse();
    }

    @Test
    void explicitNoneStepAnswersWhileTheRuleStaysFaulted() throws IOException {
        Project project = project("SEQFAULTB");
        // Rule-level timeout: without step settings every call would hang then break.
        httpRuleService.create(project.getId(), rule("/pay/mixed",
                new FaultInjection("timeout", 1000),
                new ResponseSequence(ResponseSequence.MODE_LOOP, List.of(
                        new ResponseStep(500, "application/json", "{\"state\":\"boom\"}", null, null,
                                null, new FaultInjection("reset", null)),
                        new ResponseStep(200, "application/json", "{\"state\":\"sprint\"}", null, null,
                                null, new FaultInjection("none", null)),
                        // 204 would carry no body at all, so the inherited timeout gets nothing to
                        // promise; use a bodyful step to prove the truncation contract.
                        new ResponseStep(503, "application/json", "{\"state\":\"cold\"}", null, null,
                                null, null)))));

        // Step 1 overrides the rule's timeout with its own reset (immediate, hold 0).
        RawResponse first = call(project, "/pay/mixed");
        assertThat(first.header("x-mock-sequence-step")).isEqualTo("1");
        assertThat(first.header("x-mock-fault")).isEqualTo("reset");
        assertThat(first.header("x-mock-fault-hold-ms")).isEqualTo("0");
        assertThat(first.truncated()).isTrue();

        // Step 2 says "none": the caller gets the full body even though the rule carries a fault.
        RawResponse second = call(project, "/pay/mixed");
        assertThat(second.header("x-mock-sequence-step")).isEqualTo("2");
        assertThat(second.header("x-mock-fault")).isNull();
        assertThat(second.statusLine).contains("200");
        assertThat(new String(second.body, StandardCharsets.UTF_8)).contains("sprint");
        assertThat(second.truncated()).isFalse();

        // Step 3 has no fault setting at all: it inherits the rule-level timeout.
        RawResponse third = call(project, "/pay/mixed");
        assertThat(third.header("x-mock-sequence-step")).isEqualTo("3");
        assertThat(third.header("x-mock-fault")).isEqualTo("timeout");
        assertThat(third.header("x-mock-fault-hold-ms")).isEqualTo("1000");
        assertThat(third.truncated()).isTrue();
    }

    @Test
    void stepFaultsRoundTripThroughTheStoredRule() {
        Project project = project("SEQFAULTC");
        HttpMockRule saved = httpRuleService.create(project.getId(), rule("/pay/stored", null,
                new ResponseSequence(ResponseSequence.MODE_LAST, List.of(
                        new ResponseStep(200, "application/json", "{}", null, null, null,
                                new FaultInjection("timeout", 1500)),
                        new ResponseStep(200, "application/json", "{}", null, null, null,
                                new FaultInjection("none", null))))));
        HttpMockRule reloaded = ruleRepository.findById(saved.getId()).orElseThrow();
        assertThat(reloaded.getResponseSequence().steps().get(0).faultInjection())
                .isEqualTo(new FaultInjection("timeout", 1500));
        // An explicit none survives storage instead of collapsing into "inherit the rule".
        assertThat(reloaded.getResponseSequence().steps().get(1).faultInjection())
                .isEqualTo(new FaultInjection("none", null));
    }

    @Test
    void invocationLogLabelsTheStepFaultNotTheRuleDefault() throws IOException {
        Project project = project("SEQFAULTD");
        httpRuleService.create(project.getId(), rule("/pay/logged", null,
                new ResponseSequence(ResponseSequence.MODE_LAST, List.of(
                        new ResponseStep(500, "application/json", "{\"state\":\"dead\"}", null, null,
                                null, new FaultInjection("reset", null))))));

        call(project, "/pay/logged");

        List<InvocationLog> logs = logService.query(project.getId(), "HTTP", null, null, null, 0, 20)
                .getContent();
        assertThat(logs).hasSize(1);
        // Same 000 contract as rule-level faults: the caller never received a usable status.
        assertThat(logs.get(0).getResponseSummary())
                .startsWith("000 ")
                .contains("mock 故障注入「连接断开」");
    }

    private HttpRuleRequest rule(String path, FaultInjection ruleFault, ResponseSequence sequence) {
        return new HttpRuleRequest("seq-step-fault", path, "GET", null, null, "NONE", null, 200,
                "application/json", "{\"base\":true}", null, 0, 0, true, null, null, true,
                null, null, null, sequence, null, ruleFault);
    }

    private Project project(String code) {
        return projectService.create(new ProjectRequest(code + System.nanoTime(), "seq fault test", null));
    }

    /** Bare-socket HTTP/1.1 client: same evidence contract as the rule-level fault tests. */
    private RawResponse call(Project project, String path) throws IOException {
        long startedAt = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(8000);
            String request = "GET /mock/" + project.getCode() + path + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "X-Mock-Env: default\r\n"
                    + "Accept: */*\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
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

        int bodyLength() {
            return body.length;
        }

        /** The server promised more bytes than it ever sent — a caller sees a truncated reply. */
        boolean truncated() {
            String value = headers.get("content-length");
            int declared = value == null ? -1 : Integer.parseInt(value);
            return !cleanEnd || (declared >= 0 && body.length < declared);
        }
    }
}
