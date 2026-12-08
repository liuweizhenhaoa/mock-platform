package com.example.mockplatform.repository;

import com.example.mockplatform.entity.EnvironmentMember;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface EnvironmentMemberRepository extends JpaRepository<EnvironmentMember, Long> {

    List<EnvironmentMember> findByEnvironmentIdOrderByIdAsc(Long environmentId);

    Optional<EnvironmentMember> findByEnvironmentIdAndUsername(Long environmentId, String username);

    void deleteByEnvironmentId(Long environmentId);

    void deleteByEnvironmentIdIn(Collection<Long> environmentIds);

    void deleteByEnvironmentIdInAndUsername(Collection<Long> environmentIds, String username);
}
