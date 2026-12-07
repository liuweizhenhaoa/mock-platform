package com.example.mockplatform.service;

/**
 * Builds a minimal placeholder return value for an annotation draft. Placeholders are always
 * explicitly marked unconfirmed and can never be enabled without a human edit.
 */
public final class PlaceholderReturnGenerator {

    private PlaceholderReturnGenerator() {
    }

    public static String placeholder(String returnType) {
        String type = returnType == null ? "" : returnType.trim();
        if (type.isEmpty() || "void".equals(type) || "java.lang.Void".equals(type)) {
            return "null";
        }
        if (type.endsWith("[]")) {
            return "[]";
        }
        String simple = simpleName(type);
        return switch (simple) {
            case "String", "CharSequence" -> "\"\"";
            case "char", "Character" -> "\" \"";
            case "boolean", "Boolean" -> "false";
            case "byte", "short", "int", "long", "float", "double",
                 "Byte", "Short", "Integer", "Long", "Float", "Double",
                 "BigInteger", "BigDecimal", "Number", "AtomicInteger", "AtomicLong" -> "0";
            case "List", "Set", "Collection", "Iterable", "Queue", "Deque",
                 "ArrayList", "LinkedList", "HashSet", "LinkedHashSet", "TreeSet" -> "[]";
            case "Map", "HashMap", "LinkedHashMap", "TreeMap", "Properties" -> "{}";
            case "Optional" -> "null";
            default -> "{}";
        };
    }

    private static String simpleName(String type) {
        String base = type;
        int generic = base.indexOf('<');
        if (generic >= 0) {
            base = base.substring(0, generic);
        }
        int dot = base.lastIndexOf('.');
        if (dot >= 0) {
            base = base.substring(dot + 1);
        }
        return base;
    }

    public static boolean isPlaceholder(String returnJson, String returnType) {
        return returnJson != null && returnJson.trim().equals(placeholder(returnType));
    }
}
