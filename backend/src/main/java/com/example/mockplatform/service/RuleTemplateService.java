package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.RuleTemplateBundle;
import com.example.mockplatform.dto.RuleTemplateImportPreview;
import com.example.mockplatform.dto.RuleTemplateImportResult;
import com.example.mockplatform.dto.RuleTemplateRequest;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RuleTemplate;
import com.example.mockplatform.entity.RuleTemplateVersion;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.repository.RuleTemplateRepository;
import com.example.mockplatform.repository.RuleTemplateVersionRepository;
import com.example.mockplatform.security.AuditSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Project-scoped reusable rule templates. The payload is validated as a JSON object with the
 * minimal fields of its resource type so a broken template never reaches the create form.
 * Every create/update stores an immutable version; template packs can be exported and imported
 * with the same dry-run / merge / copy semantics as project configuration imports.
 */
@Service
public class RuleTemplateService {

    private static final int MAX_PAYLOAD = 200_000;
    private static final String MODE_MERGE = "merge";
    private static final String MODE_COPY = "copy";

    private final RuleTemplateRepository repository;
    private final RuleTemplateVersionRepository versionRepository;
    private final ProjectRepository projectRepository;
    private final ObjectMapper objectMapper;

    public RuleTemplateService(RuleTemplateRepository repository,
                               RuleTemplateVersionRepository versionRepository,
                               ProjectRepository projectRepository,
                               ObjectMapper objectMapper) {
        this.repository = repository;
        this.versionRepository = versionRepository;
        this.projectRepository = projectRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public List<RuleTemplate> list(Long projectId) {
        return repository.findByProjectIdOrderByIdDesc(projectId);
    }

    @Transactional
    public RuleTemplate create(Long projectId, RuleTemplateRequest request) {
        String name = request.name().trim();
        String type = normalizeType(request.resourceType());
        String payload = normalizedPayload(request.payload());
        validatePayload(type, payload);
        if (repository.existsByProjectIdAndResourceTypeAndNameIgnoreCase(projectId, type, name)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "同类型下已存在名为「" + name + "」的模板");
        }
        RuleTemplate template = new RuleTemplate();
        template.setProjectId(projectId);
        template.setName(name);
        template.setResourceType(type);
        template.setPayload(payload);
        RuleTemplate saved = repository.save(template);
        recordVersion(saved, "创建模板");
        return saved;
    }

    @Transactional
    public RuleTemplate update(Long projectId, Long templateId, RuleTemplateRequest request) {
        RuleTemplate template = requireTemplate(projectId, templateId);
        String type = normalizeType(request.resourceType());
        if (!type.equals(template.getResourceType())) {
            throw new IllegalArgumentException("模板类型不可修改；请新建模板");
        }
        String name = request.name().trim();
        String payload = normalizedPayload(request.payload());
        validatePayload(type, payload);
        if (repository.existsByProjectIdAndResourceTypeAndNameIgnoreCaseAndIdNot(
                projectId, type, name, templateId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "同类型下已存在名为「" + name + "」的模板");
        }
        if (versionRepository.findFirstByTemplateIdOrderByVersionNumberDesc(templateId).isEmpty()) {
            // Preserve the pre-upgrade content so the first edit still has a "before" snapshot.
            recordVersion(template, "升级前版本");
        }
        template.setName(name);
        template.setPayload(payload);
        RuleTemplate saved = repository.save(template);
        recordVersion(saved, "更新模板");
        return saved;
    }

    @Transactional(readOnly = true)
    public List<RuleTemplateVersion> versions(Long projectId, Long templateId) {
        requireTemplate(projectId, templateId);
        return versionRepository.findByTemplateIdOrderByVersionNumberDesc(templateId);
    }

    @Transactional
    public void delete(Long projectId, Long templateId) {
        RuleTemplate template = requireTemplate(projectId, templateId);
        versionRepository.deleteByTemplateId(templateId);
        repository.delete(template);
    }

    // ------------------------------------------------------------------ export

    @Transactional(readOnly = true)
    public RuleTemplateBundle export(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new NotFoundException("Project " + projectId + " not found"));
        List<RuleTemplateBundle.TemplateData> templates =
                repository.findByProjectIdOrderByIdDesc(projectId).stream()
                        .map(item -> new RuleTemplateBundle.TemplateData(
                                item.getName(), item.getResourceType(), item.getPayload()))
                        .toList();
        return new RuleTemplateBundle(RuleTemplateBundle.CURRENT_SCHEMA_VERSION,
                Instant.now().toString(), project.getCode(), templates);
    }

    // ---------------------------------------------------------------- dry-run

    @Transactional(readOnly = true)
    public RuleTemplateImportPreview dryRun(Long projectId, byte[] bytes) {
        ParsedPack parsed = parse(bytes);
        int create = 0;
        int update = 0;
        List<String> conflicts = new ArrayList<>();
        for (PackTemplate item : parsed.templates()) {
            RuleTemplate existing = repository
                    .findFirstByProjectIdAndResourceTypeAndNameIgnoreCase(
                            projectId, item.resourceType(), item.name())
                    .orElse(null);
            if (existing == null) {
                create++;
            } else {
                update++;
                conflicts.add("模板「" + item.name() + "」(" + item.resourceType()
                        + ") 已存在：合并会覆盖当前内容并生成新版本，副本会创建为「"
                        + uniqueName(projectId, item.resourceType(), item.name()) + "」");
            }
        }
        return new RuleTemplateImportPreview(parsed.schemaVersion(), parsed.templates().size(),
                create, update, conflicts, true);
    }

    // ---------------------------------------------------------------- execute

    @Transactional
    public RuleTemplateImportResult execute(Long projectId, byte[] bytes, String modeRaw) {
        ParsedPack parsed = parse(bytes);
        String mode = modeRaw == null || modeRaw.isBlank()
                ? MODE_MERGE : modeRaw.trim().toLowerCase(Locale.ROOT);
        if (!MODE_MERGE.equals(mode) && !MODE_COPY.equals(mode)) {
            throw ImportException.validation("Unsupported import mode: " + modeRaw,
                    List.of(new ImportError("mode", null, "mode",
                            "mode 只能是 merge 或 copy")));
        }
        boolean copy = MODE_COPY.equals(mode);
        int created = 0;
        int updated = 0;
        for (PackTemplate item : parsed.templates()) {
            RuleTemplate existing = repository
                    .findFirstByProjectIdAndResourceTypeAndNameIgnoreCase(
                            projectId, item.resourceType(), item.name())
                    .orElse(null);
            if (existing != null && !copy) {
                if (versionRepository.findFirstByTemplateIdOrderByVersionNumberDesc(existing.getId())
                        .isEmpty()) {
                    recordVersion(existing, "升级前版本");
                }
                existing.setPayload(item.payload());
                RuleTemplate saved = repository.save(existing);
                recordVersion(saved, "导入覆盖模板内容");
                updated++;
            } else {
                RuleTemplate template = new RuleTemplate();
                template.setProjectId(projectId);
                template.setResourceType(item.resourceType());
                template.setName(existing == null
                        ? item.name()
                        : uniqueName(projectId, item.resourceType(), item.name()));
                template.setPayload(item.payload());
                RuleTemplate saved = repository.save(template);
                recordVersion(saved, "导入创建模板");
                created++;
            }
        }
        List<String> notes = new ArrayList<>();
        notes.add("已按" + (copy ? "副本" : "合并") + "模式导入 " + parsed.templates().size()
                + " 个模板：新增 " + created + "，覆盖 " + updated + "。");
        notes.add("导入只新增或覆盖文件内模板，不会删除目标项目已有模板；每次覆盖都会生成新版本。");
        if (copy) {
            notes.add("同名模板已自动改名创建，原模板保持不变。");
        }
        return new RuleTemplateImportResult(created, updated, notes);
    }

    // ------------------------------------------------------------------ parse

    private ParsedPack parse(byte[] bytes) {
        List<ImportError> errors = new ArrayList<>();
        JsonNode root;
        try {
            root = objectMapper.readTree(bytes);
        } catch (Exception e) {
            throw ImportException.validation("Template pack is not valid JSON",
                    List.of(new ImportError("$", null, null, "文件不是合法 JSON")));
        }
        if (root == null || !root.isObject()) {
            throw ImportException.validation("Template pack must be a JSON object",
                    List.of(new ImportError("$", null, null, "文件顶层必须是 JSON 对象")));
        }
        int schemaVersion = root.path("schemaVersion").asInt(0);
        if (schemaVersion != RuleTemplateBundle.CURRENT_SCHEMA_VERSION) {
            throw ImportException.unsupportedSchema("仅支持 schemaVersion "
                    + RuleTemplateBundle.CURRENT_SCHEMA_VERSION + "，实际为 " + schemaVersion);
        }
        JsonNode templatesNode = root.get("templates");
        if (templatesNode == null || !templatesNode.isArray()) {
            throw ImportException.validation("templates must be an array",
                    List.of(new ImportError("templates", null, "templates",
                            "缺少 templates 数组")));
        }
        List<PackTemplate> templates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int index = 0;
        for (JsonNode node : templatesNode) {
            String path = "templates[" + index + "]";
            index++;
            if (node == null || !node.isObject()) {
                errors.add(new ImportError(path, null, null, "模板必须是 JSON 对象"));
                continue;
            }
            String name = text(node, "name");
            String type = text(node, "resourceType");
            String payload = text(node, "payload");
            if (name == null || name.isBlank() || name.length() > 128) {
                errors.add(new ImportError(path, name, "name", "模板名称必填且不超过 128 字符"));
            }
            if (type == null || !("HTTP".equals(type) || "METHOD".equals(type))) {
                errors.add(new ImportError(path, name, "resourceType", "资源类型只能是 HTTP 或 METHOD"));
            }
            if (payload == null || payload.isBlank() || payload.length() > MAX_PAYLOAD) {
                errors.add(new ImportError(path, name, "payload",
                        "模板内容必填且不超过 " + MAX_PAYLOAD + " 字符"));
            } else if (type != null && ("HTTP".equals(type) || "METHOD".equals(type))) {
                try {
                    validatePayload(type, payload);
                } catch (IllegalArgumentException e) {
                    errors.add(new ImportError(path, name, "payload", e.getMessage()));
                }
            }
            if (name != null && type != null) {
                String key = type + "/" + name.toLowerCase(Locale.ROOT);
                if (!seen.add(key)) {
                    errors.add(new ImportError(path, name, "name",
                            "同一文件内模板名称重复：" + type + " / " + name));
                }
            }
            if (name != null && type != null && payload != null) {
                templates.add(new PackTemplate(name.trim(), type, payload));
            }
        }
        if (errors.isEmpty() && templates.isEmpty()) {
            errors.add(new ImportError("templates", null, "templates", "模板包为空"));
        }
        if (!errors.isEmpty()) {
            throw ImportException.validation("Template pack validation failed", errors);
        }
        return new ParsedPack(schemaVersion, templates);
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private record ParsedPack(int schemaVersion, List<PackTemplate> templates) {
    }

    private record PackTemplate(String name, String resourceType, String payload) {
    }

    // ------------------------------------------------------------------ helpers

    private RuleTemplate requireTemplate(Long projectId, Long templateId) {
        return repository.findById(templateId)
                .filter(item -> projectId.equals(item.getProjectId()))
                .orElseThrow(() -> new NotFoundException("Rule template " + templateId + " not found"));
    }

    private void recordVersion(RuleTemplate template, String summary) {
        int next = versionRepository.findFirstByTemplateIdOrderByVersionNumberDesc(template.getId())
                .map(previous -> previous.getVersionNumber() + 1)
                .orElse(1);
        RuleTemplateVersion version = new RuleTemplateVersion();
        version.setProjectId(template.getProjectId());
        version.setTemplateId(template.getId());
        version.setVersionNumber(next);
        version.setName(template.getName());
        version.setResourceType(template.getResourceType());
        version.setPayload(template.getPayload());
        version.setSummary(summary);
        version.setActor(AuditSupport.currentActor());
        versionRepository.save(version);
    }

    private String uniqueName(Long projectId, String type, String baseName) {
        Set<String> used = new LinkedHashSet<>();
        for (RuleTemplate item : repository.findByProjectIdOrderByIdDesc(projectId)) {
            if (type.equals(item.getResourceType())) {
                used.add(item.getName().toLowerCase(Locale.ROOT));
            }
        }
        String base = baseName + " (副本)";
        if (!used.contains(base.toLowerCase(Locale.ROOT))) {
            return base;
        }
        int index = 2;
        while (used.contains((base + " " + index).toLowerCase(Locale.ROOT))) {
            index++;
        }
        return base + " " + index;
    }

    private String normalizedPayload(String raw) {
        String payload = raw == null ? "" : raw.trim();
        if (payload.length() > MAX_PAYLOAD) {
            throw new IllegalArgumentException("模板内容过长（上限 " + MAX_PAYLOAD + " 字符）");
        }
        return payload;
    }

    private void validatePayload(String type, String payload) {
        JsonNode node;
        try {
            node = objectMapper.readTree(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("模板内容不是合法 JSON");
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("模板内容必须是 JSON 对象");
        }
        if ("HTTP".equals(type)) {
            requireText(node, "path", "模板缺少 path");
            requireText(node, "method", "模板缺少 method");
        } else {
            requireText(node, "className", "模板缺少 className");
            requireText(node, "methodName", "模板缺少 methodName");
            requireText(node, "returnJson", "模板缺少 returnJson");
        }
    }

    private void requireText(JsonNode node, String field, String message) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.asText().isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }

    private String normalizeType(String resourceType) {
        String type = resourceType == null ? "" : resourceType.trim().toUpperCase(Locale.ROOT);
        if (!"HTTP".equals(type) && !"METHOD".equals(type)) {
            throw new IllegalArgumentException("Unsupported template type: " + resourceType);
        }
        return type;
    }
}
