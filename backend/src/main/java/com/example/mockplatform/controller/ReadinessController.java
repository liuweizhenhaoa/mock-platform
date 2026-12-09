package com.example.mockplatform.controller;

import com.example.mockplatform.config.StartupReadiness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Readiness probe. Unlike {@code /api/health}, this stays 503 until schema migrations and the
 * demo seed/backfills have completed.
 */
@RestController
@RequestMapping("/api/ready")
public class ReadinessController {

    private final StartupReadiness readiness;

    public ReadinessController(StartupReadiness readiness) {
        this.readiness = readiness;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> ready() {
        boolean ready = readiness.isReady();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", ready ? "READY" : "STARTING");
        body.put("service", "mock-platform");
        body.put("phase", readiness.getPhase().name().toLowerCase());
        if (readiness.getReadyAt() != null) {
            body.put("readyAt", readiness.getReadyAt().toString());
        }
        body.put("time", Instant.now().toString());
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }
}
