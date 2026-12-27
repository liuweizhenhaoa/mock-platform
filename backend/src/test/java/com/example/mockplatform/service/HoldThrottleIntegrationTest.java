package com.example.mockplatform.service;

import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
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
 * 护栏在真实挂起链路上的效果（mock.fault.hold-max-concurrent=1）：限内的慢响应 / 超时挂起
 * 行为与不设护栏时完全一致；并发超限的那一路不排队，超时故障立即掐断、慢响应立即完整作答，
 * 并且响应头 X-Mock-Hold-Throttled 与调用日志都明说被跳过（故障日志行仍以 000 前缀开头，
 * R5 的「只看故障」过滤不会漏）。测完名额必须归零。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:hold-throttle;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.fault.hold-max-concurrent=1"
})
class HoldThrottleIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HoldConcurrencyGuard guard;
    @Autowired
    private LogService logService;

    private Project project(String prefix) {
        return projectService.create(new ProjectRequest(prefix + System.nanoTime(), "throttle test", null));
    }

    private HttpRuleRequest rule(String name, String path, int delayMs, FaultInjection fault) {
        return new HttpRuleRequest(name, path, "ANY", null, null, "NONE", null, 200,
                "application/json", "{\"order\":\"created\"}", null, delayMs, 0, true, null, null,
                true, null, null, null, null, null, fault);
    }

    private void awaitHoldAcquired() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (guard.inFlight() < 1 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(guard.inFlight()).isEqualTo(1);
    }

    @Test
    void secondConcurrentTimeoutIsCutImmediatelyAndSaysSo() throws Exception {
        Project project = project("THROTTLETO");
        httpRuleService.create(project.getId(),
                rule("slow-break", "/pay/slow-break", 0, new FaultInjection("timeout", 7000)));

        RawResponse[] holder = new RawResponse[1];
        Thread first = new Thread(() -> {
            try {
                holder[0] = call(project.getCode(), "/pay/slow-break");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        first.start();
        awaitHoldAcquired();

        RawResponse throttled = call(project.getCode(), "/pay/slow-break");
        // 超限的一路没有排队等 7 秒：故障照旧掐断，但立即断开。
        assertThat(throttled.elapsedMs()).isLessThan(2000);
        assertThat(throttled.header("x-mock-fault")).isEqualTo("timeout");
        assertThat(throttled.header("x-mock-hold-throttled")).isEqualTo("timeout");
        assertThat(throttled.truncated()).isTrue();
        first.join(20_000);
        assertThat(first.isAlive()).isFalse();

        // 限内的一路完全保持原行为：真挂起满 7 秒，没有任何「跳过」痕迹。
        assertThat(holder[0].elapsedMs()).isGreaterThanOrEqualTo(6500);
        assertThat(holder[0].header("x-mock-hold-throttled")).isNull();
        assertThat(holder[0].header("x-mock-fault-hold-ms")).isEqualTo("7000");

        List<InvocationLog> logs = logService.query(project.getId(), "HTTP", null, null, null, 0, 20)
                .getContent();
        assertThat(logs).hasSize(2);
        assertThat(logs).anySatisfy(entry -> assertThat(entry.getResponseSummary())
                .startsWith("000 ")
                .contains("mock 故障注入")
                .contains("挂起并发已达上限、未挂起直接断开"));
        assertThat(logs).anySatisfy(entry -> assertThat(entry.getResponseSummary())
                .startsWith("000 ")
                .contains("先挂起 7000 ms"));
        assertThat(guard.inFlight()).isZero();
    }

    @Test
    void secondConcurrentSlowResponseAnswersInFullWithoutTheDelay() throws Exception {
        Project project = project("THROTTLEDELAY");
        httpRuleService.create(project.getId(), rule("slow", "/pay/slow", 4000, null));

        RawResponse[] holder = new RawResponse[1];
        Thread first = new Thread(() -> {
            try {
                holder[0] = call(project.getCode(), "/pay/slow");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        first.start();
        awaitHoldAcquired();

        RawResponse throttled = call(project.getCode(), "/pay/slow");
        assertThat(throttled.elapsedMs()).isLessThan(1500);
        assertThat(throttled.header("x-mock-hold-throttled")).isEqualTo("delay");
        assertThat(throttled.header("x-mock-delay-ms")).isEqualTo("4000");
        assertThat(throttled.truncated()).isFalse();
        assertThat(new String(throttled.body, StandardCharsets.UTF_8)).contains("created");
        first.join(20_000);
        assertThat(holder[0].elapsedMs()).isGreaterThanOrEqualTo(3800);
        assertThat(holder[0].header("x-mock-hold-throttled")).isNull();

        List<InvocationLog> logs = logService.query(project.getId(), "HTTP", null, null, null, 0, 20)
                .getContent();
        assertThat(logs).anySatisfy(entry -> assertThat(entry.getResponseSummary())
                .contains("护栏跳过 4000 ms 挂起"));
        assertThat(logs).anySatisfy(entry -> assertThat(entry.getResponseSummary())
                .doesNotContain("护栏跳过"));
        assertThat(guard.inFlight()).isZero();
    }

    @Test
    void slowPlusTimeoutBothSkippedReportsCombinedEvidence() throws Exception {
        Project project = project("THROTTLEBOTH");
        httpRuleService.create(project.getId(),
                rule("both", "/pay/both", 6000, new FaultInjection("timeout", 1000)));

        RawResponse[] holder = new RawResponse[1];
        Thread first = new Thread(() -> {
            try {
                holder[0] = call(project.getCode(), "/pay/both");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        first.start();
        awaitHoldAcquired();

        RawResponse throttled = call(project.getCode(), "/pay/both");
        assertThat(throttled.elapsedMs()).isLessThan(2000);
        assertThat(throttled.header("x-mock-hold-throttled")).isEqualTo("delay+timeout");
        assertThat(throttled.truncated()).isTrue();
        first.join(20_000);
        // 限内的一路两段挂起都完整执行（6s 慢响应 + 1s 超时挂起）。
        assertThat(holder[0].elapsedMs()).isGreaterThanOrEqualTo(6500);
        assertThat(holder[0].header("x-mock-hold-throttled")).isNull();
        assertThat(guard.inFlight()).isZero();
    }

    // ----------------------------------------------------------------- raw socket client

    private RawResponse call(String projectCode, String path) throws IOException {
        long startedAt = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(20000);
            String request = "GET " + "/mock/" + projectCode + path + " HTTP/1.1\r\n"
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

        /** 服务端承诺了 body 却没发完（或读断）= 调用方看到的是截断响应。 */
        boolean truncated() {
            String value = headers.get("content-length");
            if (!cleanEnd) {
                return true;
            }
            return value != null && body.length < Integer.parseInt(value);
        }
    }
}
