package com.example.demo;

import java.util.Locale;

/**
 * Long-running fixture for verify-annotation-mock.sh. It repeatedly calls annotated methods so
 * the script can observe pass-through before enabling drafts and mock hits afterwards.
 */
public final class AnnotatedMockDemo {

    private AnnotatedMockDemo() {
    }

    public static void main(String[] args) throws Exception {
        int seconds = resolveSeconds(args);
        AnnotatedDemoService service = new AnnotatedDemoService();
        AnnotatedClassLevelService classLevelService = new AnnotatedClassLevelService();
        System.out.println("[annotated-demo] started pid=" + ProcessHandle.current().pid()
                + " keepalive=" + seconds + "s");
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        int iteration = 0;
        while (System.currentTimeMillis() < deadline) {
            User user = service.annotatedUser("A1");
            User preconfigured = service.preconfiguredUser("P1");
            boolean flag = service.annotatedFlag();
            String overloadedString = service.overloaded("x");
            String overloadedInt = service.overloaded(3);
            String classGreeting = classLevelService.classLevelGreeting("agent");
            int classNumber = classLevelService.classLevelNumber();
            System.out.println(String.format(Locale.ROOT,
                    "[annotated-demo] tick=%d user=%s preconfigured=%s flag=%s "
                            + "overloadedString=%s overloadedInt=%s classGreeting=%s classNumber=%d",
                    iteration, user.getName(), preconfigured.getName(), flag,
                    overloadedString, overloadedInt, classGreeting, classNumber));
            iteration++;
            Thread.sleep(1000L);
        }
        System.out.println("[annotated-demo] exiting after " + iteration + " tick(s)");
    }

    private static int resolveSeconds(String[] args) {
        String raw = args != null && args.length > 0
                ? args[0] : System.getenv().getOrDefault("MOCK_DEMO_KEEPALIVE_SECONDS", "120");
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 120;
        }
    }
}
