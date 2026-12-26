/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * Tests of {@link JiuwenclawImporter}: port of manager_server/infrastructure/jiuwenclaw_importer.py (repository
 * root resolution and module lookup).
 *
 * @since 2026-12-18
 */
class JiuwenclawImporterTest {
    private static Path repo(Path dir) throws IOException {
        Path pkg = Files.createDirectories(dir.resolve("jiuwenclaw"));
        Files.writeString(pkg.resolve("__init__.py"), "");
        Path sub = Files.createDirectories(pkg.resolve("infrastructure").resolve("log_masking"));
        Files.writeString(sub.resolve("__init__.py"), "");
        Files.writeString(sub.resolve("engine.py"), "");
        return dir.toRealPath();
    }

    @Test
    void resolveJiuwenclawRepoRoot_envKeysInOrder_firstValidRootWins(@TempDir Path dir) throws IOException {
        // Given: the first key points at a directory without the package, the second at a repository
        Path root = repo(Files.createDirectories(dir.resolve("repo")));
        MockEnvironment env = new MockEnvironment()
            .withProperty("JIUWENCLAW_REPO_ROOT", dir.resolve("empty").toString())
            .withProperty("CLAWMANAGER_PROVISION_REPO_ROOT", "  " + root + "  ");

        // When / Then
        assertThat(new JiuwenclawImporter(env).resolveJiuwenclawRepoRoot()).contains(root);
    }

    @Test
    void ensureJiuwenclawImportable_noRoot_throwsPythonImportErrorMessage() {
        // Given: no environment and the working directory is not a repository root
        JiuwenclawImporter importer = new JiuwenclawImporter(new MockEnvironment());
        org.junit.jupiter.api.Assumptions.assumeTrue(importer.resolveJiuwenclawRepoRoot().isEmpty());

        // When / Then
        assertThatThrownBy(importer::ensureJiuwenclawImportable)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("jiuwenclaw package not found; set JIUWENCLAW_REPO_ROOT or "
                + "CLAWMANAGER_PROVISION_REPO_ROOT, or add the repo root to PYTHONPATH");
    }

    @Test
    void ensureJiuwenclawImportable_explicitRootWithoutPackage_throws(@TempDir Path dir) {
        // Given / When / Then
        assertThatThrownBy(() -> new JiuwenclawImporter(new MockEnvironment()).ensureJiuwenclawImportable(dir))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("jiuwenclaw package not found under " + dir);
    }

    @Test
    void importJiuwenclawModule_moduleOrPackage_resolvesSourceFile(@TempDir Path dir) throws IOException {
        // Given
        Path root = repo(dir);
        JiuwenclawImporter importer =
            new JiuwenclawImporter(new MockEnvironment().withProperty("JIUWENCLAW_REPO_ROOT", root.toString()));

        // When / Then
        assertThat(importer.importJiuwenclawModule(".infrastructure.log_masking.engine"))
            .isEqualTo(root.resolve("jiuwenclaw/infrastructure/log_masking/engine.py"));
        assertThat(importer.importJiuwenclawModule("infrastructure.log_masking"))
            .isEqualTo(root.resolve("jiuwenclaw/infrastructure/log_masking/__init__.py"));
        assertThatThrownBy(() -> importer.importJiuwenclawModule("  "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("module_suffix is required");
        assertThatThrownBy(() -> importer.importJiuwenclawModule("missing.mod"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("No module named 'jiuwenclaw.missing.mod'");
    }
}
