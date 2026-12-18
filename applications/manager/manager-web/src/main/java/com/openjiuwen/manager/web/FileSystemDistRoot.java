/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Dist root on the file system: the Python behaviour of manager_server/manager_web.py
 * ({@code --dist}, default {@code _manager_web_dist()}).
 *
 * @since 2026-12-18
 */
public final class FileSystemDistRoot implements DistRoot {
    private final Path root;

    private FileSystemDistRoot(Path root) {
        this.root = root;
    }

    /**
     * Port of the dist check in {@code main()}:
     * {@code Path(args.dist).expanduser().resolve()} must be a directory.
     *
     * @param dist configured directory ({@code ~} is expanded)
     * @return the dist root
     * @throws IllegalStateException {@code dist directory not found: <path>} when it is missing
     */
    public static FileSystemDistRoot open(String dist) {
        String expanded = dist;
        if (dist.equals("~") || dist.startsWith("~/")) {
            expanded = System.getProperty("user.home") + dist.substring(1);
        }
        Path path = Path.of(expanded).toAbsolutePath().normalize();
        if (!Files.isDirectory(path)) {
            throw new IllegalStateException("dist directory not found: " + path);
        }
        try {
            return new FileSystemDistRoot(path.toRealPath());
        } catch (IOException exc) {
            throw new IllegalStateException("dist directory not found: " + path, exc);
        }
    }

    /**
     * Port of the candidate check in {@code spa_fallback}: the resolved path must stay inside the
     * root (compared by path components and after resolving symlinks, which is stricter than
     * Python's string-prefix check) and be a regular file.
     *
     * @param fullPath decoded request path without the leading {@code /}
     * @return the file, or empty
     */
    @Override
    public Optional<Resource> find(String fullPath) {
        if (fullPath.isEmpty()) {
            return Optional.empty();
        }
        Path candidate;
        try {
            candidate = root.resolve(fullPath).normalize();
        } catch (InvalidPathException exc) {
            // Not a valid file name on this platform (e.g. a NUL byte): treat as "no such file".
            return Optional.empty();
        }
        if (!candidate.startsWith(root) || !Files.isRegularFile(candidate)) {
            return Optional.empty();
        }
        try {
            if (!candidate.toRealPath().startsWith(root)) {
                return Optional.empty();
            }
        } catch (IOException exc) {
            return Optional.empty();
        }
        return Optional.of(new FileSystemResource(candidate));
    }

    @Override
    public Resource index() {
        return new FileSystemResource(root.resolve("index.html"));
    }

    @Override
    public String describe() {
        return root.toString();
    }
}
