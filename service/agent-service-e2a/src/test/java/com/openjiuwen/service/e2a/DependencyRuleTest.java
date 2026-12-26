/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Guards the dependency rule of the protocol layer (design D3, requirement R8): the source of this module never
 * imports agent-core. Types that need agent-core live in the agent adapter.
 *
 * @since 2026-12-18
 */
class DependencyRuleTest {

    /** Package prefixes this module must not depend on. */
    private static final Pattern FORBIDDEN = Pattern.compile(
            "^import\\s+(static\\s+)?com\\.openjiuwen\\.(agentcore|agent\\.core|harness|swarm)(\\.|;)");

    private static final Pattern IMPORT = Pattern.compile("^import\\s+(static\\s+)?([\\w.]+)");

    @Test
    @DisplayName("no source file of the protocol layer imports agent-core")
    void scan_mainSources_noAgentCoreImport() throws IOException {
        // Given
        Path sources = Path.of("src", "main", "java");
        List<String> violations = new ArrayList<>();

        // When
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (FORBIDDEN.matcher(line).find()) {
                        violations.add(file + ":" + (i + 1) + " " + line.strip());
                    }
                }
            }
        }

        // Then
        assertThat(violations).as("agent-core imports inside the protocol layer").isEmpty();
    }

    @Test
    @DisplayName("every imported type resolves to an allowed dependency")
    void scan_mainSources_onlyAllowedImports() throws IOException {
        // Given
        Path sources = Path.of("src", "main", "java");
        List<String> unknown = new ArrayList<>();

        // When
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    Matcher matcher = IMPORT.matcher(line);
                    if (!matcher.find()) {
                        continue;
                    }
                    String name = matcher.group(2);
                    if (!allowed(name)) {
                        unknown.add(file + " imports " + name);
                    }
                }
            }
        }

        // Then
        assertThat(unknown).as("imports outside the declared dependencies").isEmpty();
    }

    private static boolean allowed(String name) {
        return name.startsWith("java.")
                || name.startsWith("jakarta.")
                || name.startsWith("com.openjiuwen.service.e2a.")
                || name.startsWith("com.openjiuwen.service.spec.")
                || name.startsWith("com.fasterxml.jackson.")
                || name.startsWith("org.slf4j.")
                || name.startsWith("org.springframework.");
    }
}
