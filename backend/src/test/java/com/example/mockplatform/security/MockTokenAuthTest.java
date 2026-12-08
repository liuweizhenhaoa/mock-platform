package com.example.mockplatform.security;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binding matrix for /mock credentials: environment token, deprecated project token (default
 * environment only), revoked tokens, and the public-loopback mode.
 */
class MockTokenAuthTest {

    private static final String PROJECT_TOKEN = "p".repeat(64);
    private static final String DEFAULT_ENV_TOKEN = "d".repeat(64);
    private static final String DEV_ENV_TOKEN = "v".repeat(64);

    private final Project project = project();
    private final Environment defaultEnvironment = environment("default", true, DEFAULT_ENV_TOKEN, false);
    private final Environment devEnvironment = environment("dev", false, DEV_ENV_TOKEN, false);

    @Test
    void environmentTokenWorksOnlyForItsOwnEnvironment() {
        MockTokenAuth auth = auth(true, true);

        assertThat(auth.verify(project, defaultEnvironment, DEFAULT_ENV_TOKEN, null))
                .isEqualTo(new MockTokenAuth.Verification(true, false));
        assertThat(auth.verify(project, devEnvironment, DEV_ENV_TOKEN, null))
                .isEqualTo(new MockTokenAuth.Verification(true, false));
        assertThat(auth.verify(project, devEnvironment, DEFAULT_ENV_TOKEN, null).valid()).isFalse();
        assertThat(auth.verify(project, defaultEnvironment, DEV_ENV_TOKEN, null).valid()).isFalse();
    }

    @Test
    void legacyProjectTokenMapsToTheDefaultEnvironmentOnly() {
        MockTokenAuth auth = auth(true, true);

        MockTokenAuth.Verification defaultResult =
                auth.verify(project, defaultEnvironment, PROJECT_TOKEN, null);
        assertThat(defaultResult.valid()).isTrue();
        assertThat(defaultResult.legacyProjectToken()).isTrue();
        assertThat(defaultResult.mode()).isEqualTo("LEGACY_PROJECT_DEFAULT_ENV");

        assertThat(auth.verify(project, devEnvironment, PROJECT_TOKEN, null).valid()).isFalse();
    }

    @Test
    void queryTokenIsAFallbackAndBlankTokensAreRejected() {
        MockTokenAuth auth = auth(true, true);

        assertThat(auth.verify(project, defaultEnvironment, null, DEFAULT_ENV_TOKEN).valid()).isTrue();
        assertThat(auth.verify(project, defaultEnvironment, " ", " ").valid()).isFalse();
        assertThat(auth.verify(project, defaultEnvironment, "wrong", null).valid()).isFalse();
    }

    @Test
    void revokedEnvironmentTokenFailsEvenForTheDefaultEnvironment() {
        MockTokenAuth auth = auth(true, true);
        Environment revoked = environment("default", true, DEFAULT_ENV_TOKEN, true);

        assertThat(auth.verify(project, revoked, DEFAULT_ENV_TOKEN, null).valid()).isFalse();
        // The legacy project token remains usable on the default environment during compatibility.
        MockTokenAuth.Verification legacy = auth.verify(project, revoked, PROJECT_TOKEN, null);
        assertThat(legacy.valid()).isTrue();
        assertThat(legacy.legacyProjectToken()).isTrue();
    }

    @Test
    void legacyCompatibilityCanBeDisabled() {
        MockTokenAuth auth = auth(true, false);

        assertThat(auth.verify(project, defaultEnvironment, PROJECT_TOKEN, null).valid()).isFalse();
        assertThat(auth.verify(project, defaultEnvironment, DEFAULT_ENV_TOKEN, null).valid()).isTrue();
    }

    @Test
    void loopbackWithoutTokenRequirementIsPublic() {
        MockTokenAuth auth = auth(false, true);

        assertThat(auth.isRequired()).isFalse();
        assertThat(auth.verify(project, devEnvironment, null, null).valid()).isTrue();
        assertThat(auth.verify(project, devEnvironment, "wrong", null).valid()).isTrue();
    }

    private MockTokenAuth auth(boolean required, boolean legacyCompatibility) {
        return new MockTokenAuth(required, required ? "0.0.0.0" : "127.0.0.1", legacyCompatibility);
    }

    private Project project() {
        Project value = new Project();
        value.setCode("DEMO");
        value.setMockToken(PROJECT_TOKEN);
        return value;
    }

    private Environment environment(String code, boolean isDefault, String token, boolean revoked) {
        Environment value = new Environment();
        value.setProjectId(1L);
        value.setCode(code);
        value.setName(code);
        value.setDefault(isDefault);
        value.setMockToken(token);
        value.setMockTokenDisabled(revoked);
        return value;
    }
}
