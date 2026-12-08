package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.EnvironmentMemberRequest;
import com.example.mockplatform.dto.ProjectMemberRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.EnvironmentMember;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.ProjectMember;
import com.example.mockplatform.repository.AppUserRepository;
import com.example.mockplatform.repository.EnvironmentMemberRepository;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.ProjectMemberRepository;
import com.example.mockplatform.security.AccessControlService;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.security.ProjectGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Project membership and shared-environment grant management.
 *
 * <p>Only the project owner (or platform ADMIN) manages members and grants. A project member may
 * be EDITOR or VIEWER; OWNER is not assignable through the API. Environment grants apply to shared
 * environments only and may upgrade or downgrade the project-role default.</p>
 */
@Service
public class MembershipService {

    private final ProjectMemberRepository projectMemberRepository;
    private final EnvironmentMemberRepository environmentMemberRepository;
    private final EnvironmentRepository environmentRepository;
    private final AppUserRepository appUserRepository;
    private final ProjectService projectService;
    private final ProjectGuard projectGuard;
    private final AccessControlService accessControl;
    private final AuthMode authMode;

    public MembershipService(ProjectMemberRepository projectMemberRepository,
                             EnvironmentMemberRepository environmentMemberRepository,
                             EnvironmentRepository environmentRepository,
                             AppUserRepository appUserRepository,
                             ProjectService projectService,
                             ProjectGuard projectGuard,
                             AccessControlService accessControl,
                             AuthMode authMode) {
        this.projectMemberRepository = projectMemberRepository;
        this.environmentMemberRepository = environmentMemberRepository;
        this.environmentRepository = environmentRepository;
        this.appUserRepository = appUserRepository;
        this.projectService = projectService;
        this.projectGuard = projectGuard;
        this.accessControl = accessControl;
        this.authMode = authMode;
    }

    @Transactional(readOnly = true)
    public List<ProjectMember> listMembers(Long projectId) {
        projectGuard.requireProjectOwner(projectId);
        return projectMemberRepository.findByProjectIdOrderByIdAsc(projectId);
    }

    @Transactional
    public ProjectMember addMember(Long projectId, ProjectMemberRequest request) {
        Project project = projectGuard.requireProjectOwner(projectId);
        requireLoginMode();
        String username = normalizeUsername(request.username());
        String role = normalizeProjectRole(request.role());
        if (Objects.equals(username, project.getOwner())) {
            throw new IllegalArgumentException("项目 owner 已是 OWNER，无需重复添加");
        }
        requireExistingUser(username);
        if (projectMemberRepository.existsByProjectIdAndUsername(projectId, username)) {
            throw new IllegalArgumentException("用户 '" + username + "' 已是项目成员");
        }
        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUsername(username);
        member.setRole(role);
        return projectMemberRepository.save(member);
    }

    @Transactional
    public ProjectMember updateMember(Long projectId, String username, ProjectMemberRequest request) {
        Project project = projectGuard.requireProjectOwner(projectId);
        requireLoginMode();
        String target = normalizeUsername(username);
        if (Objects.equals(target, project.getOwner())) {
            throw new IllegalArgumentException("不能修改项目 owner 的角色");
        }
        String role = normalizeProjectRole(request.role());
        ProjectMember member = projectMemberRepository.findByProjectIdAndUsername(projectId, target)
                .orElseThrow(() -> new NotFoundException("Project member '" + target + "' not found"));
        member.setRole(role);
        return projectMemberRepository.save(member);
    }

    @Transactional
    public void removeMember(Long projectId, String username) {
        Project project = projectGuard.requireProjectOwner(projectId);
        requireLoginMode();
        String target = normalizeUsername(username);
        if (Objects.equals(target, project.getOwner())) {
            throw new IllegalArgumentException("不能移除项目 owner");
        }
        if (!projectMemberRepository.existsByProjectIdAndUsername(projectId, target)) {
            throw new NotFoundException("Project member '" + target + "' not found");
        }
        List<Long> environmentIds = environmentRepository.findByProjectIdOrderByIdAsc(projectId)
                .stream().map(Environment::getId).toList();
        if (!environmentIds.isEmpty()) {
            environmentMemberRepository.deleteByEnvironmentIdInAndUsername(environmentIds, target);
        }
        projectMemberRepository.deleteByProjectIdAndUsername(projectId, target);
    }

    @Transactional(readOnly = true)
    public List<EnvironmentMember> listEnvironmentMembers(Long projectId, Long environmentId) {
        projectGuard.requireProjectOwner(projectId);
        environment(projectId, environmentId);
        return environmentMemberRepository.findByEnvironmentIdOrderByIdAsc(environmentId);
    }

    @Transactional
    public EnvironmentMember addEnvironmentMember(Long projectId, Long environmentId,
                                                  EnvironmentMemberRequest request) {
        Environment environment = writableEnvironment(projectId, environmentId);
        String username = normalizeUsername(request.username());
        String permission = normalizePermission(request.permission());
        Project project = projectService.get(projectId);
        if (Objects.equals(username, project.getOwner())) {
            throw new IllegalArgumentException("项目 owner 已拥有全部环境的 MANAGE 权限");
        }
        if (!projectMemberRepository.existsByProjectIdAndUsername(projectId, username)) {
            throw new IllegalArgumentException("只能给项目成员授权，请先添加成员 '" + username + "'");
        }
        if (environmentMemberRepository.findByEnvironmentIdAndUsername(environment.getId(), username).isPresent()) {
            throw new IllegalArgumentException("用户 '" + username + "' 已有该环境的授权");
        }
        EnvironmentMember member = new EnvironmentMember();
        member.setEnvironmentId(environment.getId());
        member.setUsername(username);
        member.setPermission(permission);
        return environmentMemberRepository.save(member);
    }

    @Transactional
    public EnvironmentMember updateEnvironmentMember(Long projectId, Long environmentId, String username,
                                                     EnvironmentMemberRequest request) {
        Environment environment = writableEnvironment(projectId, environmentId);
        String target = normalizeUsername(username);
        String permission = normalizePermission(request.permission());
        EnvironmentMember member = environmentMemberRepository
                .findByEnvironmentIdAndUsername(environment.getId(), target)
                .orElseThrow(() -> new NotFoundException(
                        "Environment grant for '" + target + "' not found"));
        member.setPermission(permission);
        return environmentMemberRepository.save(member);
    }

    @Transactional
    public void removeEnvironmentMember(Long projectId, Long environmentId, String username) {
        Environment environment = writableEnvironment(projectId, environmentId);
        String target = normalizeUsername(username);
        EnvironmentMember member = environmentMemberRepository
                .findByEnvironmentIdAndUsername(environment.getId(), target)
                .orElseThrow(() -> new NotFoundException(
                        "Environment grant for '" + target + "' not found"));
        environmentMemberRepository.delete(member);
    }

    /**
     * Shared environment that belongs to this project. Personal environments are never grantable.
     */
    private Environment writableEnvironment(Long projectId, Long environmentId) {
        projectGuard.requireProjectOwner(projectId);
        requireLoginMode();
        Environment environment = environment(projectId, environmentId);
        if (accessControl.isPrivate(environment)) {
            throw new IllegalArgumentException("个人环境不可授权，仅本人与项目 owner 可见");
        }
        return environment;
    }

    private Environment environment(Long projectId, Long environmentId) {
        Environment environment = environmentRepository.findById(environmentId)
                .orElseThrow(() -> new NotFoundException("Environment " + environmentId + " not found"));
        if (!Objects.equals(projectId, environment.getProjectId())) {
            throw new IllegalArgumentException(
                    "Environment " + environmentId + " does not belong to project " + projectId);
        }
        return environment;
    }

    private void requireLoginMode() {
        if (authMode.isLocalMode()) {
            throw new IllegalStateException("本机免登录模式下不支持成员与授权管理");
        }
    }

    private void requireExistingUser(String username) {
        var user = appUserRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("用户 '" + username + "' 不存在"));
        if (!user.isEnabled()) {
            throw new IllegalArgumentException("用户 '" + username + "' 已被禁用");
        }
    }

    private String normalizeUsername(String username) {
        String value = username == null ? "" : username.trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("username must not be blank");
        }
        return value;
    }

    private String normalizeProjectRole(String role) {
        String value = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case ProjectMember.ROLE_EDITOR -> ProjectMember.ROLE_EDITOR;
            case ProjectMember.ROLE_VIEWER -> ProjectMember.ROLE_VIEWER;
            case ProjectMember.ROLE_OWNER -> throw new IllegalArgumentException(
                    "OWNER 不可通过成员接口分配，请使用项目 owner 转移");
            default -> throw new IllegalArgumentException("Unsupported project role: " + role);
        };
    }

    private String normalizePermission(String permission) {
        String value = permission == null ? "" : permission.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case EnvironmentMember.PERMISSION_EDIT -> EnvironmentMember.PERMISSION_EDIT;
            case EnvironmentMember.PERMISSION_VIEW -> EnvironmentMember.PERMISSION_VIEW;
            default -> throw new IllegalArgumentException("Unsupported environment permission: " + permission);
        };
    }
}
