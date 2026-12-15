package com.example.mockfixture;

/**
 * Weaving fixture kept outside {@code com.example.mockagent} because the agent ignores its own
 * package. Do not reference this class from tests before installing the transformer.
 */
public class PrivateMethodTarget {

    private String privateInstance(String input) {
        return "real-instance:" + input;
    }

    private static String privateStatic(String label, int count) {
        return "real-static:" + label + ":" + count;
    }

    private String privateWithArgs(String name, int count) {
        return "real-args:" + name + ":" + count;
    }
}
