package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "http_scenarios", uniqueConstraints = @UniqueConstraint(
        columnNames = {"environment_id", "actor", "code"}))
@Getter
@Setter
@NoArgsConstructor
public class HttpScenario {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String actor;

    @Column(nullable = false, length = 64)
    private String code;

    @Column(nullable = false, columnDefinition = "text")
    private String definition;
}
