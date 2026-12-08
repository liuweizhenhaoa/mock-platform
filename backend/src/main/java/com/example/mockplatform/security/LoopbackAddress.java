package com.example.mockplatform.security;

/**
 * Shared loopback detection for server bind addresses, HTTP Host headers and client addresses.
 * Only loopback values are accepted; everything else must go through authentication.
 */
public final class LoopbackAddress {

    private LoopbackAddress() {
    }

    public static boolean isBindAddress(String address) {
        if (address == null || address.isBlank()) {
            return true;
        }
        String normalized = address.trim().toLowerCase();
        return "127.0.0.1".equals(normalized)
                || "localhost".equals(normalized)
                || "::1".equals(normalized)
                || "[::1]".equals(normalized)
                || "0:0:0:0:0:0:0:1".equals(normalized);
    }

    /**
     * Accepts a servlet remote address such as "127.0.0.1", "127.0.0.2" or "0:0:0:0:0:0:0:1".
     * Used to decide whether a tokenless agent request really originates from this machine.
     */
    public static boolean isRemoteAddress(String remoteAddress) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return false;
        }
        String value = remoteAddress.trim().toLowerCase();
        if ("localhost".equals(value) || "::1".equals(value)
                || "0:0:0:0:0:0:0:1".equals(value)
                || value.startsWith("127.") || value.startsWith("::ffff:127.")) {
            return true;
        }
        try {
            return java.net.InetAddress.getByName(value).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Accepts an HTTP Host header such as "localhost", "127.0.0.1:8091",
     * "[::1]:8091" or "[::1]". Returns false for missing or hostname-style
     * values that are not loopback.
     */
    public static boolean isHostHeader(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return false;
        }
        String value = hostHeader.trim().toLowerCase();
        String host;
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            if (end < 0) {
                return false;
            }
            host = value.substring(0, end + 1);
        } else {
            int firstColon = value.indexOf(':');
            int lastColon = value.lastIndexOf(':');
            if (firstColon >= 0 && firstColon == lastColon) {
                host = value.substring(0, firstColon);
            } else {
                // Bare IPv6 literal (no port) or an invalid multi-colon value.
                host = value;
            }
        }
        return "localhost".equals(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host);
    }
}
