package com.example.mockplatform.controller;

import com.example.mockplatform.service.HttpMockService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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

    /**
     * The raw response is passed down on purpose: a rule with 断连 / 超时 fault injection has to
     * commit a deliberately incomplete response, which is only possible on the real servlet
     * connection. Returning a {@code ResponseEntity} afterwards carries no body, so Spring writes
     * nothing more.
     */
    @RequestMapping({"/mock/{projectCode}", "/mock/{projectCode}/**"})
    public ResponseEntity<byte[]> handle(@PathVariable String projectCode, HttpServletRequest request,
                                         HttpServletResponse response) {
        return httpMockService.handle(projectCode, request, response);
    }
}
