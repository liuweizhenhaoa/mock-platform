package com.example.mockplatform.security;

/**
 * Effective role of the current user on one project. {@link #ADMIN} is a platform role and
 * bypasses project ownership; it is not stored in project members.
 */
public enum ProjectRole {
    ADMIN(4),
    OWNER(3),
    EDITOR(2),
    VIEWER(1),
    NONE(0);

    private final int weight;

    ProjectRole(int weight) {
        this.weight = weight;
    }

    public boolean atLeast(ProjectRole required) {
        return weight >= required.weight;
    }

    public String label() {
        return name();
    }
}
