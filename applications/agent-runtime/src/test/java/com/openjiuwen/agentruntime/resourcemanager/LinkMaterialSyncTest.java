/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.foundation.security.LinkMaterialSync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;

/**
 * Port of agent_runtime tests/resource_manager/test_link_material_sync.py.
 *
 * <p>Exercises the link-material helper as a non-root local process; no cluster needed. The Secret source is laid
 * out like the Kubernetes AtomicWriter: numbered generation directories and an atomically swapped {@code ..data}
 * symlink.
 */
class LinkMaterialSyncTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    /** Python {@code publish(root, sequence, status)}. */
    private static void publish(Path root, int sequence, String status) throws IOException {
        Path generation = root.resolve(String.valueOf(sequence));
        Files.createDirectory(generation);
        for (String name : LinkMaterialSync.FILES) {
            String content = "profile.json".equals(name)
                    ? MAPPER.writeValueAsString(Map.of("status", status))
                    : name;
            Files.writeString(generation.resolve(name), content, StandardCharsets.UTF_8);
        }
        Path pending = root.resolve("next");
        Files.createSymbolicLink(pending, Paths.get(String.valueOf(sequence)));
        Files.move(pending, root.resolve("..data"), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    private static Set<PosixFilePermission> mode(Path path) throws IOException {
        return Files.getPosixFilePermissions(path);
    }

    @Test
    void synchronize_privateAtomicCopyAndUpdates_followsGenerations() throws IOException {
        // Given: pytest's tmp_path is already resolved (macOS /var -> /private/var); Python compares the resolved
        // previous generation with the listed children, so the root must be a real path here too
        Path root = tmp.toRealPath();
        Path source = root.resolve("source");
        Path target = root.resolve("owned").resolve("private");
        Files.createDirectory(source);
        publish(source, 1, "active");

        // When / Then: the first round publishes, the second is a no-op
        assertThat(LinkMaterialSync.synchronize(source, target)).isTrue();
        assertThat(LinkMaterialSync.synchronize(source, target)).isFalse();
        assertThat(mode(target)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        Object currentUid = Files.getAttribute(root, "unix:uid");
        for (String name : LinkMaterialSync.FILES) {
            Path path = target.resolve("identity").resolve(name);
            assertThat(mode(path)).isEqualTo(PosixFilePermissions.fromString("r--------"));
            assertThat(Files.getAttribute(path, "unix:uid")).isEqualTo(currentUid);
        }
        Path original = target.resolve("identity").toRealPath();

        // When: a new generation (revoked) is published
        publish(source, 2, "revoked");
        // Then: swapped, and the previous generation is retained for in-flight readers
        assertThat(LinkMaterialSync.synchronize(source, target)).isTrue();
        String profile = Files.readString(target.resolve("identity").resolve("profile.json"), StandardCharsets.UTF_8);
        assertThat(MAPPER.readTree(profile).get("status").asText()).isEqualTo("revoked");
        assertThat(Files.exists(original, LinkOption.NOFOLLOW_LINKS)).isTrue();

        // When: a third generation is published
        publish(source, 3, "active-again");
        // Then: only the immediately previous generation is kept
        assertThat(LinkMaterialSync.synchronize(source, target)).isTrue();
        assertThat(Files.exists(original, LinkOption.NOFOLLOW_LINKS)).isFalse();

        // When: invalidated
        LinkMaterialSync.invalidate(target);
        // Then: the identity is gone and recovery retries the same generation
        assertThat(Files.exists(target.resolve("identity").resolve("profile.json"))).isFalse();
        assertThat(LinkMaterialSync.synchronize(source, target)).isTrue();
    }
}
