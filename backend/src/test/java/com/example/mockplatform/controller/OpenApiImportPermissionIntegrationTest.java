package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.ProjectMember;
import com.example.mockplatform.repository.ProjectMemberRepository;
import com.example.mockplatform.service.ProjectService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The import wizard must require EDIT on the target environment, not just project ownership or
 * the platform ADMIN role. Authentication is enabled so the permission matrix is real; the
 * controller is invoked directly to avoid building a session in this focused test.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:openapi-perm;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true"
})
class OpenApiImportPermissionIntegrationTest {

    private static final String DOC = """
            {"openapi":"3.0.0","paths":{"/x":{"get":{"responses":{"200":{
              "content":{"application/json":{"example":{"ok":true}}}}}}}}}
            """;

    @Autowired
    private OpenApiImportController controller;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private ProjectMemberRepository memberRepository;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void viewerCannotPreviewAndEditorCan() {
        authenticate("alice");
        Project project = projectService.create(new ProjectRequest("PERM" + System.nanoTime(), "perm", null));
        Environment environment = projectService.ensureDefaultEnvironment(project.getId());
        member("bob", project.getId(), ProjectMember.ROLE_VIEWER);

        authenticate("bob");
        assertThatThrownBy(() -> controller.preview(project.getId(), file(), environment.getId(),
                false, false, false, null))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("EDIT");

        ProjectMember membership = memberRepository
                .findByProjectIdAndUsername(project.getId(), "bob").orElseThrow();
        membership.setRole(ProjectMember.ROLE_EDITOR);
        memberRepository.saveAndFlush(membership);

        var preview = controller.preview(project.getId(), file(), environment.getId(),
                false, false, false, null);
        assertThat(preview.counts().get("new")).isEqualTo(1);
        assertThat(preview.rows()).hasSize(1);
    }

    @Test
    void outsiderCannotPreview() {
        authenticate("alice");
        Project project = projectService.create(
                new ProjectRequest("PERMOUT" + System.nanoTime(), "perm out", null));
        Environment environment = projectService.ensureDefaultEnvironment(project.getId());

        authenticate("mallory");
        assertThatThrownBy(() -> controller.preview(project.getId(), file(), environment.getId(),
                false, false, false, null))
                .isInstanceOf(AccessDeniedException.class);
    }

    private void authenticate(String user) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    private void member(String user, Long projectId, String role) {
        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUsername(user);
        member.setRole(role);
        memberRepository.save(member);
    }

    private MockMultipartFile file() {
        return new MockMultipartFile("file", "spec.json", "application/json",
                DOC.getBytes(StandardCharsets.UTF_8));
    }
}
