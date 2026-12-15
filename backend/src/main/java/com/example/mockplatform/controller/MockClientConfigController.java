package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MockClientConfigView;
import com.example.mockplatform.service.MockClientConfigService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Unauthenticated, read-only frontend bootstrap config. Like {@code /mock/**}, it is selected
 * by project/environment codes and exposes no secrets, only active rule path hints.
 */
@RestController
@RequestMapping("/api/mock-client")
public class MockClientConfigController {

    private final MockClientConfigService configService;

    public MockClientConfigController(MockClientConfigService configService) {
        this.configService = configService;
    }

    @GetMapping("/config")
    public MockClientConfigView config(@RequestParam(required = false) String projectCode,
                                       @RequestParam(required = false) String envCode,
                                       HttpServletResponse response) {
        // Periodic SDK refreshes must observe rule changes immediately.
        response.setHeader("Cache-Control", "no-store");
        return configService.config(projectCode, envCode);
    }
}
