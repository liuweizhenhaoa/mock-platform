package com.example.demo;

import com.example.mockannotations.Mock;

/**
 * Fixture for the annotation auto-discovery verification. Every annotated method must keep its
 * real behaviour until the platform draft is reviewed and enabled.
 */
public class AnnotatedDemoService {

    @Mock
    public User annotatedUser(String id) {
        return new User(id, "real-annotated-" + id, 30);
    }

    @Mock("{\"id\":\"42\",\"name\":\"Annotated Value\",\"age\":30}")
    public User preconfiguredUser(String id) {
        return new User(id, "real-preconfigured-" + id, 30);
    }

    @Mock
    public boolean annotatedFlag() {
        return false;
    }

    @Mock
    public String overloaded(String value) {
        return "real-string-" + value;
    }

    @Mock
    public String overloaded(int value) {
        return "real-int-" + value;
    }

    public String plain(String value) {
        return "plain-" + value;
    }
}
