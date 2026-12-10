package com.example.mockplatform.controller;

import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.service.RequestIdempotencyService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Admin-only observability for durable HTTP idempotency claims. The view omits
 * idem_key and fingerprint; instanceId narrows to the last owner/completer.
 */
@RestController
@RequestMapping("/api/maintenance/idempotency")
public class IdempotencyClaimController {

    private final RequestIdempotencyService idempotencyService;

    public IdempotencyClaimController(RequestIdempotencyService idempotencyService) {
        this.idempotencyService = idempotencyService;
    }

    @GetMapping("/claims")
    public List<RequestIdempotencyService.ClaimView> claims(
            @RequestParam(required = false) String instanceId,
            @RequestParam(defaultValue = "50") int limit) {
        CurrentUser.requireAdmin();
        return idempotencyService.claims(instanceId, limit);
    }
}
