package com.example.mockplatform.controller;

import com.example.mockplatform.service.HttpMockService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MockEntryController {

    private final HttpMockService httpMockService;

    public MockEntryController(HttpMockService httpMockService) {
        this.httpMockService = httpMockService;
    }

    @RequestMapping({"/mock/{projectCode}", "/mock/{projectCode}/**"})
    public ResponseEntity<byte[]> handle(@PathVariable String projectCode, HttpServletRequest request) {
        return httpMockService.handle(projectCode, request);
    }
}
