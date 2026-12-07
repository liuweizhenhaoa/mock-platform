package com.example.mockplatform.security;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Validates the per-project agent token used by /api/agent/**.
 */
@Component
public class AgentTokenAuth {

    private final ProjectRepository projectRepository;

    public AgentTokenAuth(ProjectRepository projectRepository) {
        this.projectRepository = projectRepository;
    }

    public Project requireProject(String projectCode) {
        if (projectCode == null || projectCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing project code");
        }
        return projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException("Project code '" + projectCode + "' not found"));
    }

    public void verify(Project project, String token) {
        if (project.isAgentTokenDisabled()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Agent token disabled");
        }
        String expected = project.getAgentToken();
        if (token == null || token.isBlank() || expected == null || expected.isBlank()
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid agent token");
        }
    }
}
