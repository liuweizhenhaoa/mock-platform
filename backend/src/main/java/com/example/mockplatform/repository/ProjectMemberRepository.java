package com.example.mockplatform.repository;

import com.example.mockplatform.entity.ProjectMember;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectMemberRepository extends JpaRepository<ProjectMember, Long> {

    List<ProjectMember> findByProjectIdOrderByIdAsc(Long projectId);

    Optional<ProjectMember> findByProjectIdAndUsername(Long projectId, String username);

    List<ProjectMember> findByUsernameOrderByProjectIdAsc(String username);

    boolean existsByProjectIdAndUsername(Long projectId, String username);

    void deleteByProjectId(Long projectId);

    void deleteByProjectIdAndUsername(Long projectId, String username);
}
