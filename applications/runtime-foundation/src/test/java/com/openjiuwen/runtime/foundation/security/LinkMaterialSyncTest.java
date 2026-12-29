/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link LinkMaterialSync} (no Python test exists; covers the documented generation swap)
 * and the Python-compatible JSON writer used for profiles and tokens.
 *
 * @since 2026-12-18
 */
class LinkMaterialSyncTest {
    @TempDir
    Path tmp;

    private Path source;

    private void publishSecret(String number, String content) throws IOException {
        Path generation = source.resolve("..gen-" + number);
        Files.createDirectories(generation);
        for (String name : LinkMaterialSync.FILES) {
            Files.writeString(generation.resolve(name), name + ":" + content, StandardCharsets.UTF_8);
        }
        Path pending = source.resolve("..pending");
        Files.createSymbolicLink(pending, Paths.get(generation.getFileName().toString()));
        Files.move(pending, source.resolve("..data"), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    void synchronize_newGeneration_swapsIdentityAndKeepsPrevious() throws IOException {
        // Given a mounted Secret
        // Real path: like Python, the previous generation is matched against the resolved link target.
        Path root = tmp.toRealPath();
        source = root.resolve("source");
        Files.createDirectories(source);
        Path destination = root.resolve("owned").resolve("private");
        publishSecret("1", "one");
        // When
        assertThat(LinkMaterialSync.synchronize(source, destination)).isTrue();
        assertThat(LinkMaterialSync.synchronize(source, destination)).isFalse();
        Path first = destination.resolve("identity").toRealPath();
        publishSecret("2", "two");
        assertThat(LinkMaterialSync.synchronize(source, destination)).isTrue();
        publishSecret("3", "three");
        assertThat(LinkMaterialSync.synchronize(source, destination)).isTrue();
        // Then the identity points to the newest generation and only one previous generation is kept
        assertThat(Files.readString(destination.resolve("identity").resolve("tls.key"))).isEqualTo("tls.key:three");
        assertThat(Files.exists(first)).isFalse();
        try (java.util.stream.Stream<Path> children = Files.list(destination)) {
            assertThat(children.filter(Files::isDirectory).filter(p -> !Files.isSymbolicLink(p)).count())
                    .isEqualTo(2);
        }
        // When invalidated
        LinkMaterialSync.invalidate(destination);
        // Then
        assertThat(Files.exists(destination.resolve("identity"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void helperCode_resource_isOriginalPythonScript() {
        assertThat(LinkMaterialSync.helperCode()).contains("def invalidate(destination):");
    }

    @Test
    void dumps_pythonDefaults_byteCompatible() {
        // Given
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("z", null);
        inner.put("y", true);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("b", List.of(1L, "\u00e9\u2028\u0001"));
        value.put("a", inner);
        Map<String, Object> token = new LinkedHashMap<>();
        token.put("iss", "gw");
        token.put("iat", 5L);
        token.put("pub", "x/+=");
        // Then (expected strings produced by CPython json.dumps)
        assertThat(PyJson.dumps(value, true))
                .isEqualTo("{\"a\": {\"y\": true, \"z\": null}, \"b\": [1, \"\\u00e9\\u2028\\u0001\"]}");
        assertThat(PyJson.dumps(token, true, ",", ":")).isEqualTo("{\"iat\":5,\"iss\":\"gw\",\"pub\":\"x/+=\"}");
    }
}
