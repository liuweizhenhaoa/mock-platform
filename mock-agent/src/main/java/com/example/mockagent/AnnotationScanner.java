package com.example.mockagent;

import com.example.mockannotations.Mock;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.pool.TypePool;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * One-shot startup scan of the application classpath for {@link Mock} annotations.
 *
 * <p>Only class/method metadata is collected; source code is never read or uploaded. Classes are
 * loaded with initialization disabled so annotations can be inspected without starting the
 * application's static initializers before the agent has installed its transformer.</p>
 */
public final class AnnotationScanner {

    private static final int MAX_CLASSES = 20_000;
    private static final String[] SKIPPED_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.", "jakarta.",
            "org.springframework.", "org.apache.", "org.slf4j.", "ch.qos.",
            "com.fasterxml.", "net.bytebuddy.", "com.example.mockagent.",
            "com.example.mockannotations."
    };

    private AnnotationScanner() {
    }

    public record ScannedAnnotation(String className,
                                    String methodName,
                                    String signature,
                                    List<String> paramTypes,
                                    String returnType,
                                    String returnJson) {
    }

    public record ScanResult(List<ScannedAnnotation> annotations,
                             Map<String, Set<String>> methodsByClass) {
        static ScanResult empty() {
            return new ScanResult(List.of(), Map.of());
        }
    }

    public static ScanResult scan() {
        ClassLoader loader = classLoader();
        TypePool typePool = TypePool.Default.of(loader);
        Set<String> visited = new LinkedHashSet<>();
        List<ScannedAnnotation> annotations = new ArrayList<>();
        Map<String, Set<String>> methodsByClass = new LinkedHashMap<>();
        int[] loaded = {0};

        String classPath = System.getProperty("java.class.path", "");
        for (String entry : classPath.split(File.pathSeparator)) {
            if (entry.isBlank() || loaded[0] >= MAX_CLASSES) {
                continue;
            }
            try {
                File file = new File(entry);
                if (file.isDirectory()) {
                    scanDirectory(file.toPath(), typePool, visited, annotations, methodsByClass, loaded);
                } else if (file.isFile() && entry.endsWith(".jar")) {
                    scanJar(file.toPath(), typePool, visited, annotations, methodsByClass, loaded);
                }
            } catch (Exception e) {
                MockAgent.log("annotation scan skipped " + entry + ": " + e.getMessage());
            }
        }
        annotations.sort(Comparator.comparing(ScannedAnnotation::className)
                .thenComparing(ScannedAnnotation::methodName)
                .thenComparing(annotation -> String.join(",", annotation.paramTypes())));
        if (!annotations.isEmpty()) {
            MockAgent.log("discovered " + annotations.size() + " @Mock method(s) in "
                    + methodsByClass.size() + " class(es)");
        }
        return new ScanResult(List.copyOf(annotations), Map.copyOf(methodsByClass));
    }

    private static void scanDirectory(Path root,
                                      TypePool typePool,
                                      Set<String> visited,
                                      List<ScannedAnnotation> annotations,
                                      Map<String, Set<String>> methodsByClass,
                                      int[] loaded) throws Exception {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(path -> path.toString().endsWith(".class"))
                    .filter(Files::isRegularFile)
                    .forEach(path -> {
                        if (loaded[0] >= MAX_CLASSES) {
                            return;
                        }
                        String relative = root.relativize(path).toString().replace(File.separatorChar, '/');
                        String className = className(relative);
                        inspect(className, typePool, visited, annotations, methodsByClass, loaded);
                    });
        }
    }

    private static void scanJar(Path jarPath,
                                TypePool typePool,
                                Set<String> visited,
                                List<ScannedAnnotation> annotations,
                                Map<String, Set<String>> methodsByClass,
                                int[] loaded) throws Exception {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                if (loaded[0] >= MAX_CLASSES) {
                    return;
                }
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class") || name.startsWith("META-INF/")) {
                    continue;
                }
                String className = className(name);
                inspect(className, typePool, visited, annotations, methodsByClass, loaded);
            }
        }
    }

    private static String className(String resourceName) {
        String name = resourceName.startsWith("BOOT-INF/classes/")
                ? resourceName.substring("BOOT-INF/classes/".length())
                : resourceName;
        return name.substring(0, name.length() - ".class".length()).replace('/', '.');
    }

    private static void inspect(String className,
                                TypePool typePool,
                                Set<String> visited,
                                List<ScannedAnnotation> annotations,
                                Map<String, Set<String>> methodsByClass,
                                int[] loaded) {
        if (className == null || className.isBlank()
                || className.equals("module-info") || className.endsWith(".package-info")
                || !candidate(className) || !visited.add(className)) {
            return;
        }
        loaded[0]++;
        try {
            // Parse the class file through ByteBuddy's type pool. Loading the class here would
            // define it before AgentBuilder is installed and prevent future weaving.
            TypeDescription type = typePool.describe(className).resolve();
            String classJson = annotationValue(type.getDeclaredAnnotations().ofType(Mock.class));
            for (MethodDescription method : type.getDeclaredMethods()) {
                if (method.isConstructor() || method.isTypeInitializer() || method.isSynthetic()
                        || method.isBridge() || method.isAbstract() || method.isNative()) {
                    continue;
                }
                String methodJson = annotationValue(
                        method.getDeclaredAnnotations().ofType(Mock.class));
                if (classJson == null && methodJson == null) {
                    continue;
                }
                String returnJson = methodJson != null && !methodJson.isBlank()
                        ? methodJson : classJson == null ? "" : classJson;
                List<String> paramTypes = new ArrayList<>();
                for (TypeDescription parameter : method.getParameters().asTypeList().asErasures()) {
                    paramTypes.add(parameter.getTypeName());
                }
                ScannedAnnotation annotation = new ScannedAnnotation(
                        type.getName(),
                        method.getName(),
                        signature(type.getName(), method.getName(), paramTypes),
                        List.copyOf(paramTypes),
                        method.getReturnType().asErasure().getTypeName(),
                        returnJson == null ? "" : returnJson);
                annotations.add(annotation);
                methodsByClass.computeIfAbsent(type.getName(), key -> new LinkedHashSet<>())
                        .add(method.getName());
            }
        } catch (Throwable t) {
            // A single unloadable optional class must not abort the startup scan.
            MockAgent.log("annotation scan could not inspect " + className + ": " + t);
        }
    }

    private static String annotationValue(AnnotationDescription.Loadable<Mock> annotation) {
        if (annotation == null) {
            return null;
        }
        try {
            return (String) annotation.getValue("value").resolve(String.class);
        } catch (Exception e) {
            return "";
        }
    }

    public static String signature(String className, String methodName, List<String> paramTypes) {
        return className + "#" + methodName + "(" + String.join(",", paramTypes) + ")";
    }

    private static boolean candidate(String className) {
        for (String prefix : SKIPPED_PREFIXES) {
            if (className.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    private static ClassLoader classLoader() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = ClassLoader.getSystemClassLoader();
        }
        if (loader == null) {
            loader = AnnotationScanner.class.getClassLoader();
        }
        // Add classpath entries that were not part of the original loader chain.
        if (loader instanceof URLClassLoader urlLoader) {
            return urlLoader;
        }
        try {
            List<URL> urls = new ArrayList<>();
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    urls.add(new File(entry).toURI().toURL());
                }
            }
            return new URLClassLoader(urls.toArray(URL[]::new), loader);
        } catch (Exception e) {
            return loader;
        }
    }
}
