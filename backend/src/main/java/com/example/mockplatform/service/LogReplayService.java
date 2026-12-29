package com.example.mockplatform.service;

import com.example.mockplatform.dto.CacheGetResponse;
import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.CacheEntry;
import com.example.mockplatform.entity.Environment;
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
 *   <li>CACHE: the simulated cache has no recorded request to re-dispatch, but {@code get} logs
 *       re-run through {@link CacheService#get} exactly like the cache workbench (a live read that
 *       writes its own log), answering "does this key still hit now, and what is the value".
 *       Write logs (set/delete/flush) refuse replay — their recorded value is a text summary and
 *       re-running would corrupt current state — but the refusal carries the key's CURRENT state
 *       (exists / value preview / expiry) plus next-step guidance, which is the alternative
 *       verification path.</li>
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
    private final CacheService cacheService;

    public LogReplayService(LogService logService,
                            ProjectGuard projectGuard,
                            ProjectService projectService,
                            MqService mqService,
                            MqTopicRepository mqTopicRepository,
                            MqRuleRepository mqRuleRepository,
                            MethodEvaluationService methodEvaluationService,
                            CacheService cacheService) {
        this.logService = logService;
        this.projectGuard = projectGuard;
        this.projectService = projectService;
        this.mqService = mqService;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.methodEvaluationService = methodEvaluationService;
        this.cacheService = cacheService;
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
            case "CACHE" -> replayCache(projectId, entry, row);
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

    /**
     * CACHE 的替代验证路径：get 记录按当前环境真实重读一次（与缓存工作台同一入口，会像真实
     * 调用一样留下新日志）；写操作（set/delete/flush）不可重放——日志里只有值的文本摘要，
     * 重放还会错改现状——但拒绝行带上该 key 的当前状态与下一步指引。
     */
    private void replayCache(Long projectId, InvocationLog entry, Map<String, Object> row) {
        String target = entry.getTarget() == null ? "" : entry.getTarget().trim();
        int split = target.indexOf(' ');
        String action = split < 0 ? target : target.substring(0, split);
        String key = split < 0 ? "" : target.substring(split + 1).trim();
        if ("get".equalsIgnoreCase(action) && !key.isEmpty()) {
            replayCacheGet(projectId, entry, row, key);
            return;
        }
        cacheCurrentState(projectId, entry.getEnvironment(), key, row);
        if ("flush".equalsIgnoreCase(action)) {
            refuse(row, "CACHE_WRITE_NOT_REPLAYABLE",
                    "flush 当年清空的是整个环境的缓存，重放会错删现在存在的键，不自动重放",
                    "在「缓存 Mock」工作台查看当前键清单，需要时手动清空；验证单个键请重放对应的 get 日志");
        } else if ("set".equalsIgnoreCase(action)) {
            refuse(row, "CACHE_WRITE_NOT_REPLAYABLE",
                    "set 记录不能重放：日志里只存了值的文本摘要（脱敏值无法还原），重放会污染当前缓存",
                    "如需恢复请在「缓存 Mock」工作台用原值重新 set 这个 key，再用随后的 get 日志「重放读取」确认");
        } else if ("delete".equalsIgnoreCase(action)) {
            refuse(row, "CACHE_WRITE_NOT_REPLAYABLE",
                    "delete 记录不能重放：重放会把该 key 当前的值（可能已被重写）一并删掉",
                    "要看该 key 现状见本行「缓存当前状态」；验证读取请重放对应的 get 日志");
        } else if (key.isEmpty() && action.isEmpty()) {
            refuse(row, "CACHE_UNKNOWN_TARGET", "这条 CACHE 记录没有留下可识别的操作目标",
                    "在「缓存 Mock」工作台按 key 直接搜索当前环境的值");
        } else {
            refuse(row, "CACHE_UNKNOWN_TARGET",
                    "这条 CACHE 记录的操作目标无法识别（旧格式数据：" + MethodEvaluationService.snippet(target) + "）",
                    "在「缓存 Mock」工作台按 key 直接搜索当前环境的值");
        }
    }

    private void replayCacheGet(Long projectId, InvocationLog entry, Map<String, Object> row, String key) {
        String envCode = entry.getEnvironment() == null || entry.getEnvironment().isBlank()
                ? null : entry.getEnvironment();
        try {
            Environment environment = projectService.resolveEnvironment(projectId, envCode);
            if (environment.isProduction()) {
                refuse(row, "CACHE_PRODUCTION",
                        "生产环境读取缓存 Mock 按设计恒为未命中且不落日志，这条记录没有可重放的语义",
                        "请在非生产环境重放；生产要走目标应用的真实读取链路验证");
                return;
            }
            long startedAt = System.nanoTime();
            CacheGetResponse response = cacheService.get(projectId, key, environment.getCode());
            row.put("replayable", true);
            row.put("kind", "CACHE");
            row.put("mode", "LIVE");
            row.put("action", "get");
            row.put("key", response.key());
            row.put("environment", environment.getCode());
            row.put("originalResult", entry.getResponseSummary());
            row.put("hit", response.found());
            row.put("valuePreview", response.found() ? MethodEvaluationService.snippet(response.value()) : null);
            row.put("expireAt", response.expireAt() == null ? null : response.expireAt().toString());
            row.put("missReason", response.found() ? null
                    : (response.expireAt() != null ? "EXPIRED" : "KEY_NOT_FOUND"));
            row.put("durationMs", (System.nanoTime() - startedAt) / 1_000_000);
            row.put("note", "已按当前环境把该 key 重新读取一次，新日志按调用链记录；缓存 Mock 是平台内模拟，"
                    + "不会触碰目标应用的真实缓存");
        } catch (RuntimeException error) {
            refuse(row, "CACHE_REPLAY_FAILED", "缓存读取重放失败：" + describe(error),
                    "确认日志对应环境仍存在（环境可能已删除），或到「缓存 Mock」工作台直接查看该 key");
        }
    }

    /** 拒绝行附带的只读现状：这个 key 现在还有没有值、值预览、到期时间（环境已删则跳过）。 */
    private void cacheCurrentState(Long projectId, String envCode, String key, Map<String, Object> row) {
        if (key.isEmpty()) {
            return;
        }
        row.put("key", key);
        try {
            Environment environment = projectService.resolveEnvironment(projectId,
                    envCode == null || envCode.isBlank() ? null : envCode);
            CacheEntry current = cacheService.peek(projectId, key, environment.getCode());
            row.put("currentExists", current != null);
            if (current != null) {
                row.put("currentValuePreview", MethodEvaluationService.snippet(current.getValue()));
                row.put("currentExpireAt", current.getExpireAt() == null
                        ? "不过期" : current.getExpireAt().toString());
            }
        } catch (RuntimeException environmentGone) {
            // 环境已删除时给不出现状，但拒绝原因与下一步指引仍然完整。
        }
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
