package com.example.mockplatform.security;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Validates the agent token used by /api/agent/**.
 *
 * <p>Environment tokens are the primary credential: a report is accepted only for the
 * environment that owns the token. During the compatibility period the legacy project token is
 * still accepted for every environment of that project.</p>
 */
@Component
public class AgentTokenAuth {

    private static final Logger log = LoggerFactory.getLogger(AgentTokenAuth.class);

    private final ProjectRepository projectRepository;
    private final boolean legacyProjectTokenCompatibility;
    private final AuthMode authMode;

    public AgentTokenAuth(ProjectRepository projectRepository,
                          @Value("${mock.legacy-agent-token-compat:true}")
                          boolean legacyProjectTokenCompatibility,
                          AuthMode authMode) {
        this.projectRepository = projectRepository;
        this.legacyProjectTokenCompatibility = legacyProjectTokenCompatibility;
        this.authMode = authMode;
    }

    public Project requireProject(String projectCode) {
        if (projectCode == null || projectCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing project code");
        }
        return projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException("Project code '" + projectCode + "' not found"));
    }

    /**
     * @param environment the environment the agent targets (already resolved, so an unknown code
     *                    fails with 404 before token validation)
     */
    public Verification verify(Project project, Environment environment, String token) {
        return verify(project, environment, token, false);
    }

    /**
     * @param loopbackRequest true when the HTTP request originates from this machine. A missing
     *                        token is accepted only for such requests while the platform runs in
     *                        local no-login mode, which keeps the current local experience while
     *                        shared/authenticated deployments still require a token.
     */
    public Verification verify(Project project, Environment environment, String token,
                               boolean loopbackRequest) {
        if (token == null || token.isBlank()) {
            if (loopbackRequest && authMode != null
                    && authMode.isLocalMode() && authMode.isLoopbackBinding()) {
                return Verification.LOCAL_LOOPBACK;
            }
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing agent token");
        }
        if (!environment.isAgentTokenDisabled()
                && safeEquals(environment.getAgentToken(), token)) {
            return Verification.ENVIRONMENT;
        }
        if (legacyProjectTokenCompatibility
                && !project.isAgentTokenDisabled()
                && safeEquals(project.getAgentToken(), token)) {
            log.warn("Deprecated project agent token used: project={} environment={}",
                    project.getCode(), environment.getCode());
            return Verification.LEGACY_PROJECT_ALL_ENV;
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid agent token");
    }

    public boolean isLegacyProjectTokenCompatibilityEnabled() {
        return legacyProjectTokenCompatibility;
    }

    private boolean safeEquals(String expected, String actual) {
        if (expected == null || expected.isBlank() || actual == null || actual.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    /** Result of token validation, including whether the deprecated project token was used. */
    public record Verification(boolean legacyProjectToken, boolean localLoopback) {

        public static final Verification ENVIRONMENT = new Verification(false, false);
        public static final Verification LEGACY_PROJECT_ALL_ENV = new Verification(true, false);
        public static final Verification LOCAL_LOOPBACK = new Verification(false, true);

        public String mode() {
            if (localLoopback) {
                return "LOCAL_LOOPBACK";
            }
            return legacyProjectToken ? "LEGACY_PROJECT_ALL_ENV" : "ENVIRONMENT";
        }
    }
}
