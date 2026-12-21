package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.MockClientCaseView;
import com.example.mockplatform.dto.MockClientConditionView;
import com.example.mockplatform.dto.MockClientConfigView;
import com.example.mockplatform.dto.MockClientInterfaceView;
import com.example.mockplatform.dto.MockClientSequenceView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Aggregates enabled HTTP rule paths for the frontend mock client. This endpoint is a coarse
 * path hint only: actual matching (method, headers, body, source IP) still happens in
 * {@link HttpMockService} when the rewritten request reaches {@code /mock/**}.
 *
 * <p>Besides the path whitelist it also answers {@code interfaces[].cases[]}: the same rules grouped by
 * {@code method + path}, each with the Case name the SDK can select. Nothing here is a new entity — a
 * Case is a rule, and a Case is only clickable when the rule already carries the internal
 * {@code X-Mock-Case} condition (see {@code docs/mock-client-errors.md} section N).</p>
 */
@Slf4j
@Service
public class MockClientConfigService {

    /**
     * The single outward wording for "this projectCode/envCode pair is not mocked". Shared by the
     * unknown-project and unknown-environment branches on purpose so the answer cannot be used to
     * tell them apart. See {@code docs/mock-client-errors.md} (错误码索引) for the troubleshooting path.
     */
    public static final String UNKNOWN_TARGET_MESSAGE =
            "项目或环境不存在：请核对 projectCode 与 envCode（两者任一不存在都是这个答案）";

    /** Header the SDK/plugin injects to pick a Case. Kept in sync with {@code MOCK_CASE_HEADER}. */
    public static final String CASE_HEADER = "X-Mock-Case";

    /** Payload caps: a Case list is a convenience view, not an export endpoint. */
    static final int MAX_INTERFACES = 200;
    static final int MAX_CASES_PER_INTERFACE = 20;
    static final int MAX_CONDITION_VALUE_LENGTH = 80;

    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final JsonSupport jsonSupport;

    public MockClientConfigService(ProjectRepository projectRepository,
                                   ProjectService projectService,
                                   EnvironmentRepository environmentRepository,
                                   HttpMockRuleRepository ruleRepository,
                                   JsonSupport jsonSupport) {
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.environmentRepository = environmentRepository;
        this.ruleRepository = ruleRepository;
        this.jsonSupport = jsonSupport;
    }

    @Transactional(readOnly = true)
    public MockClientConfigView config(String projectCode, String envCode) {
        if (projectCode == null || projectCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing project code");
        }
        // An unknown project or environment answers the same 200 / enabled=false shape as a stopped
        // one. This endpoint can be read without a session, so a distinct 404 would make it a
        // project-code enumerator; the developer still gets the reason in `message`.
        //
        // Both branches share ONE wording on purpose. "project missing" and "environment missing"
        // previously read differently, which (a) let a caller confirm a projectCode exists simply by
        // guessing envCodes, and (b) made people file two names for the same onboarding symptom.
        // The echoed projectCode/envCode plus the logs tell the platform operator which half failed.
        Project project = projectRepository.findByCode(projectCode).orElse(null);
        if (project == null) {
            log.info("mock-client config: unknown projectCode requested");
            return unavailable(projectCode, envCode, UNKNOWN_TARGET_MESSAGE);
        }
        Environment environment;
        try {
            environment = resolveEnvironment(project, envCode);
        } catch (NotFoundException ex) {
            log.info("mock-client config: unknown environmentCode requested for a known project");
            return unavailable(project.getCode(), envCode, UNKNOWN_TARGET_MESSAGE);
        }
        if (environment.isProduction()) {
            // Production must never hand out mock paths, even if legacy rules still exist there.
            return unavailable(project.getCode(), environment.getCode(),
                    "该环境标记为生产环境，平台不会下发 mock 路径");
        }

        Instant now = Instant.now();
        List<HttpMockRule> active = ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environment.getId())
                .stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();

        Set<String> paths = new TreeSet<>();
        Set<String> patterns = new TreeSet<>();
        for (HttpMockRule rule : active) {
            String path = rule.getPath() == null ? "" : rule.getPath().trim();
            if (path.isEmpty()) {
                continue;
            }
            if (isPattern(path)) {
                patterns.add(path);
            } else {
                paths.add(path);
            }
        }
        return new MockClientConfigView(true, project.getCode(), environment.getCode(),
                List.copyOf(paths), List.copyOf(patterns), null, interfaces(active));
    }

    /**
     * Groups rules by {@code method + path} in the order the platform would try them (priority desc,
     * id asc), so the SDK panel and the console list Cases in hit order rather than alphabetically.
     */
    private List<MockClientInterfaceView> interfaces(List<HttpMockRule> rules) {
        Map<String, List<HttpMockRule>> grouped = new LinkedHashMap<>();
        for (HttpMockRule rule : rules) {
            String path = rule.getPath() == null ? "" : rule.getPath().trim();
            if (path.isEmpty()) {
                continue;
            }
            String method = rule.getMethod() == null || rule.getMethod().isBlank()
                    ? "GET" : rule.getMethod().trim().toUpperCase(Locale.ROOT);
            grouped.computeIfAbsent(method + "\n" + path, ignored -> new ArrayList<>()).add(rule);
            if (grouped.size() > MAX_INTERFACES) {
                break;
            }
        }
        List<MockClientInterfaceView> views = new ArrayList<>();
        for (Map.Entry<String, List<HttpMockRule>> entry : grouped.entrySet()) {
            String[] key = entry.getKey().split("\n", 2);
            List<MockClientCaseView> cases = new ArrayList<>();
            for (HttpMockRule rule : entry.getValue()) {
                if (cases.size() >= MAX_CASES_PER_INTERFACE) {
                    break;
                }
                cases.add(caseView(rule));
            }
            views.add(new MockClientInterfaceView(key[0], key[1], key[0] + " " + key[1], cases));
        }
        return List.copyOf(views);
    }

    private MockClientCaseView caseView(HttpMockRule rule) {
        List<MockClientConditionView> conditions = conditions(rule);
        String marker = markerCase(rule);
        boolean switchable = marker != null;
        // A rule with no condition at all is the interface's default answer; a rule keyed only on the
        // internal marker is a hand-switchable Case; anything else is picked by the caller's real request.
        String name = switchable ? marker : caseLabel(rule.getName());
        return new MockClientCaseView(name, rule.getId(), rule.getPriority(), rule.isEnabled(),
                conditions.isEmpty() && !switchable, switchable, rule.getStatusCode(), rule.getDelayMs(),
                conditions, sequenceView(rule));
    }

    /** The Case name this rule answers to, or null when it does not read the marker header. */
    private String markerCase(HttpMockRule rule) {
        JsonNode headers = jsonSupport.readTreeStrictOrNull(rule.getMatchHeaders());
        if (headers != null && headers.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = headers.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (CASE_HEADER.equalsIgnoreCase(field.getKey()) && field.getValue().isValueNode()) {
                    String value = field.getValue().asText("").trim();
                    if (!value.isEmpty()) {
                        return value;
                    }
                }
            }
        }
        JsonNode conditions = jsonSupport.readTreeStrictOrNull(rule.getMatchConditions());
        if (conditions != null && conditions.isArray()) {
            for (JsonNode condition : conditions) {
                String source = text(condition, "source");
                String field = text(condition, "field");
                String operator = text(condition, "operator");
                if (!"header".equalsIgnoreCase(source) || !CASE_HEADER.equalsIgnoreCase(field)) {
                    continue;
                }
                // Only an equality condition can be answered by one marker value; `contains`/`regex`
                // would advertise a Case name the browser cannot actually send.
                if (operator != null && !"equals".equalsIgnoreCase(operator)) {
                    continue;
                }
                String value = condition.path("value").asText("").trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    /** Display-only condition summary. Never includes response content; header values stay hidden. */
    private List<MockClientConditionView> conditions(HttpMockRule rule) {
        List<MockClientConditionView> out = new ArrayList<>();
        JsonNode query = jsonSupport.readTreeStrictOrNull(rule.getMatchQuery());
        if (query != null && query.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = query.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                out.add(new MockClientConditionView("query", field.getKey(), "equals",
                        truncate(field.getValue().asText(""))));
            }
        }
        JsonNode legacyBody = jsonSupport.readTreeStrictOrNull(rule.getMatchBody());
        if (legacyBody != null && legacyBody.isArray()) {
            for (JsonNode condition : legacyBody) {
                out.add(new MockClientConditionView("body", text(condition, "path"),
                        orDefault(text(condition, "operator"), "equals"),
                        truncate(valueText(condition))));
            }
        }
        JsonNode conditions = jsonSupport.readTreeStrictOrNull(rule.getMatchConditions());
        if (conditions != null && conditions.isArray()) {
            for (JsonNode condition : conditions) {
                String kind = orDefault(text(condition, "source"), "header").toLowerCase(Locale.ROOT);
                String field = text(condition, "field");
                if (CASE_HEADER.equalsIgnoreCase(field)) {
                    continue; // the marker is the Case itself, not a business condition
                }
                out.add(new MockClientConditionView(kind, field,
                        orDefault(text(condition, "operator"), "equals"), truncate(valueText(condition))));
            }
        }
        String bodyMatchType = rule.getBodyMatchType();
        if (bodyMatchType != null && !"NONE".equalsIgnoreCase(bodyMatchType)) {
            out.add(new MockClientConditionView("body", "$", bodyMatchType.toLowerCase(Locale.ROOT),
                    truncate(rule.getBodyMatchValue())));
        }
        if (rule.getSourceIps() != null && !rule.getSourceIps().isBlank()) {
            out.add(new MockClientConditionView("ip", "sourceIp", "in", truncate(rule.getSourceIps())));
        }
        return List.copyOf(out);
    }

    private MockClientSequenceView sequenceView(HttpMockRule rule) {
        if (rule.getResponseSequence() == null || rule.getResponseSequence().isEmpty()) {
            return null;
        }
        return new MockClientSequenceView(rule.getResponseSequence().steps().size(),
                orDefault(rule.getResponseSequence().mode(), "last"));
    }

    /**
     * A Case label the browser could actually send as a header value. Names that cannot be represented
     * (Chinese rule names, spaces, over 64 chars) answer null: the Case stays listed for reading only,
     * instead of advertising a marker value that would fail at request time.
     */
    private static String caseLabel(String ruleName) {
        if (ruleName == null || ruleName.isBlank()) {
            return null;
        }
        String slug = ruleName.trim().replaceAll("[\\s/]+", "-");
        return slug.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}") ? slug : null;
    }

    private static String valueText(JsonNode node) {
        JsonNode value = node.path("value");
        if (value.isMissingNode() || value.isNull()) {
            return "";
        }
        return value.isValueNode() ? value.asText("") : value.toString();
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asText("");
        return value.isBlank() ? null : value;
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_CONDITION_VALUE_LENGTH
                ? value : value.substring(0, MAX_CONDITION_VALUE_LENGTH) + "…";
    }

    private MockClientConfigView unavailable(String projectCode, String envCode, String message) {
        return new MockClientConfigView(false, projectCode, envCode, List.of(), List.of(), message);
    }

    private Environment resolveEnvironment(Project project, String envCode) {
        String code = envCode == null ? null : envCode.trim();
        if (code == null || code.isEmpty()) {
            return projectService.resolveEnvironment(project.getId(), null);
        }
        return environmentRepository.findByProjectIdAndCode(project.getId(), code)
                .orElseThrow(() -> new NotFoundException(
                        "Environment code '" + code + "' not found in project " + project.getCode()));
    }

    private static boolean isPattern(String path) {
        return path.indexOf('*') >= 0 || path.indexOf('{') >= 0 || path.indexOf('}') >= 0;
    }
}
