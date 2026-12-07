package com.example.demo;

import com.example.mockannotations.Mock;

/**
 * Class-level annotation fixture: every declared method becomes a draft.
 */
@Mock
public class AnnotatedClassLevelService {

    public String classLevelGreeting(String name) {
        return "real-class-greeting-" + name;
    }

    public int classLevelNumber() {
        return 7;
    }
}
