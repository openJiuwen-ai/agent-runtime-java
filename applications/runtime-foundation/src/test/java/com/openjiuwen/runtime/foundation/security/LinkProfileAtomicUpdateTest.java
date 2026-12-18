/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Port of foundation/tests/unit_tests/test_link_profile_atomic_update.py: Kubernetes AtomicWriter
 * semantics, not ordinary in-place JSON edits.
 *
 * @since 2026-12-18
 */
class LinkProfileAtomicUpdateTest {
    private static final Function<String, String> NO_ENV = LinkMtlsHelpers.env(Map.of());

    @TempDir
    Path tmp;

    private Path root;
    private Path original;

    private static void copyTree(Path source, Path target) throws IOException {
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(source)) {
            paths = walk.toList();
        }
        for (Path path : paths) {
            Path destination = target.resolve(source.relativize(path).toString());
            if (Files.isDirectory(path)) {
                Files.createDirectories(destination);
            } else {
                Files.copy(path, destination, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    private Path publish(int number, Map<String, Object> updates) throws IOException {
        Path generation = root.resolve("generation-" + number);
        copyTree(original, generation);
        Path path = generation.resolve("profile.json");
        Map<String, Object> data = new LinkedHashMap<>(PyCompat.asMap(PyCompat.loads(Files.readString(path))));
        data.putAll(updates);
        Files.writeString(path, PyJson.dumps(data, false), StandardCharsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING);
        Path pending = root.resolve("pending");
        Files.createSymbolicLink(pending, Paths.get(generation.getFileName().toString()));
        Files.move(pending, root.resolve("..data"), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        return generation;
    }

    @BeforeEach
    void mounted() throws IOException {
        Path bundle = tmp.resolve("bundle");
        LinkMtlsHelpers.provision(bundle, "atomic-test", Map.of());
        root = tmp.resolve("mount");
        Files.createDirectory(root);
        for (String name : List.of("profile.json", "ca.crt", "tls.crt", "tls.key")) {
            Files.createSymbolicLink(root.resolve(name), Paths.get("..data/" + name));
        }
        original = bundle.resolve("agentserver");
        publish(1, Map.of());
    }

    private LinkProfile load() {
        return LinkProfile.load(root.resolve("profile.json").toString(), null, NO_ENV);
    }

    @Test
    void current_atomicWriterRevocation_visibleToLoadedProfile() throws IOException {
        // Given
        LinkProfile profile = load();
        // When
        publish(2, Map.of("status", "revoked"));
        // Then
        assertThatThrownBy(profile::current).isInstanceOf(LinkProfileError.class).hasMessageContaining("not active");
    }

    @Test
    void current_trustOnlyUpdate_survivesCollectedOldGeneration() throws IOException {
        // Given
        LinkProfile profile = load();
        Map<String, Object> peers = new LinkedHashMap<>(PyCompat.asMap(profile.current().get("peers")));
        peers.put("gateway", List.of("a".repeat(64)));
        // When
        publish(2, Map.of("peers", peers));
        PyCompat.rmtree(root.resolve("generation-1"));
        // Then
        assertThat(PyCompat.eq(profile.current().get("peers"), peers)).isTrue();
        profile.sslContext();
        assertThat((String) profile.serverKwargs().get("ssl_certfile")).contains("generation-2");
    }

    @Test
    void current_tlsReplacement_requiresExplicitReload() throws IOException {
        // Given
        LinkProfile profile = load();
        Path second = publish(2, Map.of());
        // When the CA bytes change
        Files.write(second.resolve("ca.crt"), "\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        // Then
        assertThatThrownBy(profile::current).isInstanceOf(LinkProfileError.class)
                .hasMessageContaining("TLS material changed");
        assertThat(load().mtlsDeploymentId()).isEqualTo(profile.mtlsDeploymentId());
    }

    @Test
    void current_atomicEpochChange_doesNotGrantNewBinding() throws IOException {
        // Given
        LinkProfile profile = load();
        // When
        publish(2, Map.of("mtls_binding_epoch", 2));
        // Then
        assertThatThrownBy(profile::current).isInstanceOf(LinkProfileError.class)
                .hasMessageContaining("binding changed");
    }
}
