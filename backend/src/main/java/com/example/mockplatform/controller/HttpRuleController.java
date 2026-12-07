package com.example.mockplatform.controller;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.service.HttpRuleService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api")
public class HttpRuleController {

    private final HttpRuleService ruleService;

    public HttpRuleController(HttpRuleService ruleService) {
        this.ruleService = ruleService;
    }

    @GetMapping("/projects/{projectId}/http-rules")
    public List<HttpMockRule> list(@PathVariable Long projectId) {
        return ruleService.list(projectId);
    }

    @PostMapping("/projects/{projectId}/http-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public HttpMockRule create(@PathVariable Long projectId, @Valid @RequestBody HttpRuleRequest request) {
        return ruleService.create(projectId, request);
    }

    @PutMapping("/http-rules/{ruleId}")
    public HttpMockRule update(@PathVariable Long ruleId, @Valid @RequestBody HttpRuleRequest request) {
        return ruleService.update(ruleId, request);
    }

    @DeleteMapping("/http-rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long ruleId) {
        ruleService.delete(ruleId);
    }
}
