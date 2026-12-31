/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server;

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
 * Guards the dependency rule of the instance (requirement R7, invariant I7, acceptance item A17): the source of
 * this module never imports agent-core. The agent of a request is built through the harness entry points of the
 * adapter, which is the only place allowed to name an agent-core type.
 *
 * @since 2026-12-19
 */
class DependencyRuleTest {
    private static final Pattern IMPORT = Pattern.compile("^import\\s+(static\\s+)?([\\w.]+)");

    /** The one adapter package the instance may use: the assembly entry points of the harness. */
    private static final String HARNESS_ENTRY = "com.openjiuwen.service.adapters.agentcore.harness.";

    @Test
    @DisplayName("no source file of the instance imports agent-core")
    void scan_mainSources_noAgentCoreImport() throws IOException {
        List<String> violations = new ArrayList<>();

        for (Line line : imports()) {
            if (isAgentCore(line.type)) {
                violations.add(line.where());
            }
        }

        assertThat(violations).as("agent-core imports inside the instance").isEmpty();
    }

    @Test
    @DisplayName("the instance reaches the adapter only through its harness entry points")
    void scan_mainSources_onlyHarnessEntryPointsOfTheAdapter() throws IOException {
        List<String> violations = new ArrayList<>();

        for (Line line : imports()) {
            String type = line.type;
            if (type.startsWith("com.openjiuwen.service.adapters.agentcore.") && !type.startsWith(HARNESS_ENTRY)) {
                violations.add(line.where());
            }
        }

        assertThat(violations).as("adapter imports outside the harness entry points").isEmpty();
    }

    @Test
    @DisplayName("every imported type resolves to a declared dependency")
    void scan_mainSources_onlyDeclaredDependencies() throws IOException {
        List<String> unknown = new ArrayList<>();

        for (Line line : imports()) {
            if (!isDeclared(line.type)) {
                unknown.add(line.where());
            }
        }

        assertThat(unknown).as("imports outside the declared dependencies").isEmpty();
    }

    /**
     * True for every package agent-core owns. The list is by name rather than by one prefix because agent-core
     * spreads its modules over several top-level packages.
     *
     * @param type the fully qualified name of the type to check
     * @return whether the type belongs to a package agent-core owns
     */
    private static boolean isAgentCore(String type) {
        return Stream.of("com.openjiuwen.core.", "com.openjiuwen.harness.", "com.openjiuwen.deepagents.",
                        "com.openjiuwen.memory.", "com.openjiuwen.agentevolving.", "com.openjiuwen.agentteams.",
                        "com.openjiuwen.auto_harness.", "com.openjiuwen.dev_tools.", "com.openjiuwen.extensions.",
                        "com.openjiuwen.retrieval.")
                .anyMatch(type::startsWith);
    }

    private static boolean isDeclared(String type) {
        return type.startsWith("java.")
                // Part of the JDK; the MCP credential store encrypts with it.
                || type.startsWith("javax.crypto.")
                // Part of the JDK; an uploaded Word document is read with it.
                || type.startsWith("javax.xml.stream.")
                || type.startsWith("com.openjiuwen.service.server.")
                || type.startsWith("com.openjiuwen.service.spec.")
                || type.startsWith("com.openjiuwen.service.e2a.")
                || type.startsWith("com.openjiuwen.runtime.")
                || type.startsWith("com.openjiuwen.service.heartbeat.")
                || type.startsWith("com.openjiuwen.service.adapters.common.")
                || type.startsWith(HARNESS_ENTRY)
                || type.startsWith("com.fasterxml.jackson.")
                // Transitive dependency of jackson-dataformat-yaml; used only to locate the lines to edit in
                // config.yaml, never to write it back (design section 5.11, open item O8).
                || type.startsWith("org.yaml.snakeyaml.")
                || type.startsWith("org.slf4j.")
                || type.startsWith("org.springframework.")
                // The link mTLS filter reads the authenticated client certificate (design D9), and the
                // logging applier applies the gateway's level to the logback root logger.
                || type.startsWith("jakarta.servlet.")
                || type.startsWith("ch.qos.logback.");
    }

    private static List<Line> imports() throws IOException {
        Path sources = Path.of("src", "main", "java");
        List<Line> lines = new ArrayList<>();
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                List<String> content = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < content.size(); i++) {
                    Matcher matcher = IMPORT.matcher(content.get(i));
                    if (matcher.find()) {
                        lines.add(new Line(matcher.group(2), file + ":" + (i + 1)));
                    }
                }
            }
        }
        return lines;
    }

    private record Line(String type, String where) {
    }
}
