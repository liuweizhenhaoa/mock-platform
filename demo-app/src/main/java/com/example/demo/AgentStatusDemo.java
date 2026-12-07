package com.example.demo;

/**
 * Long-running fixture used by verify-agent-status.sh. It loads the demo classes so the agent
 * can instrument them, then keeps the JVM alive long enough to observe heartbeats and offline
 * detection after the process is stopped.
 */
public final class AgentStatusDemo {

    private AgentStatusDemo() {
    }

    public static void main(String[] args) throws Exception {
        int seconds = resolveSeconds(args);
        System.out.println("[agent-status-demo] started pid=" + ProcessHandle.current().pid()
                + " keepalive=" + seconds + "s");
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        int iteration = 0;
        while (System.currentTimeMillis() < deadline) {
            UserService userService = new UserService();
            String user = userService.getUser("1").getName();
            String greeting = DemoUtils.greeting("agent");
            if (iteration % 10 == 0) {
                System.out.println("[agent-status-demo] tick=" + iteration
                        + " user=" + user + " greeting=" + greeting);
            }
            iteration++;
            Thread.sleep(1000L);
        }
        System.out.println("[agent-status-demo] exiting after " + iteration + " tick(s)");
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
