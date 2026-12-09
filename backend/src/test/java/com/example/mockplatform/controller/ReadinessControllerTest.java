package com.example.mockplatform.controller;

import com.example.mockplatform.config.StartupReadiness;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReadinessControllerTest {

    @Test
    void staysUnavailableUntilStartupRunnersFinish() {
        StartupReadiness readiness = new StartupReadiness();
        ReadinessController controller = new ReadinessController(readiness);

        ResponseEntity<Map<String, Object>> before = controller.ready();
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(before.getBody()).containsEntry("status", "STARTING")
                .containsEntry("phase", "starting");

        readiness.markMigrating();
        readiness.markSeeding();
        assertThat(controller.ready().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        readiness.markReady();
        ResponseEntity<Map<String, Object>> after = controller.ready();
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(after.getBody()).containsEntry("status", "READY")
                .containsEntry("phase", "ready");
        assertThat(after.getBody()).containsKey("readyAt");
    }
}
