package com.example.mockplatform.security;

import com.example.mockplatform.entity.Project;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Decides whether /mock/** requires the per-project mock token.
 *
 * Public by default while the server binds to loopback only. As soon as the
 * server listens on a non-loopback address, or mock.require-token=true is set,
 * every /mock/** request must present the project's mockToken.
 */
@Component
public class MockTokenAuth {

    private final boolean required;

    public MockTokenAuth(@Value("${mock.require-token:false}") boolean requireToken,
                         @Value("${server.address:127.0.0.1}") String serverAddress) {
        this.required = requireToken || !isLoopback(serverAddress);
    }

    public boolean isRequired() {
        return required;
    }

    public boolean verify(Project project, String headerToken, String paramToken) {
        if (!required) {
            return true;
        }
        String token = headerToken != null && !headerToken.isBlank() ? headerToken : paramToken;
        String expected = project.getMockToken();
        return token != null && !token.isBlank() && expected != null && !expected.isBlank()
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    static boolean isLoopback(String address) {
        if (address == null || address.isBlank()) {
            return true;
        }
        String normalized = address.trim().toLowerCase();
        return "127.0.0.1".equals(normalized)
                || "localhost".equals(normalized)
                || "::1".equals(normalized)
                || "[::1]".equals(normalized);
    }
}
