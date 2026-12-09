package com.example.mockplatform.service;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Source-IP condition matcher. Accepts a single literal IP, CIDR blocks and comma/space separated
 * combinations. Hostnames are rejected on purpose: conditions must be deterministic and must
 * never trigger DNS lookups. IPv4 and IPv6 are supported, including IPv4-mapped IPv6 peers.
 */
public final class IpMatcher {

    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
                    + "(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern SEPARATORS = Pattern.compile("[,\\s;]+");

    private IpMatcher() {
    }

    /**
     * Validates and canonicalizes a condition. Blank means "any address" and stays null.
     *
     * @throws IllegalArgumentException when any token is not a literal IP/CIDR
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<String> canonical = new ArrayList<>();
        for (String token : SEPARATORS.split(raw.trim())) {
            if (token.isBlank()) {
                continue;
            }
            canonical.add(canonicalToken(token));
        }
        return canonical.isEmpty() ? null : String.join(",", canonical);
    }

    /** Empty condition matches everything; otherwise the peer must match at least one token. */
    public static boolean matches(String spec, String remoteAddress) {
        if (spec == null || spec.isBlank()) {
            return true;
        }
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return false;
        }
        InetAddress actual = parseLiteral(remoteAddress);
        if (actual == null) {
            return false;
        }
        for (String token : SEPARATORS.split(spec.trim())) {
            if (!token.isBlank() && matchesToken(token, actual)) {
                return true;
            }
        }
        return false;
    }

    private static String canonicalToken(String token) {
        String[] parts = token.split("/", -1);
        if (parts.length > 2 || parts[0].isBlank()) {
            throw new IllegalArgumentException("Invalid IP or CIDR: " + token);
        }
        InetAddress address = parseLiteral(parts[0].trim());
        if (address == null) {
            throw new IllegalArgumentException("Invalid IP or CIDR: " + token);
        }
        int bits = address.getAddress().length * 8;
        if (parts.length == 1) {
            return address.getHostAddress();
        }
        int prefix;
        try {
            prefix = Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid CIDR prefix: " + token);
        }
        if (prefix < 0 || prefix > bits) {
            throw new IllegalArgumentException("CIDR prefix must be 0.." + bits + ": " + token);
        }
        return mask(address, prefix).getHostAddress() + "/" + prefix;
    }

    private static boolean matchesToken(String token, InetAddress actual) {
        String[] parts = token.split("/", -1);
        if (parts.length > 2) {
            return false;
        }
        InetAddress expected = parseLiteral(parts[0].trim());
        if (expected == null) {
            return false;
        }
        byte[] actualBytes = bytes(actual);
        byte[] expectedBytes = bytes(expected);
        if (parts.length == 1) {
            return java.util.Arrays.equals(actualBytes, expectedBytes);
        }
        int prefix;
        try {
            prefix = Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            return false;
        }
        int bits = expectedBytes.length * 8;
        if (prefix < 0 || prefix > bits || actualBytes.length != expectedBytes.length) {
            return false;
        }
        int fullBytes = prefix / 8;
        int remainingBits = prefix % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (actualBytes[i] != expectedBytes[i]) {
                return false;
            }
        }
        if (remainingBits == 0) {
            return true;
        }
        int mask = 0xFF << (8 - remainingBits);
        return (actualBytes[fullBytes] & mask) == (expectedBytes[fullBytes] & mask);
    }

    private static InetAddress mask(InetAddress address, int prefix) {
        byte[] bytes = bytes(address);
        byte[] masked = new byte[bytes.length];
        int fullBytes = prefix / 8;
        int remainingBits = prefix % 8;
        System.arraycopy(bytes, 0, masked, 0, fullBytes);
        if (remainingBits > 0) {
            int mask = 0xFF << (8 - remainingBits);
            masked[fullBytes] = (byte) (bytes[fullBytes] & mask);
        }
        try {
            return InetAddress.getByAddress(masked);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Invalid address: " + address, e);
        }
    }

    /** Normalizes IPv4-mapped IPv6 so 127.0.0.1 and ::ffff:127.0.0.1 compare equal. */
    private static byte[] bytes(InetAddress address) {
        byte[] raw = address.getAddress();
        if (raw.length == 16) {
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF) {
                return new byte[]{raw[12], raw[13], raw[14], raw[15]};
            }
        }
        return raw;
    }

    /** Literal-only parsing: no hostname/DNS fallback. */
    private static InetAddress parseLiteral(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String candidate = value.trim();
        boolean ipv4 = IPV4.matcher(candidate).matches();
        boolean ipv6 = candidate.indexOf(':') >= 0 && candidate.matches("[0-9a-fA-F:.%]+");
        if (!ipv4 && !ipv6) {
            return null;
        }
        try {
            return InetAddress.getByName(candidate);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
