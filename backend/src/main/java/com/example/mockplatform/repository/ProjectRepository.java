package com.example.mockplatform.repository;

import com.example.mockplatform.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectRepository extends JpaRepository<Project, Long> {
    Optional<Project> findByCode(String code);

    boolean existsByCode(String code);

    List<Project> findByOwnerOrderByIdAsc(String owner);
}
