package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.OpenApiImportPreview;
import com.example.mockplatform.dto.ResponseSequence;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure, framework-free parser that turns an OpenAPI 3.x or Swagger 2 document into HTTP mock
 * rule drafts. Nothing here reads or writes a database; {@link OpenApiImportService} decides
 * which drafts are new, conflicting or unchanged.
 *
 * <p>Supported scope (MVP): JSON and YAML documents, local {@code $ref} pointers only, path
 * level parameters, a single example/schema-derived response body, and simple strict-mode match
 * conditions. External references, externalValue examples, binary responses and multipart
 * responses are reported as unsupported instead of being silently degraded.</p>
 */
public final class OpenApiSpecParser {

    public static final int MAX_OPERATIONS = 2000;
    public static final int MAX_REF_DEPTH = 10;
    public static final int MAX_OBJECT_DEPTH = 6;
    public static final int MAX_NODES = 2000;
    public static final int MAX_SAMPLE_BYTES = 256 * 1024;
    private static final int MAX_PROPERTIES = 20;
    private static final int MAX_NAME_LENGTH = 128;

    private static final List<String> METHODS =
            List.of("get", "post", "put", "delete", "patch", "head", "options", "trace");
    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

    private static final Set<String> SKIP_RESPONSE_HEADERS = Set.of(
            "content-type", "content-length", "transfer-encoding", "connection", "keep-alive",
            "proxy-authenticate", "proxy-authorization", "te", "trailer", "upgrade");

    private static final Set<String> BINARY_MEDIA_PREFIXES = Set.of(
            "image/", "audio/", "video/");

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final JsonNode root;
    private final boolean v3;
    private final String specVersion;
    private final String basePath;
    private final Options options;
    private final ObjectMapper textMapper = new ObjectMapper();
    private final List<String> warnings = new ArrayList<>();
    private final Set<String> usedNames = new HashSet<>();

    private OpenApiSpecParser(JsonNode root, Options options) {
        this.root = root;
        this.options = options == null ? new Options(false, false, false) : options;
        if (root == null || !root.isObject()) {
            throw invalid("文档根节点必须是 JSON/YAML 对象");
        }
        JsonNode openapi = root.get("openapi");
        JsonNode swagger = root.get("swagger");
        if (openapi != null && openapi.isTextual() && openapi.asText().trim().startsWith("3.")) {
            this.v3 = true;
            this.specVersion = openapi.asText().trim();
        } else if (swagger != null && "2.0".equals(swagger.asText())) {
            this.v3 = false;
            this.specVersion = "2.0";
        } else {
            throw invalid("无法识别文档版本：需要 OpenAPI 3.x（openapi 字段）或 Swagger 2（swagger: \"2.0\"）");
        }
        this.basePath = this.options.stripBasePath() ? "" : resolveBasePath();
    }

    public static ParsedSpec parse(JsonNode document, Options options) {
        return new OpenApiSpecParser(document, options).parseDocument();
    }

    public record Options(boolean onlyWithExample, boolean includeMatchConditions, boolean stripBasePath) {
    }

    public record ParsedOperation(
            String key,
            String method,
            String path,
            String name,
            String status,
            String reason,
            String notes,
            String sampleSource,
            boolean sampleTruncated,
            HttpRuleRequest rule
    ) {
    }

    public record ParsedSpec(
            String specVersion,
            String basePath,
            int totalOperations,
            List<ParsedOperation> operations,
            List<String> warnings
    ) {
    }

    // ------------------------------------------------------------------ document walk

    private ParsedSpec parseDocument() {
        JsonNode paths = root.get("paths");
        if (paths == null || !paths.isObject()) {
            throw invalid("文档缺少 paths 对象");
        }
        int operationCount = countOperations(paths);
        if (operationCount > MAX_OPERATIONS) {
            throw new ImportException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "OPENAPI_TOO_MANY_OPERATIONS",
                    "文档包含 " + operationCount + " 个操作，超过单次 " + MAX_OPERATIONS
                            + " 个的上限；请拆分文档后重试",
                    List.of(new ImportError("paths", null, "paths",
                            "operations=" + operationCount + " > " + MAX_OPERATIONS + "，不会静默截断")));
        }

        List<ParsedOperation> operations = new ArrayList<>();
        var fields = paths.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String pathTemplate = entry.getKey();
            if (pathTemplate.startsWith("x-")) {
                continue;
            }
            JsonNode pathItem;
            try {
                pathItem = deref(entry.getValue(), 0);
            } catch (Unsupported e) {
                warnings.add("跳过 path " + pathTemplate + "：" + e.getMessage());
                continue;
            }
            if (pathItem == null || !pathItem.isObject()) {
                warnings.add("跳过 path " + pathTemplate + "：不是有效的 PathItem 对象");
                continue;
            }
            String joined = joinPath(pathTemplate);
            String pathProblem = pathProblem(joined);
            for (String method : METHODS) {
                JsonNode operation = pathItem.get(method);
                if (operation == null || !operation.isObject()) {
                    continue;
                }
                String upper = method.toUpperCase(Locale.ROOT);
                if ("TRACE".equals(upper)) {
                    operations.add(unsupported(upper, joined, "trace 方法不在平台支持范围内", ""));
                    continue;
                }
                if (!ALLOWED_METHODS.contains(upper)) {
                    operations.add(unsupported(upper, joined, "不支持的方法 " + upper, ""));
                    continue;
                }
                if (pathProblem != null) {
                    operations.add(unsupported(upper, joined, pathProblem, ""));
                    continue;
                }
                operations.add(parseOperation(pathItem, operation, joined, upper));
            }
        }
        return new ParsedSpec(specVersion, basePath, operationCount, operations, List.copyOf(warnings));
    }

    private int countOperations(JsonNode paths) {
        int count = 0;
        var fields = paths.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getKey().startsWith("x-") || !entry.getValue().isObject()) {
                continue;
            }
            for (String method : METHODS) {
                if (entry.getValue().has(method) && entry.getValue().get(method).isObject()) {
                    count++;
                }
            }
        }
        return count;
    }

    private ParsedOperation parseOperation(JsonNode pathItem, JsonNode operation,
                                           String path, String method) {
        String name = uniqueName(text(operation.get("operationId")),
                text(operation.get("summary")), method, path);
        String notes = "";
        try {
            ResponseSample sample = v3
                    ? sampleForV3(operation, pathItem)
                    : sampleForV2(operation, pathItem);
            if (options.onlyWithExample() && !sample.explicitExample()) {
                return unsupported(method, path, "未提供显式示例（已按“仅导入带示例”过滤）", "");
            }
            Map<String, String> matchHeaders = null;
            Map<String, String> matchQuery = null;
            String bodyMatchType = "NONE";
            String bodyMatchValue = null;
            if (options.includeMatchConditions()) {
                StrictConditions strict = strictConditions(operation, pathItem);
                matchHeaders = strict.headers().isEmpty() ? null : strict.headers();
                matchQuery = strict.query().isEmpty() ? null : strict.query();
                if (strict.bodyFields() != null && !strict.bodyFields().isEmpty()) {
                    try {
                        bodyMatchType = "JSON";
                        bodyMatchValue = textMapper.writeValueAsString(strict.bodyFields());
                    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                        throw new Unsupported("请求体匹配条件序列化失败");
                    }
                }
            }
            StringBuilder allNotes = new StringBuilder(notes);
            appendNote(allNotes, sample.note());
            if (sample.truncated()) {
                appendNote(allNotes, "样例超出解析限制，已退化并标记截断");
            }
            ResponseSequence sequence = sequenceExtension(operation, allNotes);
            List<MatchCondition> matchConditions = matchConditionsExtension(operation, allNotes);
            FaultInjection fault = faultExtension(operation, allNotes);
            HttpRuleRequest rule = new HttpRuleRequest(
                    name, path, method,
                    matchHeaders, matchQuery,
                    bodyMatchType, bodyMatchValue,
                    sample.statusCode(), sample.contentType(), sample.body(),
                    sample.headers().isEmpty() ? null : sample.headers(),
                    0, 0, true, null, null, true, null, null, null,
                    sequence, matchConditions, fault);
            return new ParsedOperation(method + " " + path, method, path, name,
                    "new", "", allNotes.toString(), sample.source(), sample.truncated(), rule);
        } catch (Unsupported e) {
            return unsupported(method, path, e.getMessage(), notes);
        }
    }

    private ParsedOperation unsupported(String method, String path, String reason, String notes) {
        String name = uniqueName(null, null, method, path);
        return new ParsedOperation(method + " " + path, method, path, name,
                "unsupported", reason, notes, null, false, null);
    }

    /**
     * Reads the platform extension used by export. Invalid values are reported in the operation
     * notes and ignored: a third-party document may use the same x- prefix for something else.
     */
    private ResponseSequence sequenceExtension(JsonNode operation, StringBuilder notes) {
        JsonNode node = operation.get("x-mock-sequence");
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            ResponseSequence sequence = ResponseSequenceSupport.normalize(
                    textMapper.treeToValue(node, ResponseSequence.class));
            if (sequence != null) {
                appendNote(notes, "已从 x-mock-sequence 导入有状态响应序列（"
                        + sequence.steps().size() + " 步，" + sequence.mode() + "）");
            }
            return sequence;
        } catch (Exception e) {
            appendNote(notes, "x-mock-sequence 扩展无法解析，已忽略该序列");
            return null;
        }
    }

    // ------------------------------------------------------------------ paths

    /**
     * Reads the platform's 故障注入 extension. Anything unparseable is dropped with a note, exactly
     * like the sequence extension: an unknown {@code x-mock-fault} in a third-party document must not
     * make an interface start breaking connections.
     */
    private FaultInjection faultExtension(JsonNode operation, StringBuilder notes) {
        JsonNode node = operation.get("x-mock-fault");
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            FaultInjection fault = FaultInjectionSupport.normalize(
                    textMapper.treeToValue(node, FaultInjection.class));
            if (fault != null) {
                appendNote(notes, "已从 x-mock-fault 导入故障注入（"
                        + FaultInjectionSupport.label(fault)
                        + (fault.holdMs() == null ? "" : "，挂起 " + fault.holdMs() + " ms") + "）");
            }
            return fault;
        } catch (Exception e) {
            appendNote(notes, "x-mock-fault 扩展无法解析，已忽略该故障注入");
            return null;
        }
    }

    /**
     * Reads the platform extension used by export. Invalid rows are reported in the operation
     * notes and dropped: a third-party document may use the same x- prefix for something else,
     * and their own parameters/body fields remain untouched.
     */
    private List<MatchCondition> matchConditionsExtension(JsonNode operation, StringBuilder notes) {
        JsonNode node = operation.get("x-mock-match-conditions");
        if (node == null || node.isNull()) {
            return List.of();
        }
        try {
            List<MatchCondition> raw = textMapper.convertValue(node,
                    new com.fasterxml.jackson.core.type.TypeReference<List<MatchCondition>>() {
                    });
            List<MatchCondition> conditions = MatchConditionMatcher.normalize(raw);
            if (!conditions.isEmpty()) {
                appendNote(notes, "已从 x-mock-match-conditions 导入 " + conditions.size()
                        + " 条条件匹配");
            }
            return conditions;
        } catch (Exception e) {
            appendNote(notes, "x-mock-match-conditions 扩展不合法，已忽略：" + e.getMessage());
            return List.of();
        }
    }

    private String resolveBasePath() {
        if (v3) {
            JsonNode servers = root.get("servers");
            if (servers == null || !servers.isArray() || servers.isEmpty()) {
                return "";
            }
            JsonNode server = servers.get(0);
            String url = text(server.get("url"));
            if (url.isBlank()) {
                return "";
            }
            String resolved = substituteServerVariables(url, server.get("variables"));
            String path;
            try {
                java.net.URI uri = java.net.URI.create(resolved);
                path = uri.getPath();
                if (path == null) {
                    path = resolved;
                }
            } catch (IllegalArgumentException e) {
                path = resolved;
            }
            return normalizeBase(path);
        }
        return normalizeBase(text(root.get("basePath")));
    }

    private String substituteServerVariables(String url, JsonNode variables) {
        String result = url;
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("\\{([^}/]+)}").matcher(url);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String name = matcher.group(1);
            JsonNode variable = variables == null ? null : variables.get(name);
            String value = variable == null ? "" : text(variable.get("default"));
            if (value.isBlank()) {
                warnings.add("server URL 变量 {" + name + "} 没有默认值，已按空字符串处理");
            }
            matcher.appendReplacement(buffer, java.util.regex.Matcher.quoteReplacement(value));
        }
        matcher.appendTail(buffer);
        result = buffer.toString();
        return result;
    }

    private String joinPath(String pathTemplate) {
        String base = basePath;
        String path = pathTemplate == null ? "" : pathTemplate.trim();
        String joined;
        if (base.isEmpty()) {
            joined = path.startsWith("/") ? path : "/" + path;
        } else if (path.isEmpty()) {
            joined = base;
        } else {
            joined = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base)
                    + (path.startsWith("/") ? path : "/" + path);
        }
        joined = joined.replaceAll("/{2,}", "/");
        if (!joined.startsWith("/")) {
            joined = "/" + joined;
        }
        if (joined.length() > 1 && joined.endsWith("/")) {
            joined = joined.substring(0, joined.length() - 1);
        }
        return joined.isEmpty() ? "/" : joined;
    }

    /** Returns a human readable reason when the platform cannot express this path exactly. */
    private String pathProblem(String path) {
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.contains("*")) {
                return "路径段含字面 *，平台会按通配符处理，无法精确表达";
            }
            int open = segment.indexOf('{');
            int close = segment.lastIndexOf('}');
            if (open < 0 && close < 0) {
                continue;
            }
            boolean wraps = segment.startsWith("{") && segment.endsWith("}");
            boolean innerBraces = segment.indexOf('{', 1) >= 0
                    || segment.indexOf('}', 0) != segment.length() - 1;
            if (!wraps || innerBraces) {
                return "路径段内占位（如 " + segment + "）平台无法精确表达，已跳过";
            }
            if (segment.length() <= 2) {
                return "路径参数名为空，无法导入";
            }
        }
        return null;
    }

    private static String normalizeBase(String path) {
        if (path == null) {
            return "";
        }
        String value = path.trim();
        if (value.isEmpty() || "/".equals(value)) {
            return "";
        }
        value = value.replaceAll("/{2,}", "/");
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    // ------------------------------------------------------------------ responses

    private ResponseSample sampleForV3(JsonNode operation, JsonNode pathItem) {
        JsonNode responses = deref(operation.get("responses"), 0);
        Chosen chosen = chooseResponse(responses, this::hasJsonContentV3);
        JsonNode response = chosen.node();
        Map<String, List<String>> headers = responseHeadersV3(response.get("headers"));
        String note = chosen.fallback()
                ? "文档未提供任何 2xx 响应，已将 default 按 200 导入"
                : "";
        JsonNode content = deref(response.get("content"), 0);
        if (content == null || !content.isObject() || content.isEmpty()) {
            return new ResponseSample(chosen.statusCode(), "application/json", "",
                    "none", false, headers, joinNotes(note, "响应没有响应体"), false);
        }
        String mediaType = pickMediaType(keys(content));
        String normalized = normalizeMedia(mediaType);
        if (mediaType == null) {
            throw new Unsupported("响应 content 为空，无法选择媒体类型");
        }
        ensureSupportedMedia(normalized, content.get(mediaType));
        JsonNode media = deref(content.get(mediaType), 0);
        JsonNode schema = resolveSchema(media == null ? null : media.get("schema"));
        if (isBinarySchema(schema)) {
            throw new Unsupported("二进制响应平台不支持");
        }

        SampleValue value = extractSampleV3(media, schema);
        String body = renderBody(value.node(), normalized);
        boolean truncated = value.truncated();
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_SAMPLE_BYTES) {
            body = isJsonMedia(normalized) ? "{}" : "";
            truncated = true;
            note = joinNotes(note, "样例超过 256KB，已退化为空内容");
        }
        return new ResponseSample(chosen.statusCode(), normalized, body, value.source(),
                truncated, headers, note, value.explicitExample());
    }

    private ResponseSample sampleForV2(JsonNode operation, JsonNode pathItem) {
        JsonNode responses = operation.get("responses");
        Chosen chosen = chooseResponse(responses, this::hasJsonContentV2);
        JsonNode response = chosen.node();
        Map<String, List<String>> headers = responseHeadersV2(response.get("headers"));
        String note = chosen.fallback()
                ? "文档未提供任何 2xx 响应，已将 default 按 200 导入"
                : "";
        JsonNode schema = resolveSchema(response.get("schema"));
        List<String> produces = producedMediaTypes(operation);
        String mediaType = pickMediaType(produces);
        if (mediaType == null) {
            mediaType = schema != null ? "application/json" : "text/plain";
        }
        String normalized = normalizeMedia(mediaType);
        ensureSupportedMedia(normalized, response);
        if (isBinarySchema(schema)) {
            throw new Unsupported("二进制响应平台不支持");
        }

        SampleValue value = extractSampleV2(response, schema, mediaType);
        String body = renderBody(value.node(), normalized);
        boolean truncated = value.truncated();
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_SAMPLE_BYTES) {
            body = isJsonMedia(normalized) ? "{}" : "";
            truncated = true;
            note = joinNotes(note, "样例超过 256KB，已退化为空内容");
        }
        return new ResponseSample(chosen.statusCode(), normalized, body, value.source(),
                truncated, headers, note, value.explicitExample());
    }

    private record Chosen(String code, JsonNode node, boolean fallback, int statusCode) {
    }

    private Chosen chooseResponse(JsonNode responses, java.util.function.Predicate<JsonNode> hasJson) {
        if (responses == null || !responses.isObject() || responses.isEmpty()) {
            throw new Unsupported("operation 没有定义响应，已跳过");
        }
        List<String> twoHundreds = new ArrayList<>();
        var fields = responses.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String code = entry.getKey();
            if (code.matches("2\\d\\d") && entry.getValue().isObject()) {
                twoHundreds.add(code);
            }
        }
        twoHundreds.sort(Comparator
                .comparingInt(OpenApiSpecParser::statusPriority)
                .thenComparing(Comparator.naturalOrder()));
        List<String> withJson = twoHundreds.stream()
                .filter(code -> hasJson.test(responses.get(code)))
                .toList();
        if (!withJson.isEmpty()) {
            String code = withJson.get(0);
            return new Chosen(code, responses.get(code), false, Integer.parseInt(code));
        }
        if (!twoHundreds.isEmpty()) {
            String code = twoHundreds.get(0);
            return new Chosen(code, responses.get(code), false, Integer.parseInt(code));
        }
        JsonNode fallback = responses.get("default");
        if (fallback != null && fallback.isObject()) {
            return new Chosen("default", fallback, true, 200);
        }
        throw new Unsupported("只有 4xx/5xx 响应，已跳过");
    }

    private static int statusPriority(String code) {
        return switch (code) {
            case "200" -> 0;
            case "201" -> 1;
            case "202" -> 2;
            default -> 10;
        };
    }

    private boolean hasJsonContentV3(JsonNode response) {
        JsonNode content = response.get("content");
        if (content == null || !content.isObject()) {
            return false;
        }
        return keys(content).stream().map(OpenApiSpecParser::normalizeMedia)
                .anyMatch(OpenApiSpecParser::isJsonMedia);
    }

    private boolean hasJsonContentV2(JsonNode response) {
        JsonNode schema = response.get("schema");
        return schema != null && !schema.isNull();
    }

    private record SampleValue(JsonNode node, String source, boolean explicitExample,
                               boolean truncated) {
    }

    private SampleValue extractSampleV3(JsonNode media, JsonNode schema) {
        if (media == null || !media.isObject()) {
            media = NODES.objectNode();
        }
        if (media.has("example")) {
            return new SampleValue(media.get("example"), "example", true, false);
        }
        JsonNode examples = media.get("examples");
        if (examples != null && examples.isObject() && !examples.isEmpty()) {
            boolean external = false;
            var fields = examples.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode example = deref(entry.getValue(), 0);
                if (example != null && example.has("externalValue")) {
                    external = true;
                    continue;
                }
                JsonNode value = example != null && example.has("value")
                        ? example.get("value")
                        : (example != null && example.isObject() && !example.has("$ref") ? null : example);
                if (value != null && !value.isMissingNode()) {
                    return new SampleValue(value, "examples", true, false);
                }
            }
            if (external) {
                throw new Unsupported("examples 使用 externalValue 外部示例，平台不支持");
            }
        }
        return fromSchema(schema);
    }

    private SampleValue extractSampleV2(JsonNode response, JsonNode schema, String mediaType) {
        JsonNode examples = response.get("examples");
        if (examples != null && examples.isObject() && !examples.isEmpty()) {
            String normalized = normalizeMedia(mediaType);
            var fields = examples.fields();
            JsonNode first = null;
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (first == null) {
                    first = entry.getValue();
                }
                if (normalizeMedia(entry.getKey()).equals(normalized)) {
                    return new SampleValue(entry.getValue(), "examples", true, false);
                }
            }
            if (first != null) {
                return new SampleValue(first, "examples", true, false);
            }
        }
        return fromSchema(schema);
    }

    private SampleValue fromSchema(JsonNode schema) {
        if (schema == null || schema.isNull()) {
            return new SampleValue(NODES.nullNode(), "none", false, false);
        }
        if (schema.has("example")) {
            return new SampleValue(schema.get("example"), "schema.example", true, false);
        }
        if (schema.has("default")) {
            return new SampleValue(schema.get("default"), "schema.default", false, false);
        }
        if (schema.has("const")) {
            return new SampleValue(schema.get("const"), "schema.const", false, false);
        }
        JsonNode enumNode = schema.get("enum");
        if (enumNode != null && enumNode.isArray() && !enumNode.isEmpty()) {
            return new SampleValue(enumNode.get(0), "schema.enum", false, false);
        }
        Generator generator = new Generator();
        JsonNode generated = generator.generate(schema, 0, 0);
        return new SampleValue(generated == null ? NODES.nullNode() : generated,
                "schema.generated", false, generator.truncated);
    }

    private void ensureSupportedMedia(String normalized, JsonNode payload) {
        if (normalized.startsWith("multipart/")) {
            throw new Unsupported("multipart 响应平台不支持");
        }
        if (normalized.equals("application/octet-stream")
                || BINARY_MEDIA_PREFIXES.stream().anyMatch(normalized::startsWith)) {
            throw new Unsupported("二进制响应平台不支持");
        }
        if (normalized.equals("application/xml") || normalized.endsWith("+xml")) {
            JsonNode media = payload != null && payload.isObject() ? payload : null;
            boolean hasInlineExample = media != null
                    && (media.has("example") || media.has("examples"));
            if (!hasInlineExample) {
                throw new Unsupported("XML 响应需要显式 example 才能导入，平台不生成 XML 样例");
            }
        }
    }

    private boolean isBinarySchema(JsonNode schema) {
        if (schema == null || !schema.isObject()) {
            return false;
        }
        if ("binary".equalsIgnoreCase(text(schema.get("format")))) {
            return true;
        }
        JsonNode items = schema.get("items");
        if (items != null && items.isObject()) {
            JsonNode resolved = items;
            try {
                resolved = deref(items, 0);
            } catch (Unsupported ignored) {
                // An external items ref is reported later when the sample is generated.
            }
            return resolved != null && "binary".equalsIgnoreCase(text(resolved.get("format")));
        }
        return false;
    }

    private Map<String, List<String>> responseHeadersV3(JsonNode headers) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (headers == null || !headers.isObject()) {
            return result;
        }
        var fields = headers.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (skipHeader(entry.getKey())) {
                continue;
            }
            JsonNode header = deref(entry.getValue(), 0);
            String value = headerValue(header, true);
            addHeader(result, entry.getKey(), value);
        }
        return result;
    }

    private Map<String, List<String>> responseHeadersV2(JsonNode headers) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (headers == null || !headers.isObject()) {
            return result;
        }
        var fields = headers.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (skipHeader(entry.getKey())) {
                continue;
            }
            JsonNode header = deref(entry.getValue(), 0);
            String value = headerValue(header, false);
            addHeader(result, entry.getKey(), value);
        }
        return result;
    }

    private void addHeader(Map<String, List<String>> target, String name, String value) {
        if (name == null || name.isBlank() || value == null) {
            return;
        }
        if (value.length() > 4096 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            return;
        }
        if (target.size() >= 50 && !target.containsKey(name)) {
            return;
        }
        target.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
    }

    private boolean skipHeader(String name) {
        if (name == null) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return SKIP_RESPONSE_HEADERS.contains(lower) || lower.startsWith("x-mock-");
    }

    private String headerValue(JsonNode header, boolean v3Header) {
        if (header == null || !header.isObject()) {
            return null;
        }
        if (header.has("example")) {
            return scalarText(header.get("example"));
        }
        JsonNode examples = header.get("examples");
        if (examples != null && examples.isObject()) {
            var fields = examples.fields();
            while (fields.hasNext()) {
                JsonNode example = deref(fields.next().getValue(), 0);
                if (example != null && example.has("value")) {
                    return scalarText(example.get("value"));
                }
            }
        }
        if (v3Header) {
            JsonNode schema = resolveSchema(header.get("schema"));
            if (schema != null) {
                for (String key : List.of("example", "default", "const")) {
                    if (schema.has(key)) {
                        return scalarText(schema.get(key));
                    }
                }
                JsonNode enumNode = schema.get("enum");
                if (enumNode != null && enumNode.isArray() && !enumNode.isEmpty()) {
                    return scalarText(enumNode.get(0));
                }
                return formatPlaceholder(text(schema.get("format")), text(schema.get("type")));
            }
            return null;
        }
        if (header.has("default")) {
            return scalarText(header.get("default"));
        }
        return formatPlaceholder(text(header.get("format")), text(header.get("type")));
    }

    private String scalarText(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isNumber() || node.isBoolean()) {
            return node.asText();
        }
        try {
            return textMapper.writeValueAsString(node);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ strict match conditions

    private record StrictConditions(Map<String, String> headers, Map<String, String> query,
                                    JsonNode bodyFields) {
    }

    private StrictConditions strictConditions(JsonNode operation, JsonNode pathItem) {
        Map<String, String> headers = new LinkedHashMap<>();
        Map<String, String> query = new LinkedHashMap<>();
        for (JsonNode parameter : mergedParameters(pathItem, operation)) {
            JsonNode resolved = deref(parameter, 0);
            if (resolved == null || !resolved.isObject()) {
                continue;
            }
            String in = text(resolved.get("in"));
            String name = text(resolved.get("name"));
            boolean required = resolved.path("required").asBoolean(false);
            String mockMatch = text(resolved.get("x-mock-match"));
            // Required parameters keep the historical presence-only (*) behaviour. Export and
            // Postman import add x-mock-match + example, which carry the concrete value and are
            // honoured even when the parameter is optional.
            String value = "*";
            if ("equals".equals(mockMatch) || "contains".equals(mockMatch)) {
                JsonNode example = resolved.get("example");
                if (example != null && !example.isNull()) {
                    value = text(example);
                }
            }
            if (name.isBlank() || (!required && mockMatch.isBlank())) {
                continue;
            }
            if ("query".equals(in)) {
                query.put(name, value);
            } else if ("header".equals(in)) {
                headers.put(name, value);
            }
        }

        JsonNode bodyFields = null;
        if (v3) {
            JsonNode requestBody = deref(operation.get("requestBody"), 0);
            if (requestBody != null && requestBody.path("required").asBoolean(false)) {
                JsonNode content = requestBody.get("content");
                String mediaType = pickJsonMedia(keys(content));
                if (mediaType != null && content != null) {
                    JsonNode media = deref(content.get(mediaType), 0);
                    bodyFields = bodyFields(media == null ? null : media.get("schema"));
                }
            }
        } else {
            for (JsonNode parameter : mergedParameters(pathItem, operation)) {
                JsonNode resolved = deref(parameter, 0);
                if (resolved == null || !resolved.isObject()) {
                    continue;
                }
                if ("body".equals(text(resolved.get("in")))
                        && resolved.path("required").asBoolean(false)) {
                    bodyFields = bodyFields(resolved.get("schema"));
                    break;
                }
            }
        }
        return new StrictConditions(headers, query, bodyFields);
    }

    private List<JsonNode> mergedParameters(JsonNode pathItem, JsonNode operation) {
        Map<String, JsonNode> merged = new LinkedHashMap<>();
        readParameters(pathItem.get("parameters"), merged);
        readParameters(operation.get("parameters"), merged);
        return new ArrayList<>(merged.values());
    }

    private void readParameters(JsonNode parameters, Map<String, JsonNode> merged) {
        if (parameters == null || !parameters.isArray()) {
            return;
        }
        for (JsonNode parameter : parameters) {
            JsonNode resolved = deref(parameter, 0);
            if (resolved == null || !resolved.isObject()) {
                continue;
            }
            String key = text(resolved.get("in")) + ":" + text(resolved.get("name"));
            merged.put(key, resolved);
        }
    }

    /** Top-level scalar fields of a required JSON request body; nested objects/arrays skipped. */
    private JsonNode bodyFields(JsonNode schemaNode) {
        JsonNode schema = resolveSchema(schemaNode);
        if (schema == null || !schema.isObject()) {
            return null;
        }
        JsonNode properties = schema.get("properties");
        if (properties == null || !properties.isObject() || properties.isEmpty()) {
            return null;
        }
        ObjectNode fields = textMapper.createObjectNode();
        int count = 0;
        var fieldsIterator = properties.fields();
        while (fieldsIterator.hasNext() && count < MAX_PROPERTIES) {
            Map.Entry<String, JsonNode> entry = fieldsIterator.next();
            JsonNode property = entry.getValue();
            try {
                property = deref(property, 0);
            } catch (Unsupported ignored) {
                continue;
            }
            if (property == null || !property.isObject()) {
                continue;
            }
            if (property.path("readOnly").asBoolean(false)) {
                continue;
            }
            String type = text(property.get("type"));
            if ("object".equals(type) || "array".equals(type)
                    || property.has("properties") || property.has("items")) {
                continue;
            }
            fields.put(entry.getKey(), "*");
            count++;
        }
        return fields.isEmpty() ? null : fields;
    }

    // ------------------------------------------------------------------ schema sample generation

    private final class Generator {
        private int nodes;
        private boolean truncated;

        JsonNode generate(JsonNode schema, int depth, int refDepth) {
            if (schema == null || schema.isNull() || schema.isMissingNode()) {
                return NODES.nullNode();
            }
            if (++nodes > MAX_NODES) {
                truncated = true;
                return NODES.nullNode();
            }
            if (schema.isObject() && schema.has("$ref")) {
                if (refDepth >= MAX_REF_DEPTH) {
                    truncated = true;
                    return NODES.nullNode();
                }
                schema = deref(schema, 0);
                refDepth++;
                if (schema == null) {
                    truncated = true;
                    return NODES.nullNode();
                }
            }
            if (!schema.isObject()) {
                return schema;
            }
            if (schema.has("const")) {
                return schema.get("const");
            }
            JsonNode enumNode = schema.get("enum");
            if (enumNode != null && enumNode.isArray() && !enumNode.isEmpty()) {
                return enumNode.get(0);
            }
            if (schema.has("allOf")) {
                return generate(mergeAllOf(schema, refDepth), depth, refDepth);
            }
            if (schema.has("oneOf")) {
                JsonNode branches = schema.get("oneOf");
                if (branches.isArray() && !branches.isEmpty()) {
                    return generate(branches.get(0), depth, refDepth + 1);
                }
            }
            if (schema.has("anyOf")) {
                JsonNode branches = schema.get("anyOf");
                if (branches.isArray() && !branches.isEmpty()) {
                    return generate(branches.get(0), depth, refDepth + 1);
                }
            }
            String type = text(schema.get("type"));
            if (type.isEmpty()) {
                if (schema.has("properties")) {
                    type = "object";
                } else if (schema.has("items")) {
                    type = "array";
                } else {
                    return NODES.nullNode();
                }
            }
            return switch (type) {
                case "object" -> objectSample(schema, depth);
                case "array" -> arraySample(schema, depth);
                case "integer" -> integerSample(schema);
                case "number" -> numberSample(schema);
                case "boolean" -> NODES.booleanNode(false);
                case "string" -> stringSample(schema);
                case "null" -> NODES.nullNode();
                default -> NODES.nullNode();
            };
        }

        private JsonNode objectSample(JsonNode schema, int depth) {
            JsonNode properties = schema.get("properties");
            ObjectNode result = textMapper.createObjectNode();
            if (properties == null || !properties.isObject() || properties.isEmpty()) {
                return result;
            }
            if (depth >= MAX_OBJECT_DEPTH) {
                truncated = true;
                return result;
            }
            LinkedHashSet<String> order = new LinkedHashSet<>();
            JsonNode required = schema.get("required");
            if (required != null && required.isArray()) {
                for (JsonNode name : required) {
                    if (properties.has(name.asText())) {
                        order.add(name.asText());
                    }
                }
            }
            var fields = properties.fields();
            while (fields.hasNext() && order.size() < MAX_PROPERTIES) {
                order.add(fields.next().getKey());
            }
            int emitted = 0;
            for (String name : order) {
                if (emitted >= MAX_PROPERTIES) {
                    truncated = true;
                    break;
                }
                JsonNode property = properties.get(name);
                try {
                    JsonNode resolved = property != null && property.isObject()
                            ? deref(property, 0) : property;
                    if (resolved != null && resolved.isObject()
                            && resolved.path("writeOnly").asBoolean(false)) {
                        continue;
                    }
                    result.set(name, generate(property, depth + 1, 0));
                    emitted++;
                } catch (Unsupported e) {
                    truncated = true;
                }
            }
            return result;
        }

        private JsonNode arraySample(JsonNode schema, int depth) {
            int minItems = schema.path("minItems").asInt(0);
            int count = Math.max(1, Math.min(minItems <= 0 ? 1 : minItems, 3));
            ArrayNode array = textMapper.createArrayNode();
            for (int index = 0; index < count; index++) {
                array.add(generate(schema.get("items"), depth + 1, 0));
            }
            return array;
        }

        private JsonNode integerSample(JsonNode schema) {
            long value = 0;
            JsonNode minimum = schema.get("minimum");
            if (minimum != null && minimum.isNumber()) {
                value = (long) Math.ceil(minimum.asDouble());
                if (schema.path("exclusiveMinimum").isBoolean()
                        && schema.path("exclusiveMinimum").asBoolean(false)) {
                    value += 1;
                }
            }
            return NODES.numberNode(value);
        }

        private JsonNode numberSample(JsonNode schema) {
            double value = 0;
            JsonNode minimum = schema.get("minimum");
            if (minimum != null && minimum.isNumber()) {
                value = minimum.asDouble();
                if (schema.path("exclusiveMinimum").isBoolean()
                        && schema.path("exclusiveMinimum").asBoolean(false)) {
                    value += 1;
                }
            }
            return NODES.numberNode(value);
        }

        private JsonNode stringSample(JsonNode schema) {
            return NODES.textNode(formatPlaceholder(text(schema.get("format")), "string"));
        }

        private JsonNode mergeAllOf(JsonNode schema, int refDepth) {
            ObjectNode merged = textMapper.createObjectNode();
            ObjectNode properties = textMapper.createObjectNode();
            LinkedHashSet<String> required = new LinkedHashSet<>();
            var fields = schema.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (!"allOf".equals(entry.getKey()) && !"properties".equals(entry.getKey())
                        && !"required".equals(entry.getKey())) {
                    merged.set(entry.getKey(), entry.getValue());
                }
            }
            JsonNode branches = schema.get("allOf");
            if (branches != null && branches.isArray()) {
                for (JsonNode branch : branches) {
                    JsonNode resolved;
                    try {
                        resolved = deref(branch, refDepth + 1);
                    } catch (Unsupported e) {
                        truncated = true;
                        continue;
                    }
                    if (resolved == null || !resolved.isObject()) {
                        continue;
                    }
                    if (resolved.has("allOf")) {
                        resolved = mergeAllOf(resolved, refDepth + 1);
                    }
                    JsonNode branchProperties = resolved.get("properties");
                    if (branchProperties != null && branchProperties.isObject()) {
                        branchProperties.fields().forEachRemaining(
                                entry -> properties.set(entry.getKey(), entry.getValue()));
                    }
                    JsonNode branchRequired = resolved.get("required");
                    if (branchRequired != null && branchRequired.isArray()) {
                        branchRequired.forEach(node -> required.add(node.asText()));
                    }
                }
            }
            JsonNode localProperties = schema.get("properties");
            if (localProperties != null && localProperties.isObject()) {
                localProperties.fields().forEachRemaining(
                        entry -> properties.set(entry.getKey(), entry.getValue()));
            }
            JsonNode localRequired = schema.get("required");
            if (localRequired != null && localRequired.isArray()) {
                localRequired.forEach(node -> required.add(node.asText()));
            }
            merged.set("type", NODES.textNode("object"));
            merged.set("properties", properties);
            ArrayNode requiredArray = textMapper.createArrayNode();
            required.forEach(requiredArray::add);
            merged.set("required", requiredArray);
            return merged;
        }
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode resolveSchema(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return deref(node, 0);
        } catch (Unsupported e) {
            throw e;
        }
    }

    /** Resolves local JSON-pointer references; anything else is explicitly unsupported. */
    private JsonNode deref(JsonNode node, int depth) {
        JsonNode current = node;
        int hops = 0;
        while (current != null && current.isObject() && current.has("$ref")) {
            String ref = text(current.get("$ref"));
            if (!ref.startsWith("#")) {
                throw new Unsupported("外部引用不支持：" + ref);
            }
            if (hops >= MAX_REF_DEPTH) {
                throw new Unsupported("引用层级超过 " + MAX_REF_DEPTH + " 层：" + ref);
            }
            if (ref.equals("#")) {
                current = root;
            } else {
                if (!ref.startsWith("#/")) {
                    throw new Unsupported("无法识别的本地引用：" + ref);
                }
                current = root.at(ref.substring(1));
                if (current.isMissingNode()) {
                    throw new Unsupported("本地引用未找到：" + ref);
                }
            }
            hops++;
        }
        return current;
    }

    private String renderBody(JsonNode node, String normalizedMedia) {
        if (node == null || node.isNull()) {
            return "null";
        }
        boolean jsonLike = isJsonMedia(normalizedMedia) || "*/*".equals(normalizedMedia);
        if (node.isTextual()) {
            return jsonLike ? quote(node.asText()) : node.asText();
        }
        if (node.isNumber() || node.isBoolean()) {
            return jsonLike ? node.asText() : node.asText();
        }
        try {
            return textMapper.writeValueAsString(node);
        } catch (Exception e) {
            return "null";
        }
    }

    private String quote(String value) {
        try {
            return textMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    private static boolean isJsonMedia(String normalized) {
        return "application/json".equals(normalized) || normalized.endsWith("+json");
    }

    private static String normalizeMedia(String mediaType) {
        if (mediaType == null) {
            return "";
        }
        String value = mediaType.trim().toLowerCase(Locale.ROOT);
        int semicolon = value.indexOf(';');
        if (semicolon >= 0) {
            value = value.substring(0, semicolon).trim();
        }
        return value;
    }

    private static String pickMediaType(Collection<String> mediaTypes) {
        if (mediaTypes == null || mediaTypes.isEmpty()) {
            return null;
        }
        String best = null;
        int bestRank = Integer.MAX_VALUE;
        for (String raw : mediaTypes) {
            String normalized = normalizeMedia(raw);
            int rank;
            if (normalized.equals("application/json")) {
                rank = 0;
            } else if (normalized.endsWith("+json")) {
                rank = 1;
            } else if (normalized.equals("*/*")) {
                rank = 2;
            } else if (normalized.equals("text/plain")) {
                rank = 3;
            } else if (normalized.equals("text/html")) {
                rank = 4;
            } else if (normalized.equals("application/xml")) {
                rank = 5;
            } else {
                rank = 6;
            }
            if (rank < bestRank) {
                bestRank = rank;
                best = raw;
            }
        }
        return best;
    }

    private static String pickJsonMedia(Collection<String> mediaTypes) {
        if (mediaTypes == null) {
            return null;
        }
        for (String raw : mediaTypes) {
            if (isJsonMedia(normalizeMedia(raw))) {
                return raw;
            }
        }
        return null;
    }

    private List<String> producedMediaTypes(JsonNode operation) {
        JsonNode produces = operation.get("produces");
        if (produces == null || !produces.isArray() || produces.isEmpty()) {
            produces = root.get("produces");
        }
        List<String> result = new ArrayList<>();
        if (produces != null && produces.isArray()) {
            for (JsonNode media : produces) {
                if (media.isTextual()) {
                    result.add(media.asText());
                }
            }
        }
        return result;
    }

    private List<String> keys(JsonNode node) {
        if (node == null || !node.isObject()) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "";
        }
        return node.asText("");
    }

    private String uniqueName(String operationId, String summary, String method, String path) {
        String base = operationId == null ? "" : operationId.trim();
        if (base.isEmpty() && summary != null) {
            base = summary.trim();
        }
        if (base.isEmpty()) {
            base = method + " " + path;
        }
        base = base.replaceAll("\\s+", " ").trim();
        if (base.isEmpty()) {
            base = "Imported rule";
        }
        String truncated = truncate(base, MAX_NAME_LENGTH);
        String candidate = truncated;
        int suffix = 2;
        while (usedNames.contains(candidate.toLowerCase(Locale.ROOT))) {
            String tail = " (" + suffix + ")";
            candidate = truncate(truncated, MAX_NAME_LENGTH - tail.length()) + tail;
            suffix++;
        }
        usedNames.add(candidate.toLowerCase(Locale.ROOT));
        return candidate;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String formatPlaceholder(String format, String type) {
        String normalized = format == null ? "" : format.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "date" -> "2024-01-01";
            case "date-time" -> "2024-01-01T00:00:00Z";
            case "uuid" -> "00000000-0000-4000-8000-000000000000";
            case "email" -> "user@example.com";
            case "uri", "url" -> "https://example.com";
            case "password" -> "********";
            case "byte" -> "c2FtcGxl";
            case "binary" -> "string";
            case "hostname" -> "example.com";
            case "ipv4" -> "127.0.0.1";
            case "ipv6" -> "::1";
            default -> "integer".equals(type) ? "0" : "boolean".equals(type) ? "false" : "string";
        };
    }

    private static void appendNote(StringBuilder notes, String note) {
        if (note == null || note.isBlank()) {
            return;
        }
        if (notes.length() > 0) {
            notes.append("；");
        }
        notes.append(note);
    }

    private static String joinNotes(String first, String second) {
        if (first == null || first.isBlank()) {
            return second == null ? "" : second;
        }
        return second == null || second.isBlank() ? first : first + "；" + second;
    }

    private static ImportException invalid(String message) {
        return ImportException.validation(message,
                List.of(new ImportError("file", null, "file", message)));
    }

    private record ResponseSample(
            int statusCode,
            String contentType,
            String body,
            String source,
            boolean truncated,
            Map<String, List<String>> headers,
            String note,
            boolean explicitExample
    ) {
    }

    /** Internal control-flow exception for one unsupported operation. */
    private static final class Unsupported extends RuntimeException {
        private Unsupported(String message) {
            super(message, null, false, false);
        }
    }
}
