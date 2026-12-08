package com.example.mockplatform.security;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Binding matrix for /api/agent credentials: environment token, deprecated project token (all
 * environments during compatibility), revocation and the disabled compatibility switch.
 */
class AgentTokenAuthTest {

    private static final String PROJECT_TOKEN = "p".repeat(64);
    private static final String DEFAULT_ENV_TOKEN = "d".repeat(64);
    private static final String DEV_ENV_TOKEN = "v".repeat(64);

    private final Project project = project();
    private final Environment defaultEnvironment = environment("default", DEFAULT_ENV_TOKEN, false);
    private final Environment devEnvironment = environment("dev", DEV_ENV_TOKEN, false);

    @Test
    void environmentTokenWorksOnlyForItsOwnEnvironment() {
        AgentTokenAuth auth = auth(true);

        AgentTokenAuth.Verification own = auth.verify(project, defaultEnvironment, DEFAULT_ENV_TOKEN);
        assertThat(own.legacyProjectToken()).isFalse();
        assertThat(own.mode()).isEqualTo("ENVIRONMENT");
        assertThat(auth.verify(project, devEnvironment, DEV_ENV_TOKEN).legacyProjectToken()).isFalse();

        assertUnauthorized(() -> auth.verify(project, devEnvironment, DEFAULT_ENV_TOKEN));
        assertUnauthorized(() -> auth.verify(project, defaultEnvironment, DEV_ENV_TOKEN));
    }

    @Test
    void legacyProjectTokenWorksForEveryEnvironmentDuringCompatibility() {
        AgentTokenAuth auth = auth(true);

        AgentTokenAuth.Verification defaults = auth.verify(project, defaultEnvironment, PROJECT_TOKEN);
        assertThat(defaults.legacyProjectToken()).isTrue();
        assertThat(defaults.mode()).isEqualTo("LEGACY_PROJECT_ALL_ENV");

        AgentTokenAuth.Verification dev = auth.verify(project, devEnvironment, PROJECT_TOKEN);
        assertThat(dev.legacyProjectToken()).isTrue();
    }

    @Test
    void missingOrWrongTokensAreRejected() {
        AgentTokenAuth auth = auth(true);

        assertUnauthorized(() -> auth.verify(project, defaultEnvironment, null));
        assertUnauthorized(() -> auth.verify(project, defaultEnvironment, " "));
        assertUnauthorized(() -> auth.verify(project, defaultEnvironment, "wrong"));
    }

    @Test
    void revokedEnvironmentTokenFailsWhileTheLegacyTokenStillWorks() {
        AgentTokenAuth auth = auth(true);
        Environment revoked = environment("default", DEFAULT_ENV_TOKEN, true);

        assertUnauthorized(() -> auth.verify(project, revoked, DEFAULT_ENV_TOKEN));
        assertThat(auth.verify(project, revoked, PROJECT_TOKEN).legacyProjectToken()).isTrue();
    }

    @Test
    void disabledProjectTokenBreaksOnlyTheLegacyPath() {
        AgentTokenAuth auth = auth(true);
        project.setAgentTokenDisabled(true);

        assertThat(auth.verify(project, devEnvironment, DEV_ENV_TOKEN).legacyProjectToken()).isFalse();
        assertUnauthorized(() -> auth.verify(project, devEnvironment, PROJECT_TOKEN));
    }

    @Test
    void legacyCompatibilityCanBeDisabled() {
        AgentTokenAuth auth = auth(false);

        assertUnauthorized(() -> auth.verify(project, devEnvironment, PROJECT_TOKEN));
        assertThat(auth.verify(project, devEnvironment, DEV_ENV_TOKEN).legacyProjectToken()).isFalse();
    }

    @Test
    void localLoopbackRequestMayOmitTheTokenInLocalMode() {
        AgentTokenAuth auth = auth(true);

        AgentTokenAuth.Verification missing = auth.verify(project, defaultEnvironment, null, true);
        assertThat(missing.localLoopback()).isTrue();
        assertThat(missing.mode()).isEqualTo("LOCAL_LOOPBACK");

        assertThat(auth.verify(project, devEnvironment, " ", true).mode()).isEqualTo("LOCAL_LOOPBACK");
    }

    @Test
    void loopbackTrustRequiresLocalModeAndALoopbackRequest() {
        AgentTokenAuth local = auth(true);

        assertUnauthorized(() -> local.verify(project, defaultEnvironment, null, false));

        AgentTokenAuth authenticated = new AgentTokenAuth(null, true, authenticatedAuthMode());
        assertUnauthorized(() -> authenticated.verify(project, defaultEnvironment, null, true));
    }

    @Test
    void explicitTokenIsStillVerifiedOnLoopback() {
        AgentTokenAuth auth = auth(true);

        assertThat(auth.verify(project, defaultEnvironment, DEFAULT_ENV_TOKEN, true).mode())
                .isEqualTo("ENVIRONMENT");
        assertUnauthorized(() -> auth.verify(project, defaultEnvironment, "wrong", true));
    }

    private AgentTokenAuth auth(boolean legacyCompatibility) {
        return new AgentTokenAuth(null, legacyCompatibility, localAuthMode());
    }

    private AuthMode localAuthMode() {
        return new AuthMode("", "127.0.0.1", "admin", "", "", "");
    }

    private AuthMode authenticatedAuthMode() {
        return new AuthMode("true", "127.0.0.1", "admin", "", "", "");
    }

    private Project project() {
        Project value = new Project();
        value.setCode("DEMO");
        value.setAgentToken(PROJECT_TOKEN);
        return value;
    }

    private Environment environment(String code, String agentToken, boolean revoked) {
        Environment value = new Environment();
        value.setProjectId(1L);
        value.setCode(code);
        value.setName(code);
        value.setAgentToken(agentToken);
        value.setAgentTokenDisabled(revoked);
        return value;
    }

    private void assertUnauthorized(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode())
                        .isEqualTo(HttpStatus.UNAUTHORIZED));
    }
}
