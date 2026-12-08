package com.example.mockplatform.security;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.EnvironmentMember;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.ProjectMember;
import com.example.mockplatform.repository.EnvironmentMemberRepository;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.ProjectMemberRepository;
import com.example.mockplatform.repository.ProjectRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * Single authorization entry point for project and environment access.
 *
 * <ul>
 *   <li>Local no-login mode is unrestricted and runs as the fixed {@code local} owner.</li>
 *   <li>ADMIN is a platform role with full cross-project read/write (decision 2026-12-08).</li>
 *   <li>Project owner has MANAGE on every environment, including other users' personal ones.</li>
 *   <li>Project EDITOR may write every shared environment; VIEWER is read-only.</li>
 *   <li>PRIVATE ({@code dev-{user}}) environments are visible to their owner and the project
 *       owner only; explicit environment grants never apply to them.</li>
 * </ul>
 */
@Service
public class AccessControlService {

    public static final String VISIBILITY_SHARED = "SHARED";
    public static final String VISIBILITY_PRIVATE = "PRIVATE";

    private final AuthMode authMode;
    private final ProjectRepository projectRepository;
    private final ProjectMemberRepository projectMemberRepository;
    private final EnvironmentRepository environmentRepository;
    private final EnvironmentMemberRepository environmentMemberRepository;

    public AccessControlService(AuthMode authMode,
                                ProjectRepository projectRepository,
                                ProjectMemberRepository projectMemberRepository,
                                EnvironmentRepository environmentRepository,
                                EnvironmentMemberRepository environmentMemberRepository) {
        this.authMode = authMode;
        this.projectRepository = projectRepository;
        this.projectMemberRepository = projectMemberRepository;
        this.environmentRepository = environmentRepository;
        this.environmentMemberRepository = environmentMemberRepository;
    }

    public boolean isLocalMode() {
        return authMode.isLocalMode();
    }

    public boolean isAdmin() {
        return !authMode.isLocalMode() && CurrentUser.isAdmin();
    }

    public String username() {
        return CurrentUser.username();
    }

    /**
     * Effective project role. ADMIN bypasses ownership; the owner row is equivalent to OWNER.
     */
    public ProjectRole roleOnProject(Project project) {
        if (authMode.isLocalMode()) {
            return ProjectRole.OWNER;
        }
        if (isAdmin()) {
            return ProjectRole.ADMIN;
        }
        String user = username();
        if (Objects.equals(user, project.getOwner())) {
            return ProjectRole.OWNER;
        }
        return projectMemberRepository.findByProjectIdAndUsername(project.getId(), user)
                .map(member -> switch (member.getRole() == null ? "" : member.getRole()) {
                    case ProjectMember.ROLE_OWNER -> ProjectRole.OWNER;
                    case ProjectMember.ROLE_EDITOR -> ProjectRole.EDITOR;
                    default -> ProjectRole.VIEWER;
                })
                .orElse(ProjectRole.NONE);
    }

    public Project requireProject(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new NotFoundException("Project " + projectId + " not found"));
        if (roleOnProject(project) == ProjectRole.NONE) {
            throw new AccessDeniedException("Project " + projectId + " is not accessible for the current user");
        }
        return project;
    }

    /** Project settings, destructive actions, token reveal and member management. */
    public Project requireProjectOwner(Long projectId) {
        Project project = requireProject(projectId);
        if (!roleOnProject(project).atLeast(ProjectRole.OWNER)) {
            throw new AccessDeniedException("Project owner role required");
        }
        return project;
    }

    /** Project-level configuration such as topics and rule templates. */
    public Project requireProjectEditor(Long projectId) {
        Project project = requireProject(projectId);
        if (!roleOnProject(project).atLeast(ProjectRole.EDITOR)) {
            throw new AccessDeniedException("Project editor role required");
        }
        return project;
    }

    /** Admin or project owner sees every environment; members see shared plus their personal. */
    public boolean hasFullEnvironmentAccess(Project project) {
        return roleOnProject(project).atLeast(ProjectRole.OWNER);
    }

    public List<Environment> listAccessibleEnvironments(Project project) {
        List<Environment> environments = environmentRepository.findByProjectIdOrderByIdAsc(project.getId());
        if (hasFullEnvironmentAccess(project)) {
            return environments;
        }
        String user = username();
        return environments.stream()
                .filter(environment -> !isPrivate(environment) || Objects.equals(user, environment.getOwner()))
                .toList();
    }

    public AccessLevel accessOn(Project project, Environment environment) {
        if (!Objects.equals(project.getId(), environment.getProjectId())) {
            return AccessLevel.NONE;
        }
        ProjectRole role = roleOnProject(project);
        if (role == ProjectRole.ADMIN || role == ProjectRole.OWNER) {
            return AccessLevel.MANAGE;
        }
        String user = username();
        if (environment.getOwner() != null && Objects.equals(user, environment.getOwner())) {
            return AccessLevel.MANAGE;
        }
        if (isPrivate(environment)) {
            return AccessLevel.NONE;
        }
        AccessLevel fromRole = switch (role) {
            case EDITOR -> AccessLevel.EDIT;
            case VIEWER -> AccessLevel.VIEW;
            default -> AccessLevel.NONE;
        };
        return environmentMemberRepository.findByEnvironmentIdAndUsername(environment.getId(), user)
                .map(this::grantLevel)
                .orElse(fromRole);
    }

    /**
     * Applies an explicit environment grant. A grant may upgrade (VIEWER -> EDIT) or downgrade
     * (EDITOR -> VIEW) the project role, which is why it replaces rather than merges.
     */
    private AccessLevel grantLevel(EnvironmentMember member) {
        return EnvironmentMember.PERMISSION_EDIT.equals(member.getPermission())
                ? AccessLevel.EDIT : AccessLevel.VIEW;
    }

    public Environment requireEnvironmentAccess(Project project, Environment environment, AccessLevel required) {
        if (!Objects.equals(project.getId(), environment.getProjectId())) {
            throw new IllegalArgumentException(
                    "Environment " + environment.getId() + " does not belong to project " + project.getId());
        }
        AccessLevel actual = accessOn(project, environment);
        if (actual == AccessLevel.NONE) {
            // Hide private environments of other users instead of confirming they exist.
            if (isPrivate(environment)) {
                throw new NotFoundException("Environment " + environment.getId() + " not found");
            }
            throw new AccessDeniedException("Environment " + environment.getId() + " is not accessible");
        }
        if (!actual.atLeast(required)) {
            throw new AccessDeniedException(
                    "Environment " + environment.getId() + " requires " + required.label() + " access");
        }
        return environment;
    }

    public Environment requireEnvironmentId(Project project, Long environmentId, AccessLevel required) {
        Environment environment = environmentRepository.findById(environmentId)
                .orElseThrow(() -> new NotFoundException("Environment " + environmentId + " not found"));
        return requireEnvironmentAccess(project, environment, required);
    }

    public boolean isPrivate(Environment environment) {
        return VISIBILITY_PRIVATE.equalsIgnoreCase(environment.getVisibility());
    }

    public boolean isShared(Environment environment) {
        return !isPrivate(environment);
    }

    /** Project owner of the environment's project, used as the fallback owner of legacy rows. */
    public String environmentOwner(Project project, Environment environment) {
        return environment.getOwner() == null || environment.getOwner().isBlank()
                ? project.getOwner() : environment.getOwner();
    }
}
