package com.example.mockagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates platform rules against the target JVM's classpath.
 *
 * <p>The platform cannot perform this check because it has no access to the business application's
 * classpath. Validation loads classes without initializing them and never throws to the caller.</p>
 *
 * <p>ARG_TYPE_MISMATCH is a heuristic: the class and method name exist, but no overload can
 * possibly accept the rule's argument match values. For EQUALS a JSON array expects a matching
 * parameter count, while a scalar/non-array value expects exactly one parameter. CONTAINS and
 * REGEX can match the joined argument text, so they are incompatible only with zero-parameter
 * methods (REGEX additionally allows zero parameters when the regex matches an empty string).</p>
 */
public final class RuleValidator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RuleValidator() {
    }

    public record RuleStatus(Long ruleId, String status, String message) {
    }

    public static List<RuleStatus> validate(List<MethodRule> rules) {
        List<RuleStatus> result = new ArrayList<>();
        for (MethodRule rule : rules) {
            result.add(validate(rule));
        }
        return result;
    }

    private static RuleStatus validate(MethodRule rule) {
        String className = rule.getClassName();
        String methodName = rule.getMethodName();
        try {
            Class<?> type = loadClass(className);
            if (type == null) {
                return invalid(rule, "CLASS_NOT_FOUND",
                        "class not found in agent classpath: " + className);
            }
            Method[] declared = type.getDeclaredMethods();
            List<Method> overloads = Arrays.stream(declared)
                    .filter(method -> method.getName().equals(methodName))
                    .toList();
            if (overloads.isEmpty()) {
                return invalid(rule, "METHOD_NOT_FOUND",
                        "method not found on " + className + ": " + methodName);
            }
            String mismatch = argumentMismatch(rule, className, methodName, overloads);
            if (mismatch != null) {
                return invalid(rule, "ARG_TYPE_MISMATCH", mismatch);
            }
            return new RuleStatus(rule.getRuleId(), "LOADED",
                    "class and method found (" + overloads.size() + " overload(s)); rule loaded");
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return invalid(rule, "VALIDATION_ERROR",
                    "validation failed: " + t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    private static Class<?> loadClass(String className) throws ClassNotFoundException {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        if (context != null) {
            try {
                return Class.forName(className, false, context);
            } catch (ClassNotFoundException ignored) {
                // Fall back to the agent's loader; the rule may target an agent-visible class.
            }
        }
        try {
            return Class.forName(className, false, RuleValidator.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private static String argumentMismatch(MethodRule rule, String className, String methodName,
                                           List<Method> overloads) {
        String matchType = rule.getArgMatchType() == null
                ? "NONE" : rule.getArgMatchType().trim().toUpperCase();
        if (matchType.isEmpty() || "NONE".equals(matchType)) {
            return null;
        }
        String value = rule.getArgMatchValue();
        if (value == null) {
            value = "";
        }
        Set<Integer> counts = new LinkedHashSet<>();
        for (Method method : overloads) {
            counts.add(method.getParameterCount());
        }
        return switch (matchType) {
            case "EQUALS" -> equalsMismatch(className, methodName, value, counts);
            case "CONTAINS" -> counts.stream().anyMatch(count -> count >= 1)
                    ? null : incompatible("CONTAINS", className, methodName, counts);
            case "REGEX" -> regexMismatch(className, methodName, value, counts);
            default -> null;
        };
    }

    private static String equalsMismatch(String className, String methodName, String value,
                                         Set<Integer> counts) {
        JsonNode array = parseArray(value);
        if (array != null) {
            int expected = array.size();
            if (expected >= 1 && counts.contains(expected)) {
                return null;
            }
            return "no overload compatible with EQUALS JSON array of " + expected
                    + " argument(s); overload parameter counts: " + counts;
        }
        if (counts.contains(1)) {
            return null;
        }
        return "no overload compatible with EQUALS scalar value; overload parameter counts: " + counts;
    }

    private static String regexMismatch(String className, String methodName, String value,
                                        Set<Integer> counts) {
        if (counts.stream().anyMatch(count -> count >= 1)) {
            return null;
        }
        if (counts.contains(0)) {
            try {
                if (Pattern.compile(value).matcher("").find()) {
                    return null;
                }
            } catch (PatternSyntaxException ignored) {
                // Platform format validation already rejects this; fall through to mismatch.
            }
        }
        return incompatible("REGEX", className, methodName, counts);
    }

    private static String incompatible(String matchType, String className, String methodName,
                                       Set<Integer> counts) {
        return "no overload compatible with " + matchType + " argument matching on "
                + className + "#" + methodName + "; overload parameter counts: " + counts;
    }

    private static JsonNode parseArray(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (!trimmed.startsWith("[")) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(trimmed);
            return node != null && node.isArray() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static RuleStatus invalid(MethodRule rule, String status, String message) {
        return new RuleStatus(rule.getRuleId(), status, message);
    }
}
