/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Small Python-semantics helpers shared by the security port (Java-only helper, no Python origin).
 *
 * <p>The Python code compares freshly parsed JSON with literals ({@code data.get("version") != 1}),
 * relies on dict/list value equality, Python truthiness and {@code Path.resolve()} (non-strict).
 * These helpers reproduce those semantics so the Java port accepts and rejects the same inputs.
 *
 * @since 2026-12-18
 */
final class PyCompat {
    /** Jackson mapper that parses JSON like Python {@code json.loads} (integers as Long/BigInteger). */
    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .enable(DeserializationFeature.USE_LONG_FOR_INTS)
            .build();

    private static final int MAX_SYMLINKS = 40;

    private PyCompat() {
    }

    /**
     * Parses JSON text into plain Java collections ({@code Map}, {@code List}, {@code Long}, ...).
     *
     * @param text JSON text
     * @return parsed value (may be {@code null} for the JSON literal {@code null})
     * @throws IOException when the text is not valid JSON
     */
    static Object loads(String text) throws IOException {
        return JSON.readValue(text, Object.class);
    }

    /**
     * Parses JSON bytes into plain Java collections.
     *
     * @param bytes JSON bytes
     * @return parsed value
     * @throws IOException when the bytes are not valid JSON
     */
    static Object loads(byte[] bytes) throws IOException {
        return JSON.readValue(bytes, Object.class);
    }

    /**
     * Returns whether the value is a Python {@code int} (not {@code bool}).
     *
     * @param value candidate
     * @return {@code true} for Integer, Long, Short, Byte and BigInteger
     */
    static boolean isInt(Object value) {
        return value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte || value instanceof BigInteger;
    }

    /**
     * Python {@code ==} for JSON-like values: numbers (and booleans) compare by value, maps by
     * key/value regardless of order, lists element-wise.
     *
     * @param left left operand
     * @param right right operand
     * @return Python equality result
     */
    static boolean eq(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (isNumeric(left) && isNumeric(right)) {
            return toDecimal(left).compareTo(toDecimal(right)) == 0;
        }
        if (left instanceof Map && right instanceof Map) {
            Map<?, ?> a = (Map<?, ?>) left;
            Map<?, ?> b = (Map<?, ?>) right;
            if (a.size() != b.size()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : a.entrySet()) {
                if (!b.containsKey(entry.getKey()) || !eq(entry.getValue(), b.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof List && right instanceof List) {
            List<?> a = (List<?>) left;
            List<?> b = (List<?>) right;
            if (a.size() != b.size()) {
                return false;
            }
            Iterator<?> ia = a.iterator();
            Iterator<?> ib = b.iterator();
            while (ia.hasNext()) {
                if (!eq(ia.next(), ib.next())) {
                    return false;
                }
            }
            return true;
        }
        return left.equals(right);
    }

    private static boolean isNumeric(Object value) {
        return value instanceof Number || value instanceof Boolean;
    }

    private static BigDecimal toDecimal(Object value) {
        if (value instanceof Boolean) {
            return ((Boolean) value) ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (value instanceof BigInteger) {
            return new BigDecimal((BigInteger) value);
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                // NaN/inf never equal an integer; a sentinel outside the integer domain is enough.
                return BigDecimal.valueOf(Long.MAX_VALUE).add(BigDecimal.valueOf(0.5));
            }
            return BigDecimal.valueOf(d);
        }
        return BigDecimal.valueOf(((Number) value).longValue());
    }

    /**
     * Python truthiness.
     *
     * @param value value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return toDecimal(value).signum() != 0;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code str.isspace()} for one character.
     *
     * @param c character
     * @return whether Python treats it as whitespace
     */
    static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || (c >= 0x1c && c <= 0x1f) || c == 0x85;
    }

    /**
     * Python {@code str.strip()} without arguments.
     *
     * @param value text
     * @return stripped text
     */
    static String strip(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isSpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    /**
     * Python {@code os.getenv(name, "").strip()} through an environment lookup.
     *
     * @param env environment lookup
     * @param name variable name
     * @return stripped value or empty string
     */
    static String env(java.util.function.Function<String, String> env, String name) {
        String value = env.apply(name);
        return value == null ? "" : strip(value);
    }

    /**
     * Python {@code Path.resolve()} (non-strict): follows symlinks of the existing prefix and
     * normalises the rest, never failing for missing components.
     *
     * @param path path to resolve (made absolute first)
     * @return resolved absolute path
     */
    static Path resolve(Path path) {
        Path absolute = path.toAbsolutePath();
        Path current = absolute.getRoot();
        List<String> pending = new ArrayList<>();
        for (Path part : absolute) {
            pending.add(part.toString());
        }
        int hops = 0;
        int index = 0;
        while (index < pending.size()) {
            String name = pending.get(index);
            index++;
            if (".".equals(name) || name.isEmpty()) {
                continue;
            }
            if ("..".equals(name)) {
                Path parent = current.getParent();
                current = parent == null ? current : parent;
                continue;
            }
            Path next = current.resolve(name);
            if (Files.isSymbolicLink(next) && hops < MAX_SYMLINKS) {
                hops++;
                Path target;
                try {
                    target = Files.readSymbolicLink(next);
                } catch (IOException exc) {
                    current = next;
                    continue;
                }
                List<String> rest = new ArrayList<>();
                for (Path part : target) {
                    rest.add(part.toString());
                }
                rest.addAll(pending.subList(index, pending.size()));
                pending = rest;
                index = 0;
                if (target.isAbsolute()) {
                    current = target.getRoot();
                }
                continue;
            }
            current = next;
        }
        return current;
    }

    /**
     * Python {@code Path.is_file()}.
     *
     * @param path path
     * @return whether the path (following links) is a regular file
     */
    static boolean isFile(Path path) {
        return Files.isRegularFile(path);
    }

    /**
     * Python {@code Path.is_symlink()}.
     *
     * @param path path
     * @return whether the path itself is a symbolic link
     */
    static boolean isSymlink(Path path) {
        return Files.isSymbolicLink(path);
    }

    /**
     * Python {@code Path.exists()} (follows symlinks).
     *
     * @param path path
     * @return whether the target exists
     */
    static boolean exists(Path path) {
        return Files.exists(path);
    }

    /**
     * Python {@code Path.is_dir()}.
     *
     * @param path path
     * @return whether the path is a directory (following links)
     */
    static boolean isDir(Path path) {
        return Files.isDirectory(path);
    }

    /**
     * Python {@code shutil.rmtree} that does not follow symbolic links.
     *
     * @param root directory to delete
     * @throws IOException on I/O failure
     */
    static void rmtree(Path root) throws IOException {
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            List<Path> children = new ArrayList<>();
            try (java.util.stream.Stream<Path> stream = Files.list(root)) {
                stream.forEach(children::add);
            }
            for (Path child : children) {
                rmtree(child);
            }
        }
        Files.deleteIfExists(root);
    }

    /**
     * Python {@code dict.get(key, default)} for maps of unknown value type.
     *
     * @param map map
     * @param key key
     * @param fallback default
     * @return value or fallback when the key is absent
     */
    static Object get(Map<?, ?> map, Object key, Object fallback) {
        return map.containsKey(key) ? map.get(key) : fallback;
    }

    /**
     * Raises the Python {@code KeyError}/{@code TypeError} equivalent for missing keys.
     *
     * @param container JSON container (must be a map)
     * @param key key
     * @return value
     */
    static Object item(Object container, String key) {
        if (!(container instanceof Map)) {
            throw new IllegalStateException("object is not subscriptable by key");
        }
        Map<?, ?> map = (Map<?, ?>) container;
        if (!map.containsKey(key)) {
            throw new java.util.NoSuchElementException("'" + key + "'");
        }
        return map.get(key);
    }

    /**
     * Casts a JSON value to a map or raises the Python {@code AttributeError}/{@code TypeError} analogue.
     *
     * @param value value
     * @return the value as a string-keyed map
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map)) {
            throw new IllegalStateException("expected a JSON object");
        }
        return (Map<String, Object>) value;
    }
}
