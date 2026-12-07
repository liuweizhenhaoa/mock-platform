package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.RuleTemplateRequest;
import com.example.mockplatform.entity.RuleTemplate;
import com.example.mockplatform.repository.RuleTemplateRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Locale;

/**
 * Project-scoped reusable rule templates. The payload is validated as a JSON object with the
 * minimal fields of its resource type so a broken template never reaches the create form.
 */
@Service
public class RuleTemplateService {

    private static final int MAX_PAYLOAD = 200_000;

    private final RuleTemplateRepository repository;
    private final ObjectMapper objectMapper;

    public RuleTemplateService(RuleTemplateRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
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
        String payload = request.payload().trim();
        if (payload.length() > MAX_PAYLOAD) {
            throw new IllegalArgumentException("模板内容过长（上限 " + MAX_PAYLOAD + " 字符）");
        }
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
        return repository.save(template);
    }

    @Transactional
    public void delete(Long projectId, Long templateId) {
        RuleTemplate template = repository.findById(templateId)
                .filter(item -> projectId.equals(item.getProjectId()))
                .orElseThrow(() -> new NotFoundException("Rule template " + templateId + " not found"));
        repository.delete(template);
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
