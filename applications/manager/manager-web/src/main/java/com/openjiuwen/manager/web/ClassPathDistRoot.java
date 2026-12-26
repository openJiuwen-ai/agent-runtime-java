/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.util.StringUtils;

import java.util.Optional;

/**
 * Dist root packaged on the class path ({@code static/} in the jar), filled by the
 * {@code frontend} Maven profile. Java-only addition; the Python server always reads a directory.
 *
 * @since 2026-12-18
 */
public final class ClassPathDistRoot implements DistRoot {
    /** Class-path folder the frontend profile copies {@code frontend/dist} into. */
    public static final String DEFAULT_LOCATION = "static/";

    private final String location;

    private final ClassLoader classLoader;

    /**
     * Creates a class-path dist root.
     *
     * @param location class-path folder ending with {@code /}
     * @param classLoader class loader to read from
     */
    public ClassPathDistRoot(String location, ClassLoader classLoader) {
        this.location = location;
        this.classLoader = classLoader;
    }

    /**
     * Returns whether a packaged UI exists at {@code location}.
     *
     * @param location class-path folder ending with {@code /}
     * @param classLoader class loader to read from
     * @return true when {@code location + "index.html"} exists
     */
    public static boolean isPresent(String location, ClassLoader classLoader) {
        return new ClassPathResource(location + "index.html", classLoader).exists();
    }

    @Override
    public Optional<Resource> find(String fullPath) {
        if (fullPath.isEmpty() || fullPath.endsWith("/") || fullPath.startsWith("/") || fullPath.indexOf('\\') >= 0
                || fullPath.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        String clean = StringUtils.cleanPath(fullPath);
        if (clean.equals("..") || clean.startsWith("../") || clean.contains("/../")) {
            return Optional.empty();
        }
        Resource resource = new ClassPathResource(location + clean, classLoader);
        if (!resource.exists() || !resource.isReadable()) {
            return Optional.empty();
        }
        return Optional.of(resource);
    }

    @Override
    public Resource index() {
        return new ClassPathResource(location + "index.html", classLoader);
    }

    @Override
    public String describe() {
        return "classpath:" + location;
    }
}
