package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentMemberRequest;
import com.example.mockplatform.dto.ProjectMemberRequest;
import com.example.mockplatform.entity.EnvironmentMember;
import com.example.mockplatform.entity.ProjectMember;
import com.example.mockplatform.service.MembershipService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Membership and shared-environment grants. Every route requires the project owner (or ADMIN);
 * project ids and environment ids are always resolved through that project.
 */
@RestController
@RequestMapping("/api/projects/{projectId}")
public class MembershipController {

    private final MembershipService membershipService;

    public MembershipController(MembershipService membershipService) {
        this.membershipService = membershipService;
    }

    @GetMapping("/members")
    public List<ProjectMember> members(@PathVariable Long projectId) {
        return membershipService.listMembers(projectId);
    }

    @PostMapping("/members")
    @ResponseStatus(HttpStatus.CREATED)
    public ProjectMember addMember(@PathVariable Long projectId,
                                   @Valid @RequestBody ProjectMemberRequest request) {
        return membershipService.addMember(projectId, request);
    }

    @PutMapping("/members/{username}")
    public ProjectMember updateMember(@PathVariable Long projectId,
                                      @PathVariable String username,
                                      @Valid @RequestBody ProjectMemberRequest request) {
        return membershipService.updateMember(projectId, username, request);
    }

    @DeleteMapping("/members/{username}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(@PathVariable Long projectId, @PathVariable String username) {
        membershipService.removeMember(projectId, username);
    }

    @GetMapping("/environments/{environmentId}/members")
    public List<EnvironmentMember> environmentMembers(@PathVariable Long projectId,
                                                      @PathVariable Long environmentId) {
        return membershipService.listEnvironmentMembers(projectId, environmentId);
    }

    @PostMapping("/environments/{environmentId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    public EnvironmentMember addEnvironmentMember(@PathVariable Long projectId,
                                                  @PathVariable Long environmentId,
                                                  @Valid @RequestBody EnvironmentMemberRequest request) {
        return membershipService.addEnvironmentMember(projectId, environmentId, request);
    }

    @PutMapping("/environments/{environmentId}/members/{username}")
    public EnvironmentMember updateEnvironmentMember(@PathVariable Long projectId,
                                                     @PathVariable Long environmentId,
                                                     @PathVariable String username,
                                                     @Valid @RequestBody EnvironmentMemberRequest request) {
        return membershipService.updateEnvironmentMember(projectId, environmentId, username, request);
    }

    @DeleteMapping("/environments/{environmentId}/members/{username}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeEnvironmentMember(@PathVariable Long projectId,
                                        @PathVariable Long environmentId,
                                        @PathVariable String username) {
        membershipService.removeEnvironmentMember(projectId, environmentId, username);
    }
}
