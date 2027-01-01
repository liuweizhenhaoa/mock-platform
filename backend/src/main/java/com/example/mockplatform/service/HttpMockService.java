package com.example.mockplatform.service;

import com.example.mockplatform.dto.BodyCondition;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RuleVersion;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.repository.RuleVersionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Service
public class HttpMockService {

    /**
     * Every fault-injected response is logged with a summary starting with this prefix. Aggregations
     * (hit-stats, trend, the log page's 故障注入 filter) match on it instead of restating the text, so
     * the writer and the readers can never drift apart.
     */
    public static final String FAULT_SUMMARY_PREFIX = "000 mock 故障注入";

    /**
     * Request bodies up to 1 MiB may participate in body matching. The reader keeps at most
     * one extra byte so an oversized body can be classified without buffering it all.
     */
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    /**
     * When no rule inspects the body we only read enough for the 4KB invocation-log preview.
     * The extra byte lets the sanitizer append its truncation marker.
     */
    private static final int LOG_BODY_PROBE_BYTES = LogSanitizer.BODY_BYTE_LIMIT + 1;
    /** Diagnostics keep at most this many rules; enough to explain a miss without huge logs. */
    private static final int CANDIDATE_LIMIT = 10;
    private static final int DIAGNOSTIC_VALUE_LIMIT = 200;

    public static final String RULE_VERSION_HEADER = "X-Mock-Rule-Version";
    /** exact = all configured conditions matched; fallback = only the body condition differed. */
    public static final String MATCH_MODE_HEADER = "X-Mock-Match-Mode";
    /** Incoming caller correlation id, echoed into the log (never trusted for routing). */
    public static final String CLIENT_TRACE_HEADER = "X-Trace-Id";
    /** TradeAgent batch id used only as an extra log filter. */
    public static final String TRADE_BATCH_HEADER = "X-Trade-Batch";
    /** 命中回显（R22）：当前环境生效中的场景 id（头值须 ASCII，场景名可能含中文）。这是响应头，与冻结的入站 X-Mock-Scenario 机制无关。 */
    public static final String SCENARIO_ACTIVE_HEADER = "X-Mock-Scenario-Active";
    /** 命中回显（R22）：生效场景声明的变量名（升序、逗号分隔），值不进响应头避免噪音。 */
    public static final String SCENARIO_VARS_HEADER = "X-Mock-Scenario-Vars";
    /** 抽取回显（R23）：本请求作为「来源步」执行的抽取及结果（var=ok / var=fail:原因），升序逗号分隔。 */
    public static final String SCENARIO_EXTRACT_HEADER = "X-Mock-Scenario-Extract";

    /** 步骤回显（R26）：{@code <步骤序号1基>/<总数>:<injected|waiting|passed|done|condition-false>}。 */
    public static final String SCENARIO_STEP_HEADER = "X-Mock-Scenario-Step";

    /**
     * 本请求的场景运行时上下文（R22/R23/R26）：生效场景 id/名、合并后的变量表（静态值被动态抽取值
     * 覆盖）、当前动态抽取值、成员的抽取规则、为本请求注入的 Case（可 null）、步骤判定（可 null）。
     */
    record ScenarioContext(Long id, String name, Map<String, String> variables,
                           Map<String, String> extracted,
                           Map<Long, List<ScenarioService.ExtractRule>> extracts,
                           String injectedCase,
                           ScenarioService.StepDecision step,
                           Long stepRuleId) {
    }

    private final ProjectRepository projectRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final RuleVersionRepository ruleVersionRepository;
    private final LogService logService;
    private final JsonSupport jsonSupport;
    private final ProjectService projectService;
    private final RequestIdempotencyService requestIdempotencyService;
    private final ResponseTemplateRenderer templateRenderer;
    private final ResponseSequenceService responseSequenceService;
    private final HoldConcurrencyGuard holdConcurrencyGuard;
    private final ScenarioService scenarioService;
    private final ScenarioExtractionService extractionService;
    private final ScenarioFlowService flowService;
    private final TransactionTemplate ownedTransaction;

    public HttpMockService(ProjectRepository projectRepository,
                           HttpMockRuleRepository ruleRepository,
                           RuleVersionRepository ruleVersionRepository,
                           LogService logService,
                           JsonSupport jsonSupport,
                           ProjectService projectService,
                           RequestIdempotencyService requestIdempotencyService,
                           ResponseTemplateRenderer templateRenderer,
                           ResponseSequenceService responseSequenceService,
                           HoldConcurrencyGuard holdConcurrencyGuard,
                           ScenarioService scenarioService,
                           ScenarioExtractionService extractionService,
                           ScenarioFlowService flowService,
                           PlatformTransactionManager transactionManager) {
        this.projectRepository = projectRepository;
        this.ruleRepository = ruleRepository;
        this.ruleVersionRepository = ruleVersionRepository;
        this.logService = logService;
        this.jsonSupport = jsonSupport;
        this.projectService = projectService;
        this.requestIdempotencyService = requestIdempotencyService;
        this.templateRenderer = templateRenderer;
        this.responseSequenceService = responseSequenceService;
        this.holdConcurrencyGuard = holdConcurrencyGuard;
        this.scenarioService = scenarioService;
        this.extractionService = extractionService;
        this.flowService = flowService;
        this.ownedTransaction = new TransactionTemplate(transactionManager);
    }

    /**
     * Serves a mock request without a raw servlet response, i.e. the connection itself can never be
     * broken. Fault-injecting rules still hit, log and answer with the fault headers, but the caller
     * receives an empty body instead of a dropped connection. Used by in-process tests and any
     * transport that cannot touch the socket.
     */
    public ResponseEntity<byte[]> handle(String projectCode, HttpServletRequest request) {
        return handle(projectCode, request, null);
    }

    public ResponseEntity<byte[]> handle(String projectCode, HttpServletRequest request,
                                         HttpServletResponse servletResponse) {
        long startedAt = System.nanoTime();
        String path = extractPath(request, projectCode);
        String queryString = request.getQueryString();
        String safeQuery = sanitizeQuery(queryString);
        String method = request.getMethod();
        String target = method + " " + path + (safeQuery == null || safeQuery.isBlank() ? "" : "?" + safeQuery);

        byte[] rawBody = readBody(request, LOG_BODY_PROBE_BYTES);
        BodyContext requestBody = new BodyContext(rawBody, jsonSupport);
        String headers = LogSanitizer.headers(request);
        String body = LogSanitizer.body(request.getContentType(), rawBody);
        String remoteIp = request.getRemoteAddr();
        String clientTraceId = trimToNull(request.getHeader(CLIENT_TRACE_HEADER));
        String tradeBatch = trimToNull(request.getHeader(TRADE_BATCH_HEADER));

        Project project = projectRepository.findByCode(projectCode).orElse(null);
        if (project == null) {
            String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                    requestBody, List.of(), null, null);
            String traceId = logService.recordDetailed(null, null, "HTTP", target, false, null, null,
                    "PROJECT_NOT_FOUND", requestSummary(method, path, queryString), headers, body,
                    "404 project code '" + projectCode + "' not found", elapsedMsCeil(startedAt),
                    method, path, safeQuery, diagnostics, null, null, remoteIp, clientTraceId, tradeBatch);
            return error(HttpStatus.NOT_FOUND, Map.of(
                    "matched", false,
                    "message", "Project code '" + projectCode + "' not found"), traceId);
        }

        // X-Mock-Env only accepts the immutable environment code. A missing or unknown code is a
        // hard client error and must never silently fall back to the default environment: a
        // fallback hides a broken caller and points at whichever environment happens to be
        // default, which is exactly how a request can "miss" while every visible rule looks fine.
        String requestedEnvironment = trimToNull(request.getHeader("X-Mock-Env"));
        if (requestedEnvironment == null) {
            List<Environment> environments = projectService.listEnvironments(project.getId());
            List<String> availableEnvironments = environments.stream()
                    .map(Environment::getCode)
                    .toList();
            String exampleEnvironment = environments.stream()
                    .filter(environment -> !environment.isProduction())
                    .map(Environment::getCode)
                    .filter(code -> "dev".equalsIgnoreCase(code))
                    .findFirst()
                    .or(() -> environments.stream()
                            .filter(environment -> !environment.isProduction())
                            .map(Environment::getCode)
                            .findFirst())
                    .orElse(null);
            String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                    requestBody, List.of(), null, null);
            String traceId = logService.recordDetailed(project.getId(), null, "HTTP", target,
                    false, null, null, "MISSING_ENV",
                    requestSummary(method, path, queryString), headers, body,
                    "400 X-Mock-Env header is required", elapsedMsCeil(startedAt),
                    method, path, safeQuery, diagnostics, null, null, remoteIp, clientTraceId, tradeBatch);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("matched", false);
            payload.put("missReason", "MISSING_ENV");
            payload.put("code", "MISSING_ENV");
            payload.put("message", "缺少 X-Mock-Env 请求头：Mock 不会自动使用默认环境，请显式传入环境编码"
                    + (exampleEnvironment == null ? "" : "，例如 X-Mock-Env: " + exampleEnvironment));
            payload.put("project", projectCode);
            payload.put("method", method);
            payload.put("path", path);
            payload.put("availableEnvironments", availableEnvironments);
            return error(HttpStatus.BAD_REQUEST, payload, traceId);
        }
        Environment environment = projectService
                .findEnvironment(project.getId(), requestedEnvironment).orElse(null);
        if (environment == null) {
            String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                    requestBody, List.of(), null, null);
            String traceId = logService.recordDetailed(project.getId(), requestedEnvironment, "HTTP",
                    target, false, null, null, "ENV_NOT_FOUND",
                    requestSummary(method, path, queryString), headers, body,
                    "404 environment code '" + requestedEnvironment + "' not found",
                    elapsedMsCeil(startedAt), method, path, safeQuery, diagnostics, null, null,
                    remoteIp, clientTraceId, tradeBatch);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("matched", false);
            payload.put("missReason", "ENV_NOT_FOUND");
            payload.put("environment", requestedEnvironment);
            payload.put("message", "Environment '" + requestedEnvironment + "' not found in project");
            payload.put("project", projectCode);
            return error(HttpStatus.NOT_FOUND, payload, traceId);
        }
        String environmentCode = environment.getCode();
        if (environment.isProduction()) {
            // Defense in depth: even a direct /mock call (or an agent forwarding from an older
            // rule cache) must not receive a mock response in production.
            String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                    requestBody, List.of(), null, null);
            String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP", target,
                    false, null, null, ProductionGuard.REASON,
                    requestSummary(method, path, queryString), headers, body,
                    "403 production environment blocks mocking", elapsedMsCeil(startedAt),
                    method, path, safeQuery, diagnostics, null, null, remoteIp, clientTraceId, tradeBatch);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("matched", false);
            payload.put("mockAllowed", false);
            payload.put("reason", ProductionGuard.REASON);
            payload.put("environment", environmentCode);
            payload.put("message", "生产环境禁止 Mock（环境 " + environmentCode + "）");
            payload.put("project", projectCode);
            return error(HttpStatus.FORBIDDEN, payload, traceId);
        }

        List<HttpMockRule> rules = ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environment.getId());
        // Expired rules stop matching immediately, even before the scheduler flips their state.
        Instant now = Instant.now();
        rules = rules.stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();
        rules = orderBySpecificity(rules);

        // 场景化运行时上下文（backlog #2 / R21 注入 + R22 变量渲染）：「有生效场景」即建立上下文。
        // Case 注入只发生在「调用方没有显式带 X-Mock-Case 头」时：按分层后的匹配顺序取第一条
        // 「场景成员且能命中本请求」的规则，把它的 Case 名当作请求头注入——之后的匹配、回显、
        // 认领判定、回落全部走既有链路，等同于「调用方自己带了这个 Case」。显式头永远优先；成员
        // 规则被停用/删除后不在候选集里，自然回落兜底。变量渲染跟着「场景生效」走：命中响应的
        // Body 与自定义响应头里的 {{var.x}} 按场景静态变量替换，未知名字保持字面（R22）。
        // 环境无场景时这里只是一次字段判空，热路径零开销。
        ScenarioContext scenarioCtx = null;
        if (environment.getActiveScenarioId() != null) {
            ScenarioService.ActiveScenario active = scenarioService.activeScenario(environment);
            if (active != null) {
                // R23：动态抽取值覆盖同名静态值，抽取配置随场景快照带下来供命中时执行。
                Map<String, String> dynamic = extractionService.snapshot(active.id());
                Map<String, String> mergedVars = new LinkedHashMap<>(active.variables());
                mergedVars.putAll(dynamic);
                Map<String, String> frozenVars = Map.copyOf(mergedVars);
                // R26：先找出本请求命中的「场景成员规则」（同接口每场景只有一个 Case 成员），
                // 再做步骤判定：自由模式只看条件；有序模式还必须轮到当前期望步（游标）。
                HttpMockRule memberRule = null;
                if (!active.cases().isEmpty()
                        && request.getHeader(MockClientConfigService.CASE_HEADER) == null) {
                    for (HttpMockRule rule : rules) {
                        String candidateCase = active.cases().get(rule.getId());
                        if (candidateCase != null
                                && ("ANY".equalsIgnoreCase(rule.getMethod())
                                    || method.equalsIgnoreCase(rule.getMethod()))
                                && pathMatches(rule.getPath(), path)) {
                            memberRule = rule;
                            break;
                        }
                    }
                }
                ScenarioService.StepDecision decision = memberRule == null ? null
                        : scenarioService.decideStep(active, memberRule.getId(), frozenVars,
                                flowService.cursor(active.id()));
                if (memberRule != null && decision != null && decision.injected()) {
                    String injected = active.cases().get(memberRule.getId());
                    request = new InjectedHeaderRequest(request,
                            MockClientConfigService.CASE_HEADER, injected);
                    headers = LogSanitizer.headers(request);
                    scenarioCtx = new ScenarioContext(active.id(), active.name(), frozenVars,
                            dynamic, active.extracts(), injected, decision, memberRule.getId());
                } else {
                    scenarioCtx = new ScenarioContext(active.id(), active.name(), frozenVars,
                            dynamic, active.extracts(), null, decision,
                            memberRule == null ? null : memberRule.getId());
                }
            }
        }

        String idemKey;
        try {
            idemKey = requestIdempotencyService.normalizeKey(
                    request.getHeader(RequestIdempotencyService.IDEMPOTENCY_KEY_HEADER));
        } catch (RequestIdempotencyService.InvalidIdempotencyKeyException e) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("matched", false);
            payload.put("reason", "IDEMPOTENCY_KEY_INVALID");
            payload.put("message", e.getMessage());
            payload.put("project", projectCode);
            return error(HttpStatus.BAD_REQUEST, payload);
        }

        if (idemKey == null) {
            // Original path: only rules that inspect the body pay for the full read.
            if (rules.stream().anyMatch(rule -> bodySpecificity(rule) > 0)
                    && mayHaveUnreadBody(request, rawBody)) {
                rawBody = readRemainingBody(request, rawBody, MAX_BODY_BYTES + 1);
                requestBody = new BodyContext(rawBody, jsonSupport);
                body = LogSanitizer.body(request.getContentType(), rawBody);
            }
            return dispatch(project, environmentCode, rules, request, method, path, queryString,
                    safeQuery, headers, body, requestBody, startedAt, remoteIp, target,
                    clientTraceId, tradeBatch, servletResponse, scenarioCtx);
        }

        // Opt-in idempotency: the fingerprint must cover the full (capped) body, not only the
        // 4KB log preview, otherwise two different payloads could share a key unnoticed.
        if (mayHaveUnreadBody(request, rawBody)) {
            rawBody = readRemainingBody(request, rawBody, MAX_BODY_BYTES + 1);
            requestBody = new BodyContext(rawBody, jsonSupport);
            body = LogSanitizer.body(request.getContentType(), rawBody);
        }
        String fingerprint = requestIdempotencyService.fingerprint(method, path, queryString,
                request.getContentType(), request.getContentLengthLong(), rawBody);
        return dispatchIdempotent(project, environmentCode, idemKey, fingerprint, rules, request,
                method, path, queryString, safeQuery, headers, body, requestBody, startedAt,
                remoteIp, target, clientTraceId, tradeBatch, servletResponse, scenarioCtx);
    }

    private ResponseEntity<byte[]> dispatchIdempotent(Project project, String environmentCode,
                                                      String idemKey, String fingerprint,
                                                      List<HttpMockRule> rules,
                                                      HttpServletRequest request,
                                                      String method, String path, String queryString,
                                                      String safeQuery, String headers, String body,
                                                      BodyContext requestBody, long startedAt,
                                                      String remoteIp, String target,
                                                      String clientTraceId, String tradeBatch,
                                                      HttpServletResponse servletResponse,
                                                      ScenarioContext scenarioCtx) {
        RequestIdempotencyService.AcquireResult result = requestIdempotencyService.acquire(
                project.getId(), environmentCode, idemKey, fingerprint);
        switch (result.status()) {
            case REPLAY -> {
                return replay(result);
            }
            case CONFLICT -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("matched", false);
                payload.put("reason", "IDEMPOTENCY_KEY_REUSED");
                payload.put("message", result.message());
                payload.put("project", project.getCode());
                payload.put("environment", environmentCode);
                return error(HttpStatus.CONFLICT, payload);
            }
            case IN_PROGRESS -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("matched", false);
                payload.put("reason", "IDEMPOTENCY_IN_PROGRESS");
                payload.put("message", result.message());
                payload.put("project", project.getCode());
                payload.put("environment", environmentCode);
                return withHeader(error(HttpStatus.CONFLICT, payload), "Retry-After", "1");
            }
            case OWNED -> {
                RequestIdempotencyService.Claim claim = result.claim();
                try (RequestIdempotencyService.Lease lease =
                             requestIdempotencyService.startLease(claim)) {
                    ResponseEntity<byte[]> response;
                    // Dispatch (rule matching and delayMs) runs outside the transaction. The lease
                    // heartbeat keeps the claim alive meanwhile; only the completed response and
                    // its invocation log enter one short transaction, so either both commit or
                    // neither does without pinning a connection for the configured delay.
                    logService.deferLogs();
                    try {
                        response = dispatch(project, environmentCode, rules, request, method, path,
                                queryString, safeQuery, headers, body, requestBody,
                                startedAt, remoteIp, target, clientTraceId, tradeBatch,
                                servletResponse, scenarioCtx);
                    } catch (RuntimeException e) {
                        logService.discardDeferredLogs();
                        requestIdempotencyService.release(claim);
                        throw e;
                    }
                    if (response.getHeaders().containsKey(FaultInjectionSupport.HEADER)) {
                        // A broken connection is not an answer worth storing: keep the evidence in
                        // the log, release the claim, so a retry re-runs the rule (and injects the
                        // fault again) instead of replaying a response nobody ever received.
                        ownedTransaction.executeWithoutResult(status -> {
                            logService.flushDeferredLogs();
                            requestIdempotencyService.release(claim);
                        });
                        return withHeader(response, RequestIdempotencyService.ATTEMPT_HEADER,
                                String.valueOf(claim.attempt()));
                    }
                    java.util.concurrent.atomic.AtomicReference<ResponseEntity<byte[]>> completed =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    try {
                        ownedTransaction.executeWithoutResult(status -> {
                            logService.flushDeferredLogs();
                            if (!requestIdempotencyService.complete(claim, response)) {
                                throw new IllegalStateException(
                                        "idempotency claim was taken over before completion");
                            }
                            completed.set(response);
                        });
                    } catch (RuntimeException e) {
                        logService.discardDeferredLogs();
                        requestIdempotencyService.release(claim);
                        throw e;
                    }
                    return withHeader(completed.get(), RequestIdempotencyService.ATTEMPT_HEADER,
                            String.valueOf(claim.attempt()));
                }
            }
            default -> throw new IllegalStateException("Unhandled idempotency status " + result.status());
        }
    }

    private ResponseEntity<byte[]> replay(RequestIdempotencyService.AcquireResult result) {
        RequestIdempotencyService.StoredResponse stored = result.response();
        HttpHeaders responseHeaders = new HttpHeaders();
        stored.headers().forEach((name, values) ->
                responseHeaders.put(name, new ArrayList<>(values)));
        ResponseEntity<byte[]> response = ResponseEntity.status(stored.status())
                .headers(responseHeaders)
                .body(stored.body() == null ? null : stored.body().getBytes(StandardCharsets.UTF_8));
        response = withHeader(response, RequestIdempotencyService.REPLAY_HEADER, "true");
        return withHeader(response, RequestIdempotencyService.ATTEMPT_HEADER,
                String.valueOf(result.attempt()));
    }

    private ResponseEntity<byte[]> withHeader(ResponseEntity<byte[]> response,
                                              String name, String value) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(response.getHeaders());
        headers.set(name, value);
        return new ResponseEntity<>(response.getBody(), headers, response.getStatusCode());
    }

    private ResponseEntity<byte[]> dispatch(Project project, String environmentCode,
                                            List<HttpMockRule> rules, HttpServletRequest request,
                                            String method, String path, String queryString,
                                            String safeQuery, String headers, String body,
                                            BodyContext requestBody, long startedAt,
                                            String remoteIp, String target,
                                            String clientTraceId, String tradeBatch,
                                            HttpServletResponse servletResponse,
                                            ScenarioContext scenarioCtx) {
        String missReason = "NO_RULE";
        // Compatibility fallback: when the only failing condition is the body, the first rule that
        // matches every other condition still answers, so older callers that do not send the new
        // body field (for example orderNo) keep working instead of receiving a 404.
        HttpMockRule fallbackRule = null;
        for (HttpMockRule rule : rules) {
            if (matches(rule, request, path, requestBody)) {
                Map<String, Object> diagnosticsRoot = diagnosticsRoot(method, path, sanitizeQuery(queryString),
                        request, requestBody, rules, rule, scenarioCtx);
                String diagnostics = serializeDiagnostics(diagnosticsRoot);
                return respond(project, environmentCode, rule, request, method, path, queryString,
                        headers, body, startedAt, diagnostics, "exact",
                        clientTraceId, tradeBatch, servletResponse, scenarioCtx, diagnosticsRoot);
            }
            String reason = missReasonFor(rule, request, path, requestBody);
            if ("NO_RULE".equals(missReason) && reason != null) {
                missReason = reason;
            }
            if (fallbackRule == null && !hasMatchBody(rule) && !hasMatchConditions(rule)
                    && matchesIgnoringBody(rule, request, path)) {
                fallbackRule = rule;
            }
        }

        if (fallbackRule != null) {
            Map<String, Object> diagnosticsRoot = diagnosticsRoot(method, path, sanitizeQuery(queryString),
                    request, requestBody, rules, fallbackRule, scenarioCtx);
            String diagnostics = serializeDiagnostics(diagnosticsRoot);
            return respond(project, environmentCode, fallbackRule, request, method, path, queryString,
                    headers, body, startedAt, diagnostics, "fallback",
                    clientTraceId, tradeBatch, servletResponse, scenarioCtx, diagnosticsRoot);
        }

        // R28：未命中不再只是 404 —— 响应体直接给出最接近的候选规则与失败条件（候选提示），
        // 探针/调用方据此知道自己会回退真实服务；完整逐条诊断仍落在调用日志里供追踪解释。
        Map<String, Object> missRoot = diagnosticsRoot(method, path, sanitizeQuery(queryString),
                request, requestBody, rules, null, scenarioCtx);
        String diagnostics = serializeDiagnostics(missRoot);
        List<Map<String, Object>> missCandidates = nearestCandidates(missRoot, MISS_CANDIDATE_LIMIT);
        String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP", target, false,
                null, null, missReason,
                requestSummary(method, path, queryString), headers, body,
                "404 No mock rule matched", elapsedMsCeil(startedAt),
                method, path, safeQuery, diagnostics, null, null, remoteIp,
                clientTraceId, tradeBatch);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("matched", false);
        payload.put("missReason", missReason);
        payload.put("environment", environmentCode);
        payload.put("message", "No mock rule matched this request in environment '" + environmentCode + "'");
        payload.put("hint", missHint(environmentCode, rules.size(), missCandidates));
        payload.put("candidateTotal", rules.size());
        payload.put("candidates", missCandidates);
        payload.put("fallbackToReal", true);
        payload.put("project", project.getCode());
        payload.put("method", method);
        payload.put("path", path);
        payload.put("traceId", traceId);
        Map<String, String> missHeaders = new LinkedHashMap<>();
        missHeaders.put("X-Mock-Miss-Reason", missReason);
        missHeaders.put("X-Mock-Candidate-Count", String.valueOf(missCandidates.size()));
        return error(HttpStatus.NOT_FOUND, payload, traceId, missHeaders);
    }

    /** How many nearest candidates are echoed on a miss response body. */
    private static final int MISS_CANDIDATE_LIMIT = 3;

    /**
     * R28：从完整诊断里挑出最接近的候选（按失败条件数升序、保持原有优先级顺序），每条只带
     * 前 3 个失败条件，便于未命中响应体保持紧凑又能说清「差在哪」。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> nearestCandidates(Map<String, Object> root, int limit) {
        Object raw = root == null ? null : root.get("candidates");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                rows.add((Map<String, Object>) map);
            }
        }
        rows.sort(Comparator.comparingInt(row -> row.get("failedConditions") instanceof List<?> f
                ? f.size() : 0));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (out.size() >= limit) {
                break;
            }
            Object failuresObj = row.get("failedConditions");
            List<Map<String, Object>> failures = new ArrayList<>();
            int failedCount = 0;
            if (failuresObj instanceof List<?> f) {
                failedCount = f.size();
                for (Object o : f) {
                    if (failures.size() >= 3) {
                        break;
                    }
                    if (o instanceof Map<?, ?> m) {
                        Map<String, Object> condition = new LinkedHashMap<>();
                        condition.put("type", m.get("type"));
                        if (m.get("key") != null) {
                            condition.put("key", m.get("key"));
                        }
                        condition.put("message", m.get("message"));
                        if (m.get("expected") != null) {
                            condition.put("expected", m.get("expected"));
                        }
                        if (m.get("actual") != null) {
                            condition.put("actual", m.get("actual"));
                        }
                        failures.add(condition);
                    }
                }
            }
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("ruleId", row.get("ruleId"));
            compact.put("ruleName", row.get("ruleName"));
            compact.put("method", row.get("method"));
            compact.put("path", row.get("path"));
            compact.put("failedCount", failedCount);
            compact.put("failedConditions", failures);
            if (!failures.isEmpty()) {
                compact.put("firstFailure", failures.get(0).get("message"));
            }
            out.add(compact);
        }
        return out;
    }

    private String missHint(String environmentCode, int totalRules,
                            List<Map<String, Object>> candidates) {
        String tail = "探针拦截业务出站请求时会回退真实服务；/mock 入口不会透传，直接返回 404。";
        if (totalRules == 0) {
            return "环境 '" + environmentCode + "' 下没有生效规则。" + tail;
        }
        if (candidates.isEmpty()) {
            return "环境 '" + environmentCode + "' 下共 " + totalRules + " 条规则，但都没有成为候选。" + tail;
        }
        Map<String, Object> top = candidates.get(0);
        Object failure = top.get("firstFailure");
        String reason = failure == null ? "条件均满足但未生效（可能已停用或过期）" : String.valueOf(failure);
        return "未命中任何规则。最接近的是 #" + top.get("ruleId") + "「" + top.get("ruleName")
                + "」：" + reason + "。" + tail;
    }

    /** All non-body conditions that a rule declares matched. Used only for compatibility fallback. */
    private boolean matchesIgnoringBody(HttpMockRule rule, HttpServletRequest request, String path) {
        return methodMatches(rule, request) && pathMatches(rule.getPath(), path)
                && sourceIpMatches(rule, request)
                && headersMatch(rule, request) && queryMatch(rule, request);
    }

    /**
     * Read-only overlay that adds one header the caller did not send (scenario Case injection).
     * Only {@code getHeader/getHeaders/getHeaderNames} are overridden; the injected header shows up
     * in the sanitized invocation-log dump on purpose, so hit evidence records which Case the
     * active scenario asked for.
     */
    private static final class InjectedHeaderRequest extends HttpServletRequestWrapper {

        private final String headerName;
        private final String headerValue;

        InjectedHeaderRequest(HttpServletRequest request, String headerName, String headerValue) {
            super(request);
            this.headerName = headerName;
            this.headerValue = headerValue;
        }

        @Override
        public String getHeader(String name) {
            if (name != null && name.equalsIgnoreCase(headerName)) {
                return headerValue;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (name != null && name.equalsIgnoreCase(headerName)) {
                return Collections.enumeration(List.of(headerValue));
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            LinkedHashSet<String> names = new LinkedHashSet<>();
            Enumeration<String> original = super.getHeaderNames();
            if (original != null) {
                while (original.hasMoreElements()) {
                    names.add(original.nextElement());
                }
            }
            names.add(headerName);
            return Collections.enumeration(names);
        }
    }

    /**
     * The Case a rule is keyed on, i.e. the value it demands in the SDK's internal marker header.
     * Null means the rule is not a hand-switchable Case (it is the interface's default answer, or it is
     * selected by business fields instead). Delegated to {@link MockCaseMarker} so the runtime echo and
     * the console's reading of a hit can never disagree about which rule owns which Case.
     */
    private String caseNameOf(HttpMockRule rule) {
        return MockCaseMarker.caseNameOf(rule, jsonSupport);
    }

    private ResponseEntity<byte[]> respond(Project project, String environmentCode, HttpMockRule rule,
                                           HttpServletRequest request,
                                           String method, String path, String queryString,
                                           String headers, String body, long startedAt,
                                           String diagnostics, String matchMode,
                                           String clientTraceId, String tradeBatch,
                                           HttpServletResponse servletResponse,
                                           ScenarioContext scenarioCtx,
                                           Map<String, Object> diagnosticsRoot) {
        Map<String, String> scenarioVars = scenarioCtx == null ? null : scenarioCtx.variables();
        // Reserved before any delay: each matched call consumes exactly one step. Idempotency
        // replays never reach respond(), so replaying a stored response does not advance it.
        ResponseSequenceService.Selection sequence = responseSequenceService.select(rule);
        ResponseStep step = sequence == null ? null : sequence.step();
        int delayMs = step != null && step.delayMs() != null ? step.delayMs() : rule.getDelayMs();
        int statusCode = step != null && step.statusCode() != null
                ? step.statusCode() : rule.getStatusCode();
        String contentType = step != null && step.contentType() != null
                && !step.contentType().isBlank() ? step.contentType() : rule.getContentType();
        String bodySource = step != null && step.responseBody() != null
                ? step.responseBody() : rule.getResponseBody();
        // 挂起并发护栏：拿不到名额就跳过 sleep 立即应答（不排队），并在响应头与日志里
        // 明说「慢响应被护栏跳过」，而不是伪装成规则没配延迟。
        boolean delayHeld = delayMs > 0 && holdConcurrencyGuard.tryBegin();
        try {
            if (delayHeld) {
                Thread.sleep(delayMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP",
                    method + " " + path, false, rule.getId(), rule.getName(), "DELAY_INTERRUPTED",
                    requestSummary(method, path, queryString), headers, body,
                    "500 mock delay interrupted", elapsedMsCeil(startedAt),
                    method, path, sanitizeQuery(queryString), diagnostics,
                    null, null, request.getRemoteAddr(), clientTraceId, tradeBatch);
            return error(HttpStatus.INTERNAL_SERVER_ERROR,
                    Map.of("matched", false, "message", "Mock delay interrupted"), traceId);
        } finally {
            if (delayHeld) {
                holdConcurrencyGuard.end();
            }
        }
        boolean delayThrottled = delayMs > 0 && !delayHeld;

        String responseBody = templateRenderer.render(
                bodySource == null ? "" : bodySource,
                templateContext(request, method, path, body, rule), scenarioVars);
        // R23 响应字段抽取：本请求命中的成员若配了抽取，就从「渲染后的最终响应」抽标量写入场景
        // 动态变量。抽取跟着「响应已生成」这件事走——即便随后故障注入掐断连接，联动状态也已推进，
        // 日志与回显头会如实记录；幂等重放不走 respond，因此不会重复抽取。
        List<Map<String, Object>> extractions = runScenarioExtractions(scenarioCtx, rule, responseBody);
        // R26 步骤推进：只有「期望步注入的 Case 真的由对应成员规则应答」才推进游标——回落默认应答
        // 不算走完这一步。幂等重放不走 respond，因此不会重复推进（与抽取同口径）。
        if (scenarioCtx != null && scenarioCtx.step() != null && scenarioCtx.step().injected()
                && Objects.equals(scenarioCtx.stepRuleId(), rule.getId())) {
            Integer nextCursor = scenarioCtx.step().nextCursor();
            if (nextCursor != null) {
                flowService.setCursor(scenarioCtx.id(), nextCursor);
            }
        }
        if (!extractions.isEmpty() && diagnosticsRoot != null
                && diagnosticsRoot.get("scenario") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> evidence = (Map<String, Object>) diagnosticsRoot.get("scenario");
            evidence.put("extractions", extractions);
            diagnostics = serializeDiagnostics(diagnosticsRoot);
        }
        HttpHeaders responseHeaders = new HttpHeaders();
        // Custom headers first; Content-Type and platform headers below always win.
        ResponseHeaderPolicy.apply(responseHeaders, rule.getResponseHeaders());
        if (step != null && step.responseHeaders() != null) {
            // A step may override a static header with the same name (for example Set-Cookie).
            step.responseHeaders().forEach((name, values) -> {
                if (name == null || name.isBlank()) {
                    return;
                }
                responseHeaders.remove(name);
                for (String value : values) {
                    responseHeaders.add(name, value == null ? "" : value);
                }
            });
        }
        try {
            responseHeaders.setContentType(MediaType.parseMediaType(contentType));
        } catch (IllegalArgumentException e) {
            responseHeaders.setContentType(MediaType.APPLICATION_JSON);
        }
        if (scenarioVars != null && !scenarioVars.isEmpty()) {
            // 自定义响应头的值同样支持场景占位符（R22，如 Location: /orders/{{var.orderId}}）。
            // 平台自有头在这之后才写入，因此这里只会渲染规则配置的值。
            Map<String, String> requestCtx = templateContext(request, method, path, body, rule);
            for (Map.Entry<String, List<String>> entry
                    : new java.util.ArrayList<>(responseHeaders.entrySet())) {
                List<String> rendered = entry.getValue() == null ? List.of()
                        : entry.getValue().stream()
                                .map(value -> templateRenderer.render(
                                        value == null ? "" : value, requestCtx, scenarioVars))
                                .toList();
                responseHeaders.put(entry.getKey(), rendered);
            }
        }
        responseHeaders.set("X-Mock-Rule-Id", String.valueOf(rule.getId()));
        responseHeaders.set("X-Mock-Delay-Ms", String.valueOf(delayMs));
        if (delayThrottled) {
            responseHeaders.set(HoldConcurrencyGuard.HEADER, "delay");
        }
        // Explicit hit marker for agents: a rule is allowed to return any status (including 404),
        // so the agent cannot infer "rewritten" from the status code alone.
        responseHeaders.set("X-Mock-Result", "HIT");
        responseHeaders.set(MATCH_MODE_HEADER, matchMode);
        // 场景回显（R22）：命中发生在「生效场景」之下时，回显场景 id 与声明的变量名（值不进头，
        // 避免噪音；场景名可能含中文，头值须 ASCII，名字在日志 diagnostics 与 config 里）。
        // 与冻结的入站 X-Mock-Scenario 无关。
        if (scenarioCtx != null) {
            responseHeaders.set(SCENARIO_ACTIVE_HEADER, String.valueOf(scenarioCtx.id()));
            if (scenarioCtx.variables() != null && !scenarioCtx.variables().isEmpty()) {
                responseHeaders.set(SCENARIO_VARS_HEADER,
                        String.join(",", new java.util.TreeSet<>(scenarioCtx.variables().keySet())));
            }
            if (!extractions.isEmpty()) {
                // 抽取结果回显（R23）：只放变量名与状态，值不进头（可能含敏感/长内容）。
                responseHeaders.set(SCENARIO_EXTRACT_HEADER, extractions.stream()
                        .map(row -> row.get("var") + "=" + row.get("status"))
                        .sorted().collect(java.util.stream.Collectors.joining(",")));
            }
            if (scenarioCtx.step() != null && scenarioCtx.step().reportable()) {
                // 步骤回显（R26）：interpretable 的步骤结果（有序模式或有条件时才有这个头）。
                responseHeaders.set(SCENARIO_STEP_HEADER, scenarioCtx.step().headerValue());
            }
        }
        // Which Case answered. Only the rule's own marker value is echoed: a fallback rule that never
        // read the header must not claim the Case the browser asked for, so the SDK panel can tell
        // "this Case exists" apart from "my selection was ignored" by comparing the two.
        String answeredCase = caseNameOf(rule);
        if (answeredCase != null) {
            responseHeaders.set(MockClientConfigService.CASE_HEADER, answeredCase);
        }
        if (sequence != null) {
            responseHeaders.set(ResponseSequenceService.STEP_HEADER,
                    String.valueOf(sequence.stepNumber()));
            responseHeaders.set(ResponseSequenceService.TOTAL_HEADER,
                    String.valueOf(sequence.totalSteps()));
            responseHeaders.set(ResponseSequenceService.CALLS_HEADER,
                    String.valueOf(sequence.callNumber()));
            responseHeaders.set(ResponseSequenceService.MODE_HEADER, sequence.mode());
        }
        // The header is the caller-facing half of the version evidence; the log row keeps the
        // immutable version id as well so a trace can be joined to the exact snapshot.
        RuleVersion ruleVersion = ruleVersionRepository
                .findFirstByResourceTypeAndResourceIdOrderByVersionNumberDesc(
                        HttpRuleService.RESOURCE_TYPE, rule.getId())
                .orElse(null);
        if (ruleVersion != null) {
            responseHeaders.set(RULE_VERSION_HEADER, String.valueOf(ruleVersion.getVersionNumber()));
        }

        // Fault injection sits at the very end of the hit chain: matching, priority, Case selection,
        // the reserved sequence step, the template rendering and delayMs all happened already, so a
        // fault only decides whether the finished response ever reaches the caller. A sequence step
        // may carry its own fault; a step without one (null) follows the rule-level fault, while an
        // explicit "none" step answers normally even while the rule itself is faulted.
        FaultInjection fault = effectiveFault(step, rule);
        int faultHoldMs = 0;
        boolean faultThrottled = false;
        if (fault != null) {
            faultHoldMs = FaultInjectionSupport.holdMsOf(fault);
            boolean faultHeld = faultHoldMs > 0 && holdConcurrencyGuard.tryBegin();
            faultThrottled = faultHoldMs > 0 && !faultHeld;
            try {
                if (faultHeld) {
                    Thread.sleep(faultHoldMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                String interruptedTrace = logService.recordDetailed(project.getId(), environmentCode,
                        "HTTP", method + " " + path, true, rule.getId(), rule.getName(),
                        "FAULT_HOLD_INTERRUPTED",
                        requestSummary(method, path, queryString), headers, body,
                        "500 mock fault hold interrupted", elapsedMsCeil(startedAt),
                        method, path, sanitizeQuery(queryString), diagnostics,
                        ruleVersion == null ? null : ruleVersion.getId(),
                        ruleVersion == null ? null : ruleVersion.getVersionNumber(),
                        request.getRemoteAddr(), clientTraceId, tradeBatch);
                return error(HttpStatus.INTERNAL_SERVER_ERROR,
                        Map.of("matched", true, "message", "Mock fault hold interrupted"),
                        interruptedTrace);
            } finally {
                if (faultHeld) {
                    holdConcurrencyGuard.end();
                }
            }
            // Evidence headers are written before the connection breaks so a caller that reads the
            // partial response (and the console log below) can tell "mock broke it on purpose" from a
            // real downstream failure.
            responseHeaders.set(FaultInjectionSupport.HEADER, fault.mode());
            responseHeaders.set(FaultInjectionSupport.HOLD_HEADER, String.valueOf(faultHoldMs));
            if (faultThrottled) {
                responseHeaders.set(HoldConcurrencyGuard.HEADER, delayThrottled ? "delay+timeout" : "timeout");
            }
        }

        byte[] responseBytes = responseBody.getBytes(StandardCharsets.UTF_8);
        String responseSummary = fault == null
                ? statusCode + " " + snippet(responseBody)
                        + (delayThrottled ? "（护栏跳过 " + delayMs + " ms 挂起）" : "")
                // 000 keeps the console's status badge honest: the caller never got a usable status.
                : FAULT_SUMMARY_PREFIX + "「" + FaultInjectionSupport.label(fault) + "」：响应头已发出，"
                        + "响应体（" + responseBytes.length + " 字节）未返回，连接由服务端关闭"
                        + (faultHoldMs > 0
                                ? (faultThrottled
                                        ? "，挂起并发已达上限、未挂起直接断开"
                                        : "，先挂起 " + faultHoldMs + " ms")
                                : "");

        String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP",
                method + " " + path, true, rule.getId(), rule.getName(), null,
                requestSummary(method, path, queryString), headers, body,
                responseSummary, elapsedMsCeil(startedAt),
                method, path, sanitizeQuery(queryString), diagnostics,
                ruleVersion == null ? null : ruleVersion.getId(),
                ruleVersion == null ? null : ruleVersion.getVersionNumber(),
                request.getRemoteAddr(), clientTraceId, tradeBatch);
        responseHeaders.set("X-Mock-Trace-Id", traceId);

        if (fault != null) {
            if (servletResponse != null) {
                abortConnection(servletResponse, statusCode, responseHeaders, responseBytes.length);
                // No body: the response is already committed, so Spring must not append anything.
                return ResponseEntity.status(statusCode).headers(responseHeaders).body(null);
            }
            return ResponseEntity.status(statusCode).headers(responseHeaders).body(new byte[0]);
        }

        if (fault == null && contentType != null
                && contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
            // 传原始模板（未渲染）：每个事件帧独立渲染，{{seq}}/{{now}} 每帧取新值。
            return streamSse(project, environmentCode, rule, request, method, path, queryString,
                    headers, body, startedAt, diagnostics, clientTraceId, tradeBatch, ruleVersion,
                    servletResponse, responseHeaders, statusCode,
                    bodySource == null ? "" : bodySource, delayMs, scenarioVars);
        }

        return ResponseEntity.status(statusCode)
                .headers(responseHeaders)
                .body(responseBytes);
    }

    /** SSE 事件数与事件间隔的内部上限，防止配置失误把连接挂死。 */
    private static final int SSE_MAX_EVENTS = 1000;
    private static final int SSE_MAX_INTERVAL_MS = 5000;
    private static final int SSE_DEFAULT_INTERVAL_MS = 200;

    /**
     * SSE 流式应答（R42）：规则的 Content-Type 为 {@code text/event-stream} 时，渲染后的响应体
     * 按「空行分隔」切成事件帧模板，逐帧渲染（{@code {{seq}}}/`{{now}}` 每帧重新取值）、逐帧
     * flush，真实流式推给调用方。配置走规则的自定义响应头：{@code X-Mock-Sse-Count} 总事件数
     * （缺省为体里的帧数，至少 1）、{@code X-Mock-Sse-Interval} 事件间隔毫秒（缺省 200，上限
     * 5000）。故障注入优先于流（命中故障时走既有断连路径不进流）。仅在带真实 servlet 的入口
     * 生效；无 servlet 的调用方回退单帧应答。响应结束后连接由服务端收尾（不保活）。
     */
    private ResponseEntity<byte[]> streamSse(Project project, String environmentCode,
                                             HttpMockRule rule, HttpServletRequest request,
                                             String method, String path, String queryString,
                                             String headers, String body, long startedAt,
                                             String diagnostics, String clientTraceId,
                                             String tradeBatch, RuleVersion ruleVersion,
                                             HttpServletResponse servletResponse,
                                             HttpHeaders responseHeaders, int statusCode,
                                             String renderedBody, int delayMs,
                                             Map<String, String> scenarioVars) {
        int intervalMs = sseHeaderInt(responseHeaders, "X-Mock-Sse-Interval", SSE_DEFAULT_INTERVAL_MS);
        intervalMs = Math.max(0, Math.min(intervalMs, SSE_MAX_INTERVAL_MS));
        int blockCount = Math.max(1, sseBlocks(renderedBody).size());
        int count = sseHeaderInt(responseHeaders, "X-Mock-Sse-Count", blockCount);
        count = Math.max(1, Math.min(count, SSE_MAX_EVENTS));
        // 生效值作为证据头回显（缺省配置时调用方也能看到实际事件数 / 间隔）。
        responseHeaders.set("X-Mock-Sse-Count", String.valueOf(count));
        responseHeaders.set("X-Mock-Sse-Interval", String.valueOf(intervalMs));

        // 无真实 servlet（探针内部转发等）：退化为一次性应答，内容为第一帧，头里说明流被折叠。
        if (servletResponse == null) {
            responseHeaders.set("X-Mock-Sse-Folded", "true");
            String first = ensureSseFrame(templateRenderer.render(
                    sseBlocks(renderedBody).get(0), templateContext(request, method, path, body, rule),
                    scenarioVars));
            byte[] folded = first.getBytes(StandardCharsets.UTF_8);
            String foldedSummary = statusCode + " SSE 折叠应答（无流式通道）：1/" + count + " 个事件，"
                    + folded.length + " 字节";
            String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP",
                    method + " " + path, true, rule.getId(), rule.getName(), null,
                    requestSummary(method, path, queryString), headers, body,
                    foldedSummary, elapsedMsCeil(startedAt),
                    method, path, sanitizeQuery(queryString), diagnostics,
                    ruleVersion == null ? null : ruleVersion.getId(),
                    ruleVersion == null ? null : ruleVersion.getVersionNumber(),
                    request.getRemoteAddr(), clientTraceId, tradeBatch);
            responseHeaders.set("X-Mock-Trace-Id", traceId);
            return ResponseEntity.status(statusCode).headers(responseHeaders).body(folded);
        }

        Map<String, String> ctx = templateContext(request, method, path, body, rule);
        long streamStarted = System.nanoTime();
        int written = 0;
        try {
            servletResponse.setStatus(statusCode);
            for (Map.Entry<String, List<String>> entry : responseHeaders.entrySet()) {
                for (String value : entry.getValue()) {
                    servletResponse.addHeader(entry.getKey(), value);
                }
            }
            servletResponse.setContentType("text/event-stream;charset=UTF-8");
            java.io.PrintWriter writer = servletResponse.getWriter();
            for (int i = 1; i <= count; i++) {
                List<String> blocks = sseBlocks(renderedBody);
                String template = blocks.get((i - 1) % blocks.size());
                String rendered = templateRenderer.render(template, ctx, scenarioVars);
                writer.write(ensureSseFrame(rendered));
                writer.flush();
                servletResponse.flushBuffer();
                written = i;
                if (i < count && intervalMs > 0) {
                    Thread.sleep(intervalMs);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // 客户端提前断开等 IO 异常：记录已发出的事件数，不再抛错（连接已不可用）。
        }
        long streamMs = (System.nanoTime() - streamStarted) / 1_000_000;
        String firstEvent = sseBlocks(renderedBody).get(0);
        String summary = statusCode + " SSE 流：" + written + "/" + count + " 个事件，间隔 "
                + intervalMs + " ms，流式耗时 " + streamMs + " ms，首帧："
                + snippet(ensureSseFrame(firstEvent));
        String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP",
                method + " " + path, true, rule.getId(), rule.getName(), null,
                requestSummary(method, path, queryString), headers, body,
                summary, elapsedMsCeil(startedAt),
                method, path, sanitizeQuery(queryString), diagnostics,
                ruleVersion == null ? null : ruleVersion.getId(),
                ruleVersion == null ? null : ruleVersion.getVersionNumber(),
                request.getRemoteAddr(), clientTraceId, tradeBatch);
        servletResponse.setHeader("X-Mock-Trace-Id", traceId);
        // 响应已提交（流已写出），Spring 不得再追加任何内容。
        return ResponseEntity.status(statusCode).headers(responseHeaders).body(null);
    }

    /** 按空行（\n\n 或 \r\n\r\n）把 SSE 模板切成事件帧模板；没有空行时整块算一帧。 */
    private static List<String> sseBlocks(String body) {
        if (body == null || body.isBlank()) {
            return List.of("");
        }
        List<String> blocks = new ArrayList<>();
        for (String block : body.split("\\r?\\n\\r?\\n")) {
            if (!block.isBlank()) {
                blocks.add(block);
            }
        }
        return blocks.isEmpty() ? List.of(body) : blocks;
    }

    /** 单帧必须是合法 SSE 帧：无字段前缀的内容包成 data: 行，帧尾保证空行结束。 */
    private static String ensureSseFrame(String rendered) {
        String text = rendered == null ? "" : rendered.stripTrailing();
        boolean framed = text.lines().anyMatch(line -> {
            String trimmed = line.trim();
            return trimmed.startsWith("data:") || trimmed.startsWith("event:")
                    || trimmed.startsWith("id:") || trimmed.startsWith("retry:")
                    || trimmed.startsWith(":");
        });
        String frame = framed ? text : text.lines()
                .map(line -> "data: " + line)
                .collect(java.util.stream.Collectors.joining("\n"));
        return frame + "\n\n";
    }

    private static int sseHeaderInt(HttpHeaders headers, String name, int defaultValue) {
        String raw = headers.getFirst(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** WebSocket mock（R43）：按环境选「ANY/GET + 路径匹配」的生效规则；找不到返回 null。 */
    public HttpMockRule matchWebSocketRule(Project project, Environment environment, String path) {
        Instant now = Instant.now();
        return ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environment.getId())
                .stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .filter(rule -> "ANY".equalsIgnoreCase(rule.getMethod())
                        || "GET".equalsIgnoreCase(rule.getMethod()))
                .filter(rule -> pathMatches(rule.getPath(), path))
                .findFirst()
                .orElse(null);
    }

    /** WebSocket 消息的模板上下文：request.body 为收到的消息文本，request.path 为 WS 路径。 */
    public Map<String, String> webSocketTemplateContext(String path, String messageText) {
        Map<String, String> ctx = new LinkedHashMap<>();
        ctx.put("request.method", "WS");
        ctx.put("request.path", path);
        ctx.put("request.body", messageText);
        return ctx;
    }

    /** WebSocket mock 的项目解析：按编码找项目，找不到返回 null。 */
    public Project findWebSocketProject(String projectCode) {
        return projectRepository.findByCode(projectCode).orElse(null);
    }

    /**
     * 场景响应字段抽取（backlog #2 / R23）：本请求命中的成员若配了抽取规则，就从「最终渲染后的
     * 响应体」按 from 路径抽标量写入场景动态变量。每条规则产出一行审计记录 {var, from, status}：
     * {@code ok} 已写入；{@code fail:not-json} 响应体不是可解析的 JSON；{@code fail:not-found}
     * 路径断裂或指向的不是标量；{@code fail:limit} 场景抽取变量数已达上限且是新变量名。
     * 失败一律保留旧值（不写入、不清空），因此「半坏联动」事后仍可从日志与回显头复现。
     */
    private List<Map<String, Object>> runScenarioExtractions(ScenarioContext scenarioCtx,
                                                             HttpMockRule rule, String responseBody) {
        if (scenarioCtx == null || rule == null
                || scenarioCtx.extracts() == null || scenarioCtx.extracts().isEmpty()) {
            return List.of();
        }
        List<ScenarioService.ExtractRule> extractRules =
                scenarioCtx.extracts().getOrDefault(rule.getId(), List.of());
        if (extractRules.isEmpty()) {
            return List.of();
        }
        JsonNode root = jsonSupport.readTreeStrictOrNull(responseBody);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ScenarioService.ExtractRule extractRule : extractRules) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("var", extractRule.variable());
            row.put("from", extractRule.from());
            String status;
            if (root == null) {
                status = "fail:not-json";
            } else {
                java.util.Optional<String> value = JsonPathLite.readScalar(root, extractRule.from());
                if (value.isEmpty()) {
                    status = "fail:not-found";
                } else if (!extractionService.put(
                        scenarioCtx.id(), extractRule.variable(), value.get())) {
                    status = "fail:limit";
                } else {
                    status = "ok";
                }
            }
            row.put("status", status);
            rows.add(row);
        }
        return rows;
    }

    /**
     * Which connection-level fault applies to one hit: the reserved sequence step wins when it
     * declares one, an explicit {@code none} step suppresses the rule-level fault, and a step
     * without any fault setting simply inherits the rule.
     */
    private static FaultInjection effectiveFault(ResponseStep step, HttpMockRule rule) {
        FaultInjection stepFault = step == null ? null : step.faultInjection();
        if (stepFault == null || stepFault.mode() == null || stepFault.mode().isBlank()) {
            return rule.getFaultInjection();
        }
        return stepFault.active() ? stepFault : null;
    }

    /**
     * Breaks the connection the way a dying downstream does: the status line and the platform
     * evidence headers are committed, {@code Content-Length} promises a body that never arrives, and
     * Tomcat closes the socket. Callers therefore see a truncated reply (curl exit 18, browser
     * {@code TypeError}, Java {@code IOException}) rather than a clean error response.
     */
    private void abortConnection(HttpServletResponse servletResponse, int statusCode,
                                 HttpHeaders headers, int declaredBodyBytes) {
        servletResponse.setStatus(statusCode);
        headers.forEach((name, values) -> {
            if (name == null || name.isBlank() || values == null) {
                return;
            }
            for (String value : values) {
                servletResponse.addHeader(name, value == null ? "" : value);
            }
        });
        servletResponse.setHeader("Content-Length", String.valueOf(Math.max(1, declaredBodyBytes)));
        servletResponse.setHeader("Connection", "close");
        try {
            // Commit what we have. Any IOException here just means the peer already went away, which
            // is exactly the behaviour being injected.
            servletResponse.flushBuffer();
        } catch (Exception e) {
            log.debug("Fault injection abort on {} finished with {}", servletResponse, e.getMessage());
        }
    }

    /**
     * Request values available to {@code {{request.*}}} tokens. Keys are lower-cased because
     * header and query names are matched case-insensitively; a missing value deliberately expands
     * to an empty string rather than leaking the token into client-facing JSON.
     */
    private Map<String, String> templateContext(HttpServletRequest request, String method,
                                                String path, String body, HttpMockRule rule) {
        Map<String, String> context = new LinkedHashMap<>();
        context.put("request.method", method == null ? "" : method);
        context.put("request.path", path == null ? "" : path);
        context.put("request.body", body == null ? "" : body);
        String queryString = request.getQueryString();
        if (queryString != null && !queryString.isEmpty()) {
            for (String pair : queryString.split("&")) {
                int separator = pair.indexOf('=');
                String name = decodeQueryPart(separator < 0 ? pair : pair.substring(0, separator));
                String value = separator < 0 ? "" : decodeQueryPart(pair.substring(separator + 1));
                if (!name.isEmpty()) {
                    context.putIfAbsent("request.query." + name.toLowerCase(Locale.ROOT), value);
                }
            }
        }
        var headerNames = request.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String name = headerNames.nextElement();
                String value = request.getHeader(name);
                if (name != null && value != null) {
                    context.putIfAbsent("request.header." + name.toLowerCase(Locale.ROOT), value);
                }
            }
        }
        pathVariables(rule.getPath(), path).forEach((name, value) ->
                context.putIfAbsent("request.pathvar." + name.toLowerCase(Locale.ROOT), value));
        return context;
    }

    private static String decodeQueryPart(String value) {
        try {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    /** Captures {@code {name}} segments from a matched path; wildcard segments capture nothing. */
    static Map<String, String> pathVariables(String pattern, String path) {
        Map<String, String> variables = new LinkedHashMap<>();
        if (pattern == null || path == null) {
            return variables;
        }
        String normalized = pattern.endsWith("/") && pattern.length() > 1
                ? pattern.substring(0, pattern.length() - 1) : pattern;
        captureSegments(normalized.split("/", -1), 0, path.split("/", -1), 0, variables);
        return variables;
    }

    private static boolean captureSegments(String[] pattern, int pi, String[] path, int si,
                                           Map<String, String> variables) {
        if (pi == pattern.length) {
            return si == path.length;
        }
        String segment = pattern[pi];
        if ("**".equals(segment)) {
            for (int skip = si; skip <= path.length; skip++) {
                if (captureSegments(pattern, pi + 1, path, skip, variables)) {
                    return true;
                }
            }
            return false;
        }
        if (si >= path.length) {
            return false;
        }
        if (segment.startsWith("{") && segment.endsWith("}") && segment.length() > 2) {
            String name = segment.substring(1, segment.length() - 1);
            String previous = variables.putIfAbsent(name, path[si]);
            if (captureSegments(pattern, pi + 1, path, si + 1, variables)) {
                return true;
            }
            if (previous == null) {
                variables.remove(name);
            }
            return false;
        }
        boolean matches = "*".equals(segment) || segment.equals(path[si]);
        return matches && captureSegments(pattern, pi + 1, path, si + 1, variables);
    }

    private boolean matches(HttpMockRule rule, HttpServletRequest request, String path, BodyContext body) {
        return methodMatches(rule, request) && pathMatches(rule.getPath(), path)
                && sourceIpMatches(rule, request)
                && headersMatch(rule, request) && queryMatch(rule, request)
                && matchConditionsMatch(rule, request, body)
                && evaluateBody(rule, body).status() == BodyMatch.MATCH;
    }

    /**
     * Optional operator conditions (header/query/body) are strict: a failure never falls back to
     * a lower-priority rule (the dispatch loop only falls back for legacy body-only rules).
     */
    private boolean matchConditionsMatch(HttpMockRule rule, HttpServletRequest request, BodyContext body) {
        List<MatchCondition> conditions = storedMatchConditions(rule);
        if (conditions == null) {
            return false;
        }
        if (conditions.isEmpty()) {
            return true;
        }
        JsonNode json = null;
        if (MatchConditionMatcher.needsBody(conditions)
                || MatchConditionMatcher.needsGraphql(conditions)) {
            if (body.tooLarge) {
                return false;
            }
            json = body.json();
            // GraphQL 操作条件允许 GET（仅查询参数）与非 JSON 体：body 为 null 时由
            // MatchConditionMatcher 回退到查询参数；BODY 条件仍然严格要求合法 JSON。
            if (json == null && MatchConditionMatcher.needsBody(conditions)) {
                return false;
            }
        }
        return MatchConditionMatcher.matches(conditions, requestHeaders(request),
                queryValues(request.getQueryString()), json);
    }

    /** Null means the stored JSON cannot be parsed; an empty list means no conditions. */
    private List<MatchCondition> storedMatchConditions(HttpMockRule rule) {
        String json = rule.getMatchConditions();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<MatchCondition> conditions = jsonSupport.readList(json, MatchCondition.class);
            return conditions == null ? List.of() : conditions;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean hasMatchConditions(HttpMockRule rule) {
        List<MatchCondition> conditions = storedMatchConditions(rule);
        return conditions == null || !conditions.isEmpty();
    }

    private Map<String, List<String>> requestHeaders(HttpServletRequest request) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        var names = request.getHeaderNames();
        if (names == null) {
            return headers;
        }
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            headers.put(name, java.util.Collections.list(request.getHeaders(name)));
        }
        return headers;
    }

    /** Raw query only: servlet parameters would also include form-encoded bodies. */
    private Map<String, List<String>> queryValues(String rawQuery) {
        Map<String, List<String>> query = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return query;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = decodeQuery(eq < 0 ? pair : pair.substring(0, eq));
            String value = eq < 0 ? "" : decodeQuery(pair.substring(eq + 1));
            query.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
        }
        return query;
    }

    private String decodeQuery(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    /** Only the TCP peer address is used; X-Forwarded-For is never trusted for matching. */
    private boolean sourceIpMatches(HttpMockRule rule, HttpServletRequest request) {
        return IpMatcher.matches(rule.getSourceIps(), request.getRemoteAddr());
    }

    private String missReasonFor(HttpMockRule rule, HttpServletRequest request, String path, BodyContext body) {
        if (!methodMatches(rule, request) || !pathMatches(rule.getPath(), path)) {
            return null;
        }
        if (!sourceIpMatches(rule, request)) {
            return "IP_MISMATCH";
        }
        if (!headersMatch(rule, request)) {
            return "HEADERS_MISMATCH";
        }
        if (!queryMatch(rule, request)) {
            return "QUERY_MISMATCH";
        }
        if (!matchConditionsMatch(rule, request, body)) {
            return "CONDITIONS_MISMATCH";
        }
        return switch (evaluateBody(rule, body).status()) {
            case MISMATCH -> "BODY_MISMATCH";
            case INVALID -> "BODY_INVALID";
            case TOO_LARGE -> "BODY_TOO_LARGE";
            case MATCH -> null;
        };
    }

    /**
     * Deterministic selection order for enabled rules:
     * priority desc, body match present, more header/query conditions, more literal path
     * segments, fewer wildcard segments, then id asc. This prevents a broad rule with the
     * same priority from shadowing a more specific body rule.
     */
    private List<HttpMockRule> orderBySpecificity(List<HttpMockRule> source) {
        List<HttpMockRule> ordered = new ArrayList<>(source);
        ordered.sort(Comparator
                .comparingInt(HttpMockRule::getPriority).reversed()
                // At equal priority, an IP-targeted rule is more specific than a catch-all.
                .thenComparing(Comparator.comparingInt(this::ipSpecificity).reversed())
                .thenComparing(Comparator.comparingInt(this::bodySpecificity).reversed())
                .thenComparing(Comparator.comparingInt(this::conditionSpecificity).reversed())
                .thenComparing(Comparator.comparingInt(this::literalPathSegments).reversed())
                .thenComparingInt(this::wildcardSegments)
                .thenComparing(HttpMockRule::getId, Comparator.nullsLast(Long::compareTo)));
        return ordered;
    }

    private int ipSpecificity(HttpMockRule rule) {
        return rule.getSourceIps() == null || rule.getSourceIps().isBlank() ? 0 : 1;
    }

    private int bodySpecificity(HttpMockRule rule) {
        return "NONE".equalsIgnoreCase(rule.getBodyMatchType()) && !hasMatchBody(rule) ? 0 : 1;
    }

    private boolean hasMatchBody(HttpMockRule rule) {
        List<BodyCondition> conditions = bodyConditions(rule);
        return conditions != null && !conditions.isEmpty();
    }

    /** Null means the stored text cannot be parsed; empty means no field conditions. */
    private List<BodyCondition> bodyConditions(HttpMockRule rule) {
        String json = rule.getMatchBody();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return jsonSupport.readList(json, BodyCondition.class);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private int conditionSpecificity(HttpMockRule rule) {
        List<MatchCondition> conditions = storedMatchConditions(rule);
        return jsonSupport.readStringMap(rule.getMatchHeaders()).size()
                + jsonSupport.readStringMap(rule.getMatchQuery()).size()
                + (conditions == null ? 0 : conditions.size());
    }

    private int literalPathSegments(HttpMockRule rule) {
        int literal = 0;
        for (String segment : rule.getPath().split("/", -1)) {
            if (!segment.isEmpty() && !isWildcardSegment(segment)) {
                literal++;
            }
        }
        return literal;
    }

    private int wildcardSegments(HttpMockRule rule) {
        int wildcard = 0;
        for (String segment : rule.getPath().split("/", -1)) {
            if (isWildcardSegment(segment)) {
                wildcard++;
            }
        }
        return wildcard;
    }

    private boolean isWildcardSegment(String segment) {
        return "*".equals(segment) || "**".equals(segment)
                || (segment.startsWith("{") && segment.endsWith("}"));
    }

    /**
     * Evaluates both body mechanisms as one AND: the legacy bodyMatchType/value pair and the
     * optional JSON field conditions. A rule with neither keeps matching as before. Parse
     * failures are reported as INVALID instead of being silently ignored.
     */
    private BodyEvaluation evaluateBody(HttpMockRule rule, BodyContext body) {
        String type = rule.getBodyMatchType() == null ? "NONE"
                : rule.getBodyMatchType().trim().toUpperCase(Locale.ROOT);
        boolean hasLegacy = !"NONE".equals(type) && !type.isEmpty();
        List<BodyCondition> conditions = bodyConditions(rule);
        if (conditions == null) {
            return new BodyEvaluation(BodyMatch.INVALID, List.of(bodyFailure("body", "matchBody",
                    rule.getMatchBody(), null, "规则 matchBody 不是合法 JSON，请重新保存该规则")));
        }
        boolean hasConditions = !conditions.isEmpty();
        if (!hasLegacy && !hasConditions) {
            return new BodyEvaluation(BodyMatch.MATCH, List.of());
        }
        if (body.tooLarge) {
            return new BodyEvaluation(BodyMatch.TOO_LARGE, List.of(bodyFailure("body",
                    "bodyMatch", "≤ 1MB", "> 1MB", "请求体超过 1MB 匹配上限")));
        }
        List<BodyConditionMatcher.Failure> failures = new ArrayList<>();
        if (hasConditions) {
            JsonNode actual = body.json();
            if (actual == null) {
                return new BodyEvaluation(BodyMatch.INVALID, List.of(bodyFailure("body",
                        "matchBody", "JSON body", snippet(body.text),
                        "规则要求按 JSON 字段匹配，但实际请求体不是合法 JSON")));
            }
            failures.addAll(BodyConditionMatcher.evaluate(conditions, actual));
        }
        if (hasLegacy) {
            BodyMatch legacy = legacyBodyMatch(rule, type, body);
            if (legacy == BodyMatch.INVALID) {
                return new BodyEvaluation(BodyMatch.INVALID, List.of(bodyFailure("body", type,
                        snippet(rule.getBodyMatchValue()), snippet(body.text),
                        "规则要求请求体是合法 JSON，但实际请求体不是")));
            }
            if (legacy == BodyMatch.MISMATCH) {
                failures.add(bodyFailure("body", type, snippet(rule.getBodyMatchValue()),
                        snippet(body.text), "请求体与规则不匹配"));
            }
        }
        return failures.isEmpty()
                ? new BodyEvaluation(BodyMatch.MATCH, List.of())
                : new BodyEvaluation(BodyMatch.MISMATCH, failures);
    }

    private BodyConditionMatcher.Failure bodyFailure(String path, String operator, String expected,
                                                     String actual, String message) {
        return new BodyConditionMatcher.Failure("BODY", path, operator, expected, actual, message);
    }

    /** Legacy bodyMatchType semantics; matchBody conditions are evaluated separately. */
    private BodyMatch legacyBodyMatch(HttpMockRule rule, String type, BodyContext body) {
        if ("NONE".equals(type) || type.isEmpty()) {
            return BodyMatch.MATCH;
        }
        String expectedText = rule.getBodyMatchValue();
        if (expectedText == null) {
            return BodyMatch.MISMATCH;
        }
        return switch (type) {
            case "EXACT" -> expectedText.equals(body.text) ? BodyMatch.MATCH : BodyMatch.MISMATCH;
            case "CONTAINS" -> !expectedText.isEmpty() && body.text.contains(expectedText)
                    ? BodyMatch.MATCH : BodyMatch.MISMATCH;
            case "JSON" -> jsonMatch(expectedText, body);
            default -> BodyMatch.MATCH;
        };
    }

    private BodyMatch jsonMatch(String expectedJson, BodyContext body) {
        JsonNode actual = body.json();
        if (actual == null) {
            return BodyMatch.INVALID;
        }
        JsonNode expected = jsonSupport.readTreeStrictOrNull(expectedJson);
        if (expected == null) {
            return BodyMatch.MISMATCH;
        }
        return jsonSubset(expected, actual) ? BodyMatch.MATCH : BodyMatch.MISMATCH;
    }

    /**
     * Subset rule for JSON body matching. Objects: every expected field must exist and
     * match; extra fields are allowed. A string value {@code "*"} accepts any value as long
     * as the field is present. Arrays: same length and index-by-index match. Scalars: same
     * JSON type and value (numbers compared numerically).
     */
    private boolean jsonSubset(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isTextual() && "*".equals(expected.asText())) {
            return true;
        }
        if (expected.isObject()) {
            if (!actual.isObject()) {
                return false;
            }
            var fields = expected.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                JsonNode actualField = actual.get(field.getKey());
                if (actualField == null || !jsonSubset(field.getValue(), actualField)) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isArray()) {
            if (!actual.isArray() || expected.size() != actual.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!jsonSubset(expected.get(i), actual.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        return expected.equals(actual);
    }

    private boolean methodMatches(HttpMockRule rule, HttpServletRequest request) {
        String method = rule.getMethod();
        return "ANY".equalsIgnoreCase(method) || method.equalsIgnoreCase(request.getMethod());
    }

    private boolean headersMatch(HttpMockRule rule, HttpServletRequest request) {
        for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchHeaders()).entrySet()) {
            String actual = request.getHeader(entry.getKey());
            if (actual == null) {
                return false;
            }
            if (!"*".equals(entry.getValue())
                    && !actual.toLowerCase().contains(entry.getValue().toLowerCase())) {
                return false;
            }
        }
        return true;
    }

    private boolean queryMatch(HttpMockRule rule, HttpServletRequest request) {
        for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchQuery()).entrySet()) {
            String[] values = request.getParameterValues(entry.getKey());
            if (values == null) {
                return false;
            }
            if ("*".equals(entry.getValue())) {
                continue;
            }
            boolean anyMatch = false;
            for (String value : values) {
                if (value.equalsIgnoreCase(entry.getValue())) {
                    anyMatch = true;
                    break;
                }
            }
            if (!anyMatch) {
                return false;
            }
        }
        return true;
    }

    static boolean pathMatches(String pattern, String path) {
        if (pattern == null) {
            return false;
        }
        String normalized = pattern.endsWith("/") && pattern.length() > 1
                ? pattern.substring(0, pattern.length() - 1) : pattern;
        if (normalized.equals(path)) {
            return true;
        }
        String[] patternSegments = normalized.split("/", -1);
        String[] pathSegments = path.split("/", -1);
        return matchSegments(patternSegments, 0, pathSegments, 0);
    }

    private static boolean matchSegments(String[] pattern, int pi, String[] path, int si) {
        if (pi == pattern.length) {
            return si == path.length;
        }
        String segment = pattern[pi];
        if ("**".equals(segment)) {
            for (int skip = si; skip <= path.length; skip++) {
                if (matchSegments(pattern, pi + 1, path, skip)) {
                    return true;
                }
            }
            return false;
        }
        if (si >= path.length) {
            return false;
        }
        boolean segmentMatches = (segment.startsWith("{") && segment.endsWith("}"))
                || "*".equals(segment)
                || segment.equals(path[si]);
        return segmentMatches && matchSegments(pattern, pi + 1, path, si + 1);
    }

    private String extractPath(HttpServletRequest request, String projectCode) {
        String prefix = request.getContextPath() + "/mock/" + projectCode;
        String uri = request.getRequestURI();
        String raw = uri.startsWith(prefix) ? uri.substring(prefix.length()) : "/";
        if (raw.isEmpty()) {
            raw = "/";
        }
        return UriUtils.decode(raw, StandardCharsets.UTF_8);
    }

    private byte[] readBody(HttpServletRequest request, int limit) {
        if (request.getContentLengthLong() == 0) {
            return new byte[0];
        }
        try {
            // One extra byte distinguishes "exactly at the limit" from "over the limit".
            return request.getInputStream().readNBytes(limit);
        } catch (IOException e) {
            log.debug("Unable to read mock request body: {}", e.getMessage());
            return new byte[0];
        }
    }

    private boolean mayHaveUnreadBody(HttpServletRequest request, byte[] prefix) {
        long declared = request.getContentLengthLong();
        return declared < 0 || prefix.length < Math.min(declared, (long) MAX_BODY_BYTES + 1);
    }

    /** Appends the rest of a partially read request body, capped at the matching limit. */
    private byte[] readRemainingBody(HttpServletRequest request, byte[] prefix, int limit) {
        if (prefix.length >= limit
                || request.getContentLengthLong() >= 0
                && prefix.length >= Math.min(request.getContentLengthLong(), (long) limit)) {
            return prefix;
        }
        try {
            byte[] tail = request.getInputStream().readNBytes(limit - prefix.length);
            if (tail.length == 0) {
                return prefix;
            }
            byte[] combined = Arrays.copyOf(prefix, prefix.length + tail.length);
            System.arraycopy(tail, 0, combined, prefix.length, tail.length);
            return combined;
        } catch (IOException e) {
            log.debug("Unable to read the rest of the mock request body: {}", e.getMessage());
            return prefix;
        }
    }

    private enum BodyMatch {
        MATCH, MISMATCH, INVALID, TOO_LARGE
    }

    private record BodyEvaluation(BodyMatch status, List<BodyConditionMatcher.Failure> failures) {
    }

    private static final class BodyContext {
        private final String text;
        private final boolean tooLarge;
        private final JsonSupport jsonSupport;
        private JsonNode parsedJson;
        private boolean jsonParsed;

        private BodyContext(byte[] rawBody, JsonSupport jsonSupport) {
            this.tooLarge = rawBody.length > MAX_BODY_BYTES;
            this.text = tooLarge ? null : new String(rawBody, StandardCharsets.UTF_8);
            this.jsonSupport = jsonSupport;
        }

        private JsonNode json() {
            if (tooLarge || jsonParsed) {
                return parsedJson;
            }
            jsonParsed = true;
            parsedJson = jsonSupport.readTreeStrictOrNull(text);
            return parsedJson;
        }
    }

    private String requestSummary(String method, String path, String queryString) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(path);
        String safeQuery = sanitizeQuery(queryString);
        if (safeQuery != null && !safeQuery.isBlank()) {
            sb.append('?').append(safeQuery);
        }
        return sb.toString();
    }

    /**
     * Tokens may be passed as ?token=... for /mock/**. Diagnostics must never store
     * usable credentials, so sensitive query values are replaced before logging.
     */
    private String sanitizeQuery(String queryString) {
        if (queryString == null || queryString.isBlank()) {
            return queryString;
        }
        StringBuilder out = new StringBuilder(queryString.length());
        String[] pairs = queryString.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String pair = pairs[i];
            if (i > 0) {
                out.append('&');
            }
            int eq = pair.indexOf('=');
            String rawKey = eq < 0 ? pair : pair.substring(0, eq);
            String key = decode(rawKey);
            if (isSensitiveQueryKey(key)) {
                out.append(rawKey).append("=***");
            } else {
                out.append(pair);
            }
        }
        return out.toString();
    }

    private boolean isSensitiveQueryKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(java.util.Locale.ROOT).replace("-", "").replace("_", "");
        return normalized.equals("token")
                || normalized.equals("accesstoken")
                || normalized.equals("refreshtoken")
                || normalized.equals("agenttoken")
                || normalized.equals("mocktoken")
                || normalized.equals("password")
                || normalized.equals("passwd")
                || normalized.equals("secret")
                || normalized.equals("clientsecret")
                || normalized.equals("apikey");
    }

    private String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String snippet(String body) {
        if (body == null) {
            return null;
        }
        return body.length() <= 1000 ? body : body.substring(0, 1000) + "...[truncated]";
    }

    private long elapsedMsCeil(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }

    /**
     * Explains why a request did or did not match: every candidate rule (same environment,
     * already ordered by specificity) and each condition it failed. Stored on the log so the UI
     * can show more than a single HEADERS_MISMATCH code.
     */
    private String buildDiagnostics(String method, String path, String sanitizedQuery,
                                    HttpServletRequest request, BodyContext body,
                                    List<HttpMockRule> rules, HttpMockRule matchedRule,
                                    ScenarioContext scenarioCtx) {
        return serializeDiagnostics(diagnosticsRoot(method, path, sanitizedQuery, request,
                body, rules, matchedRule, scenarioCtx));
    }

    /** diagnostics 的可变骨架（R23）：命中链路把根 Map 交给 respond，抽取结果在写日志前补进去。 */
    private Map<String, Object> diagnosticsRoot(String method, String path, String sanitizedQuery,
                                    HttpServletRequest request, BodyContext body,
                                    List<HttpMockRule> rules, HttpMockRule matchedRule,
                                    ScenarioContext scenarioCtx) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("method", method);
        root.put("path", path);
        if (sanitizedQuery != null && !sanitizedQuery.isBlank()) {
            root.put("query", sanitizedQuery);
        }
        // 场景证据（R22）：日志详情里能看到当时生效的场景、是否由场景注入了 Case、以及变量表。
        if (scenarioCtx != null) {
            Map<String, Object> scenarioEvidence = new LinkedHashMap<>();
            scenarioEvidence.put("name", scenarioCtx.name());
            if (scenarioCtx.injectedCase() != null) {
                scenarioEvidence.put("injectedCase", scenarioCtx.injectedCase());
            }
            if (scenarioCtx.variables() != null && !scenarioCtx.variables().isEmpty()) {
                scenarioEvidence.put("variables", scenarioCtx.variables());
            }
            if (scenarioCtx.extracted() != null && !scenarioCtx.extracted().isEmpty()) {
                // R23：哪些变量此刻来自「前一步响应抽取」而不是静态定义——值已在 variables 里。
                scenarioEvidence.put("extractedNames",
                        String.join(",", new java.util.TreeSet<>(scenarioCtx.extracted().keySet())));
            }
            if (scenarioCtx.step() != null && scenarioCtx.step().reportable()) {
                // R26 步骤证据：第几步、期望第几步（1 基）、结果；有序模式附是否循环。
                ScenarioService.StepDecision step = scenarioCtx.step();
                Map<String, Object> stepEvidence = new LinkedHashMap<>();
                stepEvidence.put("index", step.index() + 1);
                stepEvidence.put("total", step.total());
                stepEvidence.put("expected", Math.min(step.expected() + 1, step.total()));
                stepEvidence.put("outcome", step.outcome());
                if (step.ordered()) {
                    stepEvidence.put("loop", step.loop());
                }
                scenarioEvidence.put("step", stepEvidence);
            }
            root.put("scenario", scenarioEvidence);
        }
        root.put("totalRules", rules.size());
        List<Map<String, Object>> candidates = new ArrayList<>();
        int limit = Math.min(rules.size(), CANDIDATE_LIMIT);
        for (int i = 0; i < limit; i++) {
            HttpMockRule rule = rules.get(i);
            List<Map<String, Object>> failures = new ArrayList<>();
            if (!methodMatches(rule, request)) {
                failures.add(condition("METHOD", "method", rule.getMethod(), request.getMethod(),
                        "请求方法与规则不匹配"));
            }
            if (!pathMatches(rule.getPath(), path)) {
                failures.add(condition("PATH", "path", rule.getPath(), path,
                        "请求路径与规则不匹配"));
            }
            if (!sourceIpMatches(rule, request)) {
                failures.add(condition("SOURCE_IP", "sourceIps", rule.getSourceIps(),
                        request.getRemoteAddr(), "来源 IP 不匹配（仅使用 TCP 来源地址）"));
            }
            for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchHeaders()).entrySet()) {
                String actual = request.getHeader(entry.getKey());
                if (actual == null) {
                    failures.add(condition("HEADER", entry.getKey(), entry.getValue(), null,
                            "缺少请求头 " + entry.getKey()));
                } else if (!"*".equals(entry.getValue())
                        && !actual.toLowerCase().contains(entry.getValue().toLowerCase())) {
                    failures.add(condition("HEADER", entry.getKey(), entry.getValue(), actual,
                            "请求头 " + entry.getKey() + " 不等于/不包含期望值"));
                }
            }
            for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchQuery()).entrySet()) {
                String[] values = request.getParameterValues(entry.getKey());
                if (values == null) {
                    failures.add(condition("QUERY", entry.getKey(), entry.getValue(), null,
                            "缺少查询参数 " + entry.getKey()));
                } else if (!"*".equals(entry.getValue())) {
                    boolean any = false;
                    for (String value : values) {
                        if (value.equalsIgnoreCase(entry.getValue())) {
                            any = true;
                            break;
                        }
                    }
                    if (!any) {
                        failures.add(condition("QUERY", entry.getKey(), entry.getValue(),
                                String.join(",", values), "查询参数 " + entry.getKey() + " 不匹配"));
                    }
                }
            }
            List<MatchCondition> matchConditions = storedMatchConditions(rule);
            if (matchConditions == null) {
                failures.add(condition("CONDITION", "matchConditions",
                        "valid JSON conditions", "unparseable",
                        "规则 matchConditions 不是合法 JSON，请重新保存该规则"));
            } else if (!matchConditions.isEmpty()) {
                JsonNode conditionBody = null;
                boolean needsBody = MatchConditionMatcher.needsBody(matchConditions);
                boolean needsGraphql = MatchConditionMatcher.needsGraphql(matchConditions);
                if (needsBody || needsGraphql) {
                    conditionBody = body.tooLarge ? null : body.json();
                }
                boolean conditionsEvaluable = !body.tooLarge
                        && (!needsBody || conditionBody != null);
                if (body.tooLarge) {
                    failures.add(condition("CONDITION", "body", "≤ 1MB", "> 1MB",
                            "请求体超过 1MB 匹配上限"));
                } else if (needsBody && conditionBody == null) {
                    failures.add(condition("CONDITION", "body", "JSON body",
                            snippet(body.text), "条件要求按 JSON 字段匹配，但请求体不是合法 JSON"));
                }
                if (conditionsEvaluable) {
                    for (MatchConditionMatcher.Failure failure : MatchConditionMatcher.evaluate(
                            matchConditions, requestHeaders(request),
                            queryValues(request.getQueryString()), conditionBody)) {
                        Map<String, Object> item = condition("CONDITION", failure.field(),
                                failure.expected(), failure.actual(), failure.message());
                        item.put("source", failure.type());
                        item.put("operator", failure.operator());
                        failures.add(item);
                    }
                }
            }
            BodyEvaluation bodyEvaluation = evaluateBody(rule, body);
            if (bodyEvaluation.status() != BodyMatch.MATCH) {
                if (bodyEvaluation.failures().isEmpty()) {
                    failures.add(condition("BODY", rule.getBodyMatchType(),
                            snippet(rule.getBodyMatchValue()), snippet(body.text),
                            "请求体与规则不匹配"));
                } else {
                    for (BodyConditionMatcher.Failure failure : bodyEvaluation.failures()) {
                        Map<String, Object> item = condition(failure.type(), failure.path(),
                                failure.expected(), failure.actual(), failure.message());
                        item.put("path", failure.path());
                        item.put("operator", failure.operator());
                        failures.add(item);
                    }
                }
            }
            Map<String, Object> candidate = new LinkedHashMap<>();
            candidate.put("ruleId", rule.getId());
            candidate.put("ruleName", rule.getName());
            candidate.put("method", rule.getMethod());
            candidate.put("path", rule.getPath());
            candidate.put("priority", rule.getPriority());
            boolean matched = matchedRule != null && matchedRule.getId().equals(rule.getId());
            candidate.put("matched", matched);
            candidate.put("failedConditions", failures);
            if (!matched && matchedRule != null && failures.isEmpty()) {
                // All conditions of this rule are satisfied, but the earlier (higher priority /
                // more specific) rule answered first. This is a shadowing relationship, not a
                // condition failure, so never leave matched=false with an empty failure list.
                candidate.put("shadowedBy", matchedRule.getId());
                candidate.put("shadowedByName", matchedRule.getName());
            }
            candidates.add(candidate);
        }
        root.put("candidates", candidates);
        if (matchedRule != null) {
            root.put("matchedRuleId", matchedRule.getId());
        }
        return root;
    }

    private String serializeDiagnostics(Map<String, Object> root) {
        try {
            return jsonSupport.write(root);
        } catch (RuntimeException e) {
            log.debug("Unable to serialize HTTP diagnostics: {}", e.getMessage());
            return null;
        }
    }

    private Map<String, Object> condition(String type, String key, String expected, String actual,
                                          String message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        if (key != null) {
            item.put("key", key);
        }
        item.put("expected", snippet(expected));
        item.put("actual", snippet(actual));
        item.put("message", message);
        return item;
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload) {
        return error(status, payload, null);
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload, String traceId) {
        return error(status, payload, traceId, null);
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload, String traceId,
                                        Map<String, String> extraHeaders) {
        byte[] body;
        try {
            body = jsonSupport.write(payload).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            log.warn("Unable to serialize mock error body", e);
            body = "{\"matched\":false}".getBytes(StandardCharsets.UTF_8);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // Every non-hit outcome (no rule, unknown env, blocked production) is a passthrough for
        // the agent; the marker keeps that decision independent of the status code and body.
        headers.set("X-Mock-Result", "MISS");
        if (traceId != null) {
            headers.set("X-Mock-Trace-Id", traceId);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(headers::set);
        }
        return ResponseEntity.status(status)
                .headers(headers)
                .body(body);
    }
}
