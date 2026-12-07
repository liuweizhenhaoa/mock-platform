package com.example.mockplatform.service;

import com.example.mockplatform.entity.RuleVersion;
import com.example.mockplatform.repository.RuleVersionRepository;
import com.example.mockplatform.security.AuditSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable version history for HTTP, method and MQ rules. Snapshots are the same DTO shape used
 * by the save APIs, so rollback is a normal update that itself produces a new version.
 */
@Service
public class RuleVersionService {

    private static final int MAX_DIFF_ENTRIES = 200;
    private static final String REDACTED = "***REDACTED***";

    private final RuleVersionRepository versionRepository;
    private final ObjectMapper objectMapper;

    public RuleVersionService(RuleVersionRepository versionRepository, ObjectMapper objectMapper) {
        this.versionRepository = versionRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public RuleVersion record(Long projectId, Long environmentId, String resourceType, Long resourceId,
                              Object snapshot, String summary, String actor) {
        String json = snapshotJson(snapshot);
        RuleVersion previous = versionRepository
                .findFirstByResourceTypeAndResourceIdOrderByVersionNumberDesc(resourceType, resourceId)
                .orElse(null);
        int next = previous == null ? 1 : previous.getVersionNumber() + 1;
        String effectiveSummary = summary;
        if (effectiveSummary == null || effectiveSummary.isBlank()) {
            effectiveSummary = previous == null ? "创建规则" : changedSummary(previous.getSnapshot(), json);
        }
        RuleVersion version = new RuleVersion();
        version.setProjectId(projectId);
        version.setEnvironmentId(environmentId);
        version.setResourceType(resourceType);
        version.setResourceId(resourceId);
        version.setVersionNumber(next);
        version.setSummary(effectiveSummary);
        version.setSnapshot(json);
        version.setActor(actor == null || actor.isBlank() ? AuditSupport.currentActor() : actor);
        return versionRepository.save(version);
    }

    @Transactional(readOnly = true)
    public List<RuleVersion> list(String resourceType, Long resourceId) {
        return versionRepository.findByResourceTypeAndResourceIdOrderByVersionNumberDesc(resourceType, resourceId);
    }

    @Transactional(readOnly = true)
    public RuleVersion get(String resourceType, Long resourceId, Long versionId) {
        RuleVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new com.example.mockplatform.common.NotFoundException(
                        "Rule version " + versionId + " not found"));
        if (!resourceType.equals(version.getResourceType()) || !resourceId.equals(version.getResourceId())) {
            throw new com.example.mockplatform.common.NotFoundException(
                    "Rule version " + versionId + " not found for this rule");
        }
        return version;
    }

    public JsonNode readSnapshot(RuleVersion version) {
        try {
            return objectMapper.readTree(version.getSnapshot());
        } catch (Exception e) {
            throw new IllegalStateException("Stored rule snapshot is not valid JSON", e);
        }
    }

    /** Credential-free JSON shared by version history and the recycle bin. */
    public String snapshotJson(Object snapshot) {
        JsonNode tree = objectMapper.valueToTree(snapshot);
        redactCredentials(tree);
        return write(tree);
    }

    /**
     * Compares two snapshots. Paths use dot notation and array indexes, for example
     * {@code responseHeaders.Set-Cookie[0]}.
     */
    public List<Map<String, Object>> diff(JsonNode before, JsonNode after) {
        List<Map<String, Object>> changes = new ArrayList<>();
        diffNode("", before, after, changes);
        return changes;
    }

    private void diffNode(String path, JsonNode before, JsonNode after, List<Map<String, Object>> changes) {
        if (changes.size() >= MAX_DIFF_ENTRIES) {
            return;
        }
        if (before == null && after == null) {
            return;
        }
        if (before == null || after == null) {
            changes.add(change(path, before, after));
            return;
        }
        if (before.isObject() && after.isObject()) {
            Set<String> fields = new LinkedHashSet<>();
            before.fieldNames().forEachRemaining(fields::add);
            after.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                diffNode(path.isEmpty() ? field : path + "." + field, before.get(field), after.get(field), changes);
            }
            return;
        }
        if (before.isArray() && after.isArray()) {
            if (before.size() != after.size()) {
                changes.add(change(path, before, after));
                return;
            }
            for (int i = 0; i < before.size(); i++) {
                diffNode(path + "[" + i + "]", before.get(i), after.get(i), changes);
            }
            return;
        }
        if (!before.equals(after)) {
            changes.add(change(path, before, after));
        }
    }

    private Map<String, Object> change(String path, JsonNode before, JsonNode after) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", path);
        entry.put("before", jsonValue(before));
        entry.put("after", jsonValue(after));
        return entry;
    }

    private Object jsonValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return objectMapper.convertValue(node, Object.class);
    }

    private String changedSummary(String previousJson, String currentJson) {
        try {
            JsonNode previous = objectMapper.readTree(previousJson);
            JsonNode current = objectMapper.readTree(currentJson);
            List<Map<String, Object>> changes = diff(previous, current);
            if (changes.isEmpty()) {
                return "保存（无字段变化）";
            }
            List<String> paths = changes.stream()
                    .map(change -> String.valueOf(change.get("path")))
                    .limit(8)
                    .toList();
            String summary = "修改字段: " + String.join(", ", paths);
            return summary.length() <= 512 ? summary : summary.substring(0, 512);
        } catch (Exception e) {
            return "保存规则";
        }
    }

    private String write(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalArgumentException("Unable to serialize rule snapshot", e);
        }
    }

    /**
     * Platform credentials must never enter history or the recycle bin. Map entries whose field
     * name looks like a credential are redacted; mock response payload strings stay untouched so a
     * rollback remains faithful.
     */
    private void redactCredentials(JsonNode node) {
        if (node instanceof ObjectNode object) {
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            List<String> sensitive = new ArrayList<>();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSensitive(field.getKey())) {
                    sensitive.add(field.getKey());
                } else {
                    redactCredentials(field.getValue());
                }
            }
            for (String field : sensitive) {
                object.put(field, REDACTED);
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(this::redactCredentials);
        }
    }

    private boolean isSensitive(String name) {
        String lower = name.toLowerCase();
        return lower.contains("token") || lower.contains("password") || lower.contains("secret")
                || lower.contains("authorization") || lower.contains("cookie")
                || lower.contains("credential");
    }
}
