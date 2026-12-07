package com.example.mockplatform.controller;

import com.example.mockplatform.security.ProjectGuard;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serves the shaded java agent jar so the Agent page can offer a one-click download instead of
 * asking users to find a build artifact on the server filesystem.
 */
@RestController
@RequestMapping("/api/projects/{projectId}/agent")
public class AgentJarController {

    private static final String JAR_NAME = "mock-agent.jar";

    private final ProjectGuard projectGuard;
    private final String configuredPath;

    public AgentJarController(ProjectGuard projectGuard,
                              @Value("${mock.agent.jar-path:}") String configuredPath) {
        this.projectGuard = projectGuard;
        this.configuredPath = configuredPath;
    }

    @GetMapping("/download")
    public ResponseEntity<?> download(@PathVariable Long projectId) {
        projectGuard.requireProject(projectId);
        Path jar = locate();
        if (jar == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", "服务端未找到 mock-agent.jar，请先执行 mvn -pl mock-agent -am package");
            body.put("searched", searched());
            return ResponseEntity.status(404).body(body);
        }
        Resource resource = new FileSystemResource(jar);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + JAR_NAME + "\"")
                .contentType(MediaType.parseMediaType("application/java-archive"))
                .contentLength(jar.toFile().length())
                .body(resource);
    }

    private Path locate() {
        for (Path candidate : candidates()) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private List<Path> candidates() {
        if (configuredPath != null && !configuredPath.isBlank()) {
            return List.of(Path.of(configuredPath));
        }
        return List.of(
                Path.of("mock-agent", "target", JAR_NAME),
                Path.of("..", "mock-agent", "target", JAR_NAME));
    }

    private List<String> searched() {
        return candidates().stream().map(Path::toString).toList();
    }
}
