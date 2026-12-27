package com.example.mockplatform.service;

import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.security.ProjectGuard;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Log replay for every loggable call type, built on the existing engines so the evidence chain
 * stays identical to live traffic:
 *
 * <ul>
 *   <li>HTTP: re-dispatches the recorded request through this instance's own {@code /mock} entry
 *       over loopback. The real chain runs, writes a real InvocationLog, and the replay result
 *       carries the same {@code X-Mock-*} evidence headers a caller would see.</li>
 *   <li>MQ: re-publishes the recorded message content to the same topic through {@link MqService},
 *       producing produced/reply messages and an MQ log exactly like the publish console.</li>
 *   <li>METHOD: no server-side live trigger exists (the probe evaluates inside the target JVM), so
 *       replay is a dry run through {@link MethodEvaluationService} — the same candidate matcher
 *       that produced the original diagnostics — answering "would this hit a rule right now, and
 *       why". The result is explicitly labelled 推演 and writes no log.</li>
 * </ul>
 *
 * <p>Every refusal is structured ({@code reason} + {@code advice}) so the console can explain
 * exactly why a record cannot be replayed and what to do instead.
 */
@Service
public class LogReplayService {

    private static final int BODY_PREVIEW_LIMIT = 1600;
    /** Covers the longest fault hold (60s) plus margin before giving up on the socket. */
    private static final int READ_TIMEOUT_MS = 65_000;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final Pattern TRACE_IN_BODY = Pattern.compile("\"traceId\"\\s*:\\s*\"([^\"]+)\"");
    private static final List<String> BODYLESS_METHODS = List.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final LogService logService;
    private final ProjectGuard projectGuard;
    private final ProjectService projectService;
    private final MqService mqService;
    private final MqTopicRepository mqTopicRepository;
    private final MqRuleRepository mqRuleRepository;
    private final MethodEvaluationService methodEvaluationService;

    public LogReplayService(LogService logService,
                            ProjectGuard projectGuard,
                            ProjectService projectService,
                            MqService mqService,
                            MqTopicRepository mqTopicRepository,
                            MqRuleRepository mqRuleRepository,
                            MethodEvaluationService methodEvaluationService) {
        this.logService = logService;
        this.projectGuard = projectGuard;
        this.projectService = projectService;
        this.mqService = mqService;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.methodEvaluationService = methodEvaluationService;
    }

    /**
     * Replays one log. Never throws for expected refusals (unsupported type, missing target,
     * blocked environment): those come back as {@code replayable:false} rows so a batch keeps
     * going. Transport problems surface as {@code failed:true} with the evidence headers that
     * did arrive.
     *
     * @param localPort the port this instance is serving the current request on; the HTTP replay
     *                  loops back to {@code 127.0.0.1:localPort} so any deployment shape works.
     */
    public Map<String, Object> replay(Long projectId, Long logId, int localPort) {
        InvocationLog entry = logService.get(projectId, logId);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("logId", entry.getId());
        row.put("type", entry.getType());
        row.put("target", entry.getTarget());
        row.put("environment", entry.getEnvironment());
        row.put("replayedAt", Instant.now().toString());

        String type = entry.getType() == null ? "" : entry.getType().toUpperCase();
        switch (type) {
            case "HTTP" -> replayHttp(projectId, entry, row, localPort);
            case "MQ" -> replayMq(projectId, entry, row);
            case "METHOD" -> replayMethod(projectId, entry, row);
            default -> refuse(row, "TYPE_NOT_SUPPORTED",
                    type + " 类型的记录由探针自动上报，没有可独立触发的调用入口",
                    "如需验证，请通过真实业务流量触发后在这里查看命中结果");
        }
        return row;
    }

    private void replayHttp(Long projectId, InvocationLog entry, Map<String, Object> row, int localPort) {
        Project project = projectGuard.requireProject(projectId);
        String path = entry.getRequestPath();
        if (path == null || path.isBlank()) {
            refuse(row, "NO_PATH", "这条日志没有记录到请求路径，无法重放",
                    "在调试台手动填写方法 / 路径后再发送一次");
            return;
        }
        if (entry.getEnvironment() == null || entry.getEnvironment().isBlank()) {
            refuse(row, "NO_ENVIRONMENT", "这条日志没有关联环境（多为缺少 X-Mock-Env 的入口错误），无法重放",
                    "在调试台选择环境后重试原请求");
            return;
        }
        String method = entry.getHttpMethod() == null || entry.getHttpMethod().isBlank()
                ? "GET" : entry.getHttpMethod().toUpperCase();

        StringBuilder url = new StringBuilder("http://127.0.0.1:").append(localPort)
                .append("/mock/").append(project.getCode())
                .append(path.startsWith("/") ? path : "/" + path);
        if (entry.getRequestQuery() != null && !entry.getRequestQuery().isBlank()) {
            url.append('?').append(entry.getRequestQuery());
        }

        long startedAt = System.nanoTime();
        HttpURLConnection connection = null;
        int skippedMasked = 0;
        try {
            connection = (HttpURLConnection) URI.create(url.toString().replace(" ", "%20")).toURL().openConnection();
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            skippedMasked = applyRecordedHeaders(connection, entry);
            if (!BODYLESS_METHODS.contains(method)
                    && entry.getRequestBody() != null && !entry.getRequestBody().isBlank()) {
                connection.setDoOutput(true);
                byte[] body = entry.getRequestBody().getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body);
                }
            }

            int status = connection.getResponseCode();
            String body = readBody(connection, status);
            row.put("replayable", true);
            row.put("kind", "HTTP");
            row.put("mode", "LIVE");
            row.put("status", (long) status);
            row.put("matched", "HIT".equals(evidence(connection, "X-Mock-Result")));
            row.put("ruleId", longOrNothing(evidence(connection, "X-Mock-Rule-Id")));
            row.put("traceId", firstNonNull(evidence(connection, "X-Mock-Trace-Id"), traceFromBody(body)));
            row.put("bodyPreview", MethodEvaluationService.snippet(body));
            row.put("skippedMaskedHeaders", skippedMasked);
            String fault = evidence(connection, "X-Mock-Fault");
            if (fault != null) {
                row.put("note", "规则带故障注入（" + fault + "）：响应头已收到，响应体被服务端截断——这正是预期效果");
            } else if (body == null) {
                row.put("note", "响应体读取中断（超时 / 断连效果），新日志已按调用链记录");
            }
        } catch (IOException | RuntimeException error) {
            row.put("replayable", true);
            row.put("kind", "HTTP");
            row.put("mode", "LIVE");
            row.put("failed", true);
            row.put("status", safeStatus(connection));
            row.put("traceId", connection == null ? null : evidence(connection, "X-Mock-Trace-Id"));
            row.put("note", "本次重放未能拿到完整响应：" + describe(error)
                    + "（若规则配置了超时/断连，这就是预期效果）");
        }
        row.put("durationMs", (System.nanoTime() - startedAt) / 1_000_000);
    }

    /** Returns the count of masked (*** ) header values skipped, so replay never fakes secrets. */
    private int applyRecordedHeaders(HttpURLConnection connection, InvocationLog entry) {
        int skippedMasked = 0;
        String headersText = entry.getRequestHeaders();
        if (headersText == null) {
            return 0;
        }
        for (String line : headersText.split("\\R")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (name.isEmpty()) {
                continue;
            }
            if (value.contains("***")) {
                skippedMasked++;
                continue; // masked values would only skew matching; never send fake secrets
            }
            switch (name.toLowerCase()) {
                case "host", "connection", "content-length", "x-mock-env", "x-mock-trace-id" -> {
                }
                case "content-type" -> connection.setRequestProperty(name, value);
                default -> {
                    try {
                        connection.addRequestProperty(name, value);
                    } catch (RuntimeException ignored) {
                        // restricted header policies must not fail the whole replay
                    }
                }
            }
        }
        connection.setRequestProperty("X-Mock-Env", entry.getEnvironment());
        return skippedMasked;
    }

    private void replayMq(Long projectId, InvocationLog entry, Map<String, Object> row) {
        Long topicId = resolveTopicId(projectId, entry);
        if (topicId == null) {
            refuse(row, "NO_TOPIC", "无法从这条记录定位原主题（规则可能已删除，且日志未带主题名）",
                    "在「MQ Mock」工作台选择主题后手动发布同样的消息");
            return;
        }
        String content = entry.getRequestBody();
        if (content == null || content.isBlank()) {
            refuse(row, "NO_CONTENT", "这条记录没有留存消息体（多为入口校验失败的历史日志）",
                    "在「MQ Mock」工作台用样例消息体验证规则");
            return;
        }
        try {
            MqTopic topic = projectGuard.requireMqTopic(topicId);
            String envCode = entry.getEnvironment() == null || entry.getEnvironment().isBlank()
                    ? null : entry.getEnvironment();
            if (envCode != null) {
                projectGuard.requireEnvironmentByCodeForWrite(projectId, envCode);
            }
            long startedAt = System.nanoTime();
            PublishResponse response = mqService.publish(topic.getId(),
                    new PublishRequest(content, null), envCode);
            MqRule matchedRule = response.replies().isEmpty()
                    || response.replies().get(0).getMatchedRuleId() == null
                    ? null
                    : mqRuleRepository.findById(response.replies().get(0).getMatchedRuleId()).orElse(null);
            List<Map<String, Object>> replies = response.replies().stream().map(reply -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("messageId", reply.getId());
                item.put("content", MethodEvaluationService.snippet(reply.getContent()));
                item.put("matchedRuleId", reply.getMatchedRuleId());
                return item;
            }).toList();
            row.put("replayable", true);
            row.put("kind", "MQ");
            row.put("mode", "LIVE");
            row.put("topicId", topic.getId());
            row.put("topicName", topic.getName());
            row.put("matched", !response.replies().isEmpty());
            row.put("matchedRuleId", matchedRule == null ? null : matchedRule.getId());
            row.put("matchedRuleName", matchedRule == null ? null : matchedRule.getName());
            row.put("producedMessageId", response.produced().getId());
            row.put("replies", replies);
            row.put("durationMs", (System.nanoTime() - startedAt) / 1_000_000);
            row.put("note", "消息已重新发布：主题消息列表与调用日志都会留下新记录");
        } catch (RuntimeException error) {
            refuse(row, "MQ_BLOCKED", "重新发布被拒绝：" + describe(error),
                    "确认自己是项目编辑者、环境仍存在，且非生产环境（生产禁止 Mock 发布）");
        }
    }

    private Long resolveTopicId(Long projectId, InvocationLog entry) {
        if (entry.getRuleId() != null) {
            MqRule rule = mqRuleRepository.findById(entry.getRuleId()).orElse(null);
            if (rule != null && rule.getTopicId() != null && topicBelongsToProject(projectId, rule.getTopicId())) {
                return rule.getTopicId();
            }
        }
        String target = entry.getTarget();
        if (target != null && target.startsWith("publish ")) {
            String name = target.substring("publish ".length()).trim();
            return mqTopicRepository.findByProjectIdAndName(projectId, name)
                    .map(MqTopic::getId).orElse(null);
        }
        return null;
    }

    private boolean topicBelongsToProject(Long projectId, Long topicId) {
        MqTopic topic = mqTopicRepository.findById(topicId).orElse(null);
        return topic != null && topic.getProjectId().equals(projectId);
    }

    private void replayMethod(Long projectId, InvocationLog entry, Map<String, Object> row) {
        String target = entry.getTarget();
        if (target == null || !target.contains("#")) {
            refuse(row, "NO_SIGNATURE", "这条记录没有留存类名/方法名，无法推演",
                    "在「方法 Mock」规则页确认规则，或触发目标应用的真实调用后查看日志");
            return;
        }
        int split = target.indexOf('#');
        String className = target.substring(0, split);
        String methodName = target.substring(split + 1);
        try {
            var environment = projectService.resolveEnvironment(projectId,
                    entry.getEnvironment() == null || entry.getEnvironment().isBlank()
                            ? null : entry.getEnvironment());
            Map<String, Object> evaluation = methodEvaluationService.dryRun(
                    projectId, environment.getId(), className, methodName, entry.getRequestBody());
            row.put("replayable", true);
            row.put("kind", "METHOD");
            row.put("mode", "DRY_RUN");
            row.put("className", className);
            row.put("methodName", methodName);
            row.put("wouldMatch", Boolean.TRUE.equals(evaluation.get("wouldMatch")));
            row.put("matchedRuleId", evaluation.get("matchedRuleId"));
            row.put("matchedRuleName", evaluation.get("matchedRuleName"));
            row.put("returnJson", evaluation.get("returnJson"));
            row.put("missReason", evaluation.get("missReason"));
            row.put("hint", evaluation.get("hint"));
            row.put("candidates", evaluation.get("candidates"));
            row.put("totalCandidates", evaluation.get("totalCandidates"));
            row.put("note", (entry.getRequestBody() != null && entry.getRequestBody().contains("***")
                    ? "参数已脱敏，推演按脱敏后的文本比对（结果仅供参考）。" : "")
                    + "这是基于当前规则的推演，不产生新日志；要让真实方法被 mock，请触发目标应用的调用");
        } catch (RuntimeException error) {
            refuse(row, "METHOD_EVAL_FAILED", "推演失败：" + describe(error),
                    "确认日志对应的环境仍存在（环境可能已被删除），或直接在「方法 Mock」规则页查看规则状态");
        }
    }

    private void refuse(Map<String, Object> row, String reasonCode, String reason, String advice) {
        row.put("replayable", false);
        row.put("reasonCode", reasonCode);
        row.put("reason", reason);
        row.put("advice", advice);
    }

    private String evidence(HttpURLConnection connection, String name) {
        String value = connection.getHeaderField(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** Body as text, or null when the stream broke before any byte (fault injection). */
    private String readBody(HttpURLConnection connection, int status) {
        InputStream stream;
        try {
            stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        } catch (IOException truncated) {
            return null;
        }
        if (stream == null) {
            return null;
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        boolean broken = false;
        try (InputStream in = stream) {
            int read;
            while ((read = in.read(chunk)) != -1 && buffer.size() < BODY_PREVIEW_LIMIT) {
                buffer.write(chunk, 0, read);
            }
            if (buffer.size() >= BODY_PREVIEW_LIMIT && read != -1) {
                broken = true;
            }
        } catch (IOException truncated) {
            broken = true; // promised Content-Length never arrived: the fault took effect
        }
        if (broken && buffer.size() == 0) {
            return null; // headers committed, zero body bytes: the fault took effect
        }
        return broken ? buffer.toString(StandardCharsets.UTF_8) + "…"
                : buffer.toString(StandardCharsets.UTF_8);
    }

    private Long safeStatus(HttpURLConnection connection) {
        if (connection == null) {
            return null;
        }
        try {
            return (long) connection.getResponseCode();
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private Long longOrNothing(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException notNumeric) {
            return null;
        }
    }

    private String firstNonNull(String first, String second) {
        return first != null ? first : second;
    }

    private String traceFromBody(String body) {
        if (body == null) {
            return null;
        }
        Matcher matcher = TRACE_IN_BODY.matcher(body);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
