/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Literal IP address parsing and formatting with Python {@code ipaddress} semantics (Java-only helper).
 *
 * <p>Never performs DNS lookups. IPv4 rejects leading zeros like CPython 3.9.5+; IPv6 accepts
 * {@code ::} compression, an embedded IPv4 tail and an optional {@code %scope}. Formatting uses
 * the compressed form of {@code str(IPv6Address)}.
 *
 * @since 2026-12-18
 */
final class IpAddressText {
    private static final int IPV4_OCTETS = 4;
    private static final int IPV6_HEXTETS = 8;

    private IpAddressText() {
    }

    /**
     * Python {@code ipaddress.ip_address(text)} returning the packed address.
     *
     * @param text candidate literal
     * @return 4 or 16 bytes, or empty if the text is not an IP literal
     */
    static Optional<byte[]> parse(String text) {
        Optional<byte[]> v4 = parseIpv4(text);
        if (v4.isPresent()) {
            return v4;
        }
        return parseIpv6(text);
    }

    /**
     * Python {@code IPv4Address(text)}.
     *
     * @param text candidate
     * @return packed address or empty
     */
    static Optional<byte[]> parseIpv4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != IPV4_OCTETS) {
            return Optional.empty();
        }
        byte[] out = new byte[IPV4_OCTETS];
        for (int i = 0; i < IPV4_OCTETS; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || !allDigits(part)) {
                return Optional.empty();
            }
            if (part.length() > 1 && part.charAt(0) == '0') {
                return Optional.empty();
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return Optional.empty();
            }
            out[i] = (byte) value;
        }
        return Optional.of(out);
    }

    /**
     * Python {@code IPv6Address(text)} (scope id accepted and ignored in the packed form).
     *
     * @param text candidate
     * @return packed 16 bytes or empty
     */
    static Optional<byte[]> parseIpv6(String text) {
        String address = text;
        int percent = text.indexOf('%');
        if (percent >= 0) {
            String scope = text.substring(percent + 1);
            if (scope.isEmpty() || scope.indexOf('%') >= 0) {
                return Optional.empty();
            }
            address = text.substring(0, percent);
        }
        List<String> parts = new ArrayList<>(List.of(address.split(":", -1)));
        if (parts.size() < 3) {
            return Optional.empty();
        }
        String last = parts.get(parts.size() - 1);
        if (last.indexOf('.') >= 0) {
            Optional<byte[]> tail = parseIpv4(last);
            if (tail.isEmpty()) {
                return Optional.empty();
            }
            byte[] v4 = tail.get();
            parts.remove(parts.size() - 1);
            parts.add(Integer.toHexString(((v4[0] & 0xff) << 8) | (v4[1] & 0xff)));
            parts.add(Integer.toHexString(((v4[2] & 0xff) << 8) | (v4[3] & 0xff)));
        }
        if (parts.size() > IPV6_HEXTETS + 1) {
            return Optional.empty();
        }
        int skipIndex = -1;
        for (int i = 1; i < parts.size() - 1; i++) {
            if (parts.get(i).isEmpty()) {
                if (skipIndex >= 0) {
                    return Optional.empty();
                }
                skipIndex = i;
            }
        }
        int partsHi;
        int partsLo;
        int partsSkipped;
        if (skipIndex >= 0) {
            partsHi = skipIndex;
            partsLo = parts.size() - skipIndex - 1;
            if (parts.get(0).isEmpty()) {
                partsHi--;
                if (partsHi != 0) {
                    return Optional.empty();
                }
            }
            if (parts.get(parts.size() - 1).isEmpty()) {
                partsLo--;
                if (partsLo != 0) {
                    return Optional.empty();
                }
            }
            partsSkipped = IPV6_HEXTETS - (partsHi + partsLo);
            if (partsSkipped < 1) {
                return Optional.empty();
            }
        } else {
            if (parts.size() != IPV6_HEXTETS || parts.get(0).isEmpty() || parts.get(parts.size() - 1).isEmpty()) {
                return Optional.empty();
            }
            partsHi = parts.size();
            partsLo = 0;
            partsSkipped = 0;
        }
        int[] hextets = new int[IPV6_HEXTETS];
        int position = 0;
        for (int i = 0; i < partsHi; i++) {
            Optional<Integer> value = hextet(parts.get(i));
            if (value.isEmpty()) {
                return Optional.empty();
            }
            hextets[position++] = value.get();
        }
        position += partsSkipped;
        for (int i = parts.size() - partsLo; i < parts.size(); i++) {
            Optional<Integer> value = hextet(parts.get(i));
            if (value.isEmpty()) {
                return Optional.empty();
            }
            hextets[position++] = value.get();
        }
        byte[] out = new byte[16];
        for (int i = 0; i < IPV6_HEXTETS; i++) {
            out[2 * i] = (byte) (hextets[i] >> 8);
            out[2 * i + 1] = (byte) hextets[i];
        }
        return Optional.of(out);
    }

    private static Optional<Integer> hextet(String text) {
        if (text.isEmpty() || text.length() > 4) {
            return Optional.empty();
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.digit(text.charAt(i), 16) < 0 || text.charAt(i) > 0x7f) {
                return Optional.empty();
            }
        }
        return Optional.of(Integer.parseInt(text, 16));
    }

    private static boolean allDigits(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * Python {@code str(ip_address(packed))}.
     *
     * @param packed 4 or 16 bytes
     * @return textual form
     */
    static String format(byte[] packed) {
        if (packed.length == IPV4_OCTETS) {
            return (packed[0] & 0xff) + "." + (packed[1] & 0xff) + "." + (packed[2] & 0xff) + "."
                    + (packed[3] & 0xff);
        }
        if (packed.length != 16) {
            throw new IllegalArgumentException("packed IP address must be 4 or 16 bytes");
        }
        List<String> hextets = new ArrayList<>();
        for (int i = 0; i < IPV6_HEXTETS; i++) {
            int value = ((packed[2 * i] & 0xff) << 8) | (packed[2 * i + 1] & 0xff);
            hextets.add(Integer.toHexString(value).toLowerCase(Locale.ROOT));
        }
        int bestStart = -1;
        int bestLen = 0;
        int start = -1;
        int len = 0;
        for (int i = 0; i < hextets.size(); i++) {
            if ("0".equals(hextets.get(i))) {
                len++;
                if (start == -1) {
                    start = i;
                }
                if (len > bestLen) {
                    bestLen = len;
                    bestStart = start;
                }
            } else {
                len = 0;
                start = -1;
            }
        }
        if (bestLen > 1) {
            int bestEnd = bestStart + bestLen;
            List<String> compressed = new ArrayList<>(hextets.subList(0, bestStart));
            compressed.add("");
            compressed.addAll(hextets.subList(bestEnd, hextets.size()));
            if (bestEnd == hextets.size()) {
                compressed.add("");
            }
            if (bestStart == 0) {
                compressed.add(0, "");
            }
            hextets = compressed;
        }
        return String.join(":", hextets);
    }
}
