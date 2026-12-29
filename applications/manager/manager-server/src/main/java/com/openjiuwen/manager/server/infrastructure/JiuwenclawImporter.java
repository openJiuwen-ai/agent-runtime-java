/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Port of manager_server/infrastructure/jiuwenclaw_importer.py.
 *
 * <p>Python registers the main-repo {@code jiuwenclaw} package in {@code sys.modules} (without touching
 * {@code sys.path}) when it is not pip-installed. The JVM cannot import Python modules, so this port keeps the
 * repository-root resolution and the existence checks, and "importing" a module resolves the module's source
 * file path. Python {@code ImportError} maps to {@link IllegalStateException} with the same message.
 *
 * @since 2026-12-18
 */
@Component
public class JiuwenclawImporter {
    /** Environment variables naming the repository root, in priority order. */
    public static final List<String> REPO_ROOT_ENV_KEYS = List.of(
            "JIUWENCLAW_REPO_ROOT",
            "CLAWMANAGER_PROVISION_REPO_ROOT");

    private static final String PACKAGE = "jiuwenclaw";

    private static final String INIT_PY = "__init__.py";

    private final Environment environment;

    /**
     * Creates the bean.
     *
     * @param environment Spring environment (Python {@code os.getenv})
     */
    public JiuwenclawImporter(Environment environment) {
        this.environment = environment;
    }

    private static boolean isJiuwenclawRepoRoot(Path path) {
        return Files.isRegularFile(path.resolve(PACKAGE).resolve(INIT_PY));
    }

    private static Path resolve(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException ex) {
            // Python Path.resolve() is non-strict: a missing path resolves to its absolute form.
            return absolute;
        }
    }

    private static Path expandUser(String raw) {
        if (raw.equals("~") || raw.startsWith("~/")) {
            return Path.of(System.getProperty("user.home") + raw.substring(1));
        }
        return Path.of(raw);
    }

    /**
     * Resolves the repository root that contains the {@code jiuwenclaw/} package.
     *
     * <p>Python additionally tries the repository that contains its own source file; a packaged JVM application
     * has no such location, so the working directory is tried instead.
     *
     * @return the repository root, empty when not found
     */
    public Optional<Path> resolveJiuwenclawRepoRoot() {
        for (String key : REPO_ROOT_ENV_KEYS) {
            String raw = environment.getProperty(key, "").strip();
            if (raw.isEmpty()) {
                continue;
            }
            Path root = resolve(expandUser(raw));
            if (isJiuwenclawRepoRoot(root)) {
                return Optional.of(root);
            }
        }
        Path candidate = resolve(Path.of(""));
        if (isJiuwenclawRepoRoot(candidate)) {
            return Optional.of(candidate);
        }
        return Optional.empty();
    }

    /**
     * Registers {@code {root}/jiuwenclaw} as an importable package (Python appends to {@code __path__}).
     */
    private static void registerJiuwenclawFromRoot(Path root) {
        Path initPy = root.resolve(PACKAGE).resolve(INIT_PY);
        if (!Files.isRegularFile(initPy)) {
            throw new IllegalStateException("jiuwenclaw package not found under " + root);
        }
    }

    /**
     * Makes sure {@code import jiuwenclaw...} can be served; returns the repository root.
     *
     * @return the repository root
     * @throws IllegalStateException when the package cannot be found
     */
    public Path ensureJiuwenclawImportable() {
        return ensureJiuwenclawImportable(null);
    }

    /**
     * Makes sure {@code import jiuwenclaw...} can be served; returns the repository root.
     *
     * @param repoRoot explicit repository root, or {@code null} to resolve it
     * @return the repository root
     * @throws IllegalStateException when the package cannot be found
     */
    public Path ensureJiuwenclawImportable(Path repoRoot) {
        Optional<Path> root = repoRoot != null ? Optional.of(repoRoot) : resolveJiuwenclawRepoRoot();
        if (root.isEmpty()) {
            throw new IllegalStateException("jiuwenclaw package not found; set JIUWENCLAW_REPO_ROOT or "
                    + "CLAWMANAGER_PROVISION_REPO_ROOT, or add the repo root to PYTHONPATH");
        }
        registerJiuwenclawFromRoot(root.get());
        return resolve(root.get());
    }

    /**
     * "Imports" a main-repo submodule; {@code moduleSuffix} is the dotted path relative to {@code jiuwenclaw}
     * (for example {@code infrastructure.log_masking.engine}). Returns the module's source file.
     *
     * @param moduleSuffix dotted module path relative to {@code jiuwenclaw}
     * @return the module source file ({@code x.py} or {@code x/__init__.py})
     * @throws IllegalArgumentException when {@code moduleSuffix} is empty
     * @throws IllegalStateException when the package or module cannot be found
     */
    public Path importJiuwenclawModule(String moduleSuffix) {
        String suffix = moduleSuffix == null ? "" : moduleSuffix.strip();
        int start = 0;
        while (start < suffix.length() && suffix.charAt(start) == '.') {
            start++;
        }
        suffix = suffix.substring(start);
        if (suffix.isEmpty()) {
            throw new IllegalArgumentException("module_suffix is required");
        }
        Path root = ensureJiuwenclawImportable();
        Path base = root.resolve(PACKAGE);
        for (String part : suffix.split("\\.", -1)) {
            base = base.resolve(part);
        }
        Path module = base.resolveSibling(base.getFileName() + ".py");
        if (Files.isRegularFile(module)) {
            return module;
        }
        Path pkg = base.resolve(INIT_PY);
        if (Files.isRegularFile(pkg)) {
            return pkg;
        }
        throw new IllegalStateException("No module named '" + PACKAGE + "." + suffix + "'");
    }
}
