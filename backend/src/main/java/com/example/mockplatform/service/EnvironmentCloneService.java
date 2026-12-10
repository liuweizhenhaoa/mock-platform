package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentCloneRequest;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Clones an environment together with its HTTP rules. Credentials (mock/agent tokens), grants
 * and the default flag are intentionally not copied: the copy starts as a normal shared
 * environment so it can be adjusted before becoming active.
 */
@Service
public class EnvironmentCloneService {

    private final ProjectService projectService;
    private final HttpRuleService httpRuleService;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository httpRuleRepository;

    public EnvironmentCloneService(ProjectService projectService,
                                   HttpRuleService httpRuleService,
                                   EnvironmentRepository environmentRepository,
                                   HttpMockRuleRepository httpRuleRepository) {
        this.projectService = projectService;
        this.httpRuleService = httpRuleService;
        this.environmentRepository = environmentRepository;
        this.httpRuleRepository = httpRuleRepository;
    }

    @Transactional
    public Environment clone(Environment source, EnvironmentCloneRequest request) {
        Long projectId = source.getProjectId();
        String code = request != null && request.code() != null && !request.code().isBlank()
                ? request.code().trim()
                : uniqueCode(projectId, source.getCode() + "-copy");
        if (environmentRepository.existsByProjectIdAndCode(projectId, code)) {
            throw new IllegalArgumentException(
                    "Environment code '" + code + "' already exists in project");
        }
        String name = request != null && request.name() != null && !request.name().isBlank()
                ? truncate(request.name().trim(), 128)
                : truncate(source.getName(), 128 - 4) + "（副本）";
        Environment copy = projectService.createEnvironment(projectId,
                // production=false: a copied environment must never be treated as production.
                new EnvironmentRequest(code, name, source.getDescription(), false));
        boolean includeRules = request == null || request.includeRules() == null
                || request.includeRules();
        if (includeRules) {
            List<HttpMockRule> rules = httpRuleRepository
                    .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, source.getId());
            for (HttpMockRule rule : rules) {
                httpRuleService.clonePreservingState(rule.getId(), copy.getId());
            }
        }
        return copy;
    }

    private String uniqueCode(Long projectId, String baseCode) {
        String base = truncate(baseCode, 64);
        if (!environmentRepository.existsByProjectIdAndCode(projectId, base)) {
            return base;
        }
        String prefix = truncate(baseCode, 58);
        for (int suffix = 2; suffix < 10_000; suffix++) {
            String candidate = prefix + "-" + suffix;
            if (!environmentRepository.existsByProjectIdAndCode(projectId, candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to allocate a unique environment code for " + baseCode);
    }

    private static String truncate(String value, int max) {
        String text = value == null ? "" : value;
        return text.length() <= max ? text : text.substring(0, max);
    }
}
