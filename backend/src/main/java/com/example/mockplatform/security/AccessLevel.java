package com.example.mockplatform.security;

/**
 * Effective permission on one environment. MANAGE additionally allows renaming/deleting the
 * environment and granting members.
 */
public enum AccessLevel {
    MANAGE(3),
    EDIT(2),
    VIEW(1),
    NONE(0);

    private final int weight;

    AccessLevel(int weight) {
        this.weight = weight;
    }

    public boolean atLeast(AccessLevel required) {
        return weight >= required.weight;
    }

    public String label() {
        return name();
    }
}
