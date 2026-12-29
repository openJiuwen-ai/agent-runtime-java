/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Port of the toolkit cases of tests/unit_tests/manager/test_deployment_env_builder.py
 * ({@code test_tool_available_openshift_branch}) plus the parsing contract of toolkit.py.
 *
 * <p>The Python test monkeypatches {@code shutil.which}; the Java toolkit resolves commands from the real
 * {@code PATH}, so the dependency-command branch is exercised only through the outcome that does not depend on
 * the host (missing token / disabled feature / missing tree).
 *
 * @since 2026-12-18
 */
class ToolkitTest {
    @TempDir
    Path tmp;

    private Toolkit toolkit(Settings settings, Path toolDir) {
        when(settings.deployToolDir()).thenReturn(toolDir.toString());
        return new Toolkit(settings);
    }

    @Test
    void checkToolAvailable_disabled_reportsSwitch() {
        // Given
        Settings settings = DeploymentTestSupport.settings();
        when(settings.deployEnabled()).thenReturn(false);

        // When
        Toolkit.ToolAvailability availability = toolkit(settings, tmp).checkToolAvailable();

        // Then
        assertThat(availability).isEqualTo(new Toolkit.ToolAvailability(false, "部署功能未启用（MANAGER_DEPLOY_ENABLED）"));
    }

    @Test
    void checkToolAvailable_missingDeployScript_reportsTree() {
        // Given
        Settings settings = DeploymentTestSupport.settings();

        // When
        Toolkit.ToolAvailability availability = toolkit(settings, tmp).checkToolAvailable();

        // Then
        assertThat(availability).isEqualTo(new Toolkit.ToolAvailability(false, "部署工具树不可用: " + tmp));
    }

    @Test
    void checkToolAvailable_openshiftBranch_requiresTokenFile() throws IOException {
        // Given: commands faked on PATH is not possible in-process, so only run when curl and yq exist
        Path toolDir = Files.createDirectories(tmp.resolve("tool"));
        Files.writeString(toolDir.resolve("deploy.sh"), "#!/bin/sh\n", StandardCharsets.UTF_8);
        Path tokenFile = tmp.resolve("token");
        Files.writeString(tokenFile, "sha256~abc", StandardCharsets.UTF_8);
        Settings settings = DeploymentTestSupport.settings();
        when(settings.deployClusterType()).thenReturn(" OpenShift ");
        Toolkit toolkit = toolkit(settings, toolDir);
        boolean commandsPresent = Toolkit.which("curl").isPresent() && Toolkit.which("yq").isPresent();

        // When
        when(settings.deployToken()).thenReturn(tmp.resolve("missing").toString());
        Toolkit.ToolAvailability missing = toolkit.checkToolAvailable();
        when(settings.deployToken()).thenReturn("");
        Toolkit.ToolAvailability unset = toolkit.checkToolAvailable();
        when(settings.deployToken()).thenReturn(tokenFile.toString());
        Toolkit.ToolAvailability ok = toolkit.checkToolAvailable();

        // Then
        assertThat(missing.available()).isFalse();
        assertThat(unset.available()).isFalse();
        if (commandsPresent) {
            assertThat(missing.reason()).contains("token");
            assertThat(unset.reason()).isEqualTo("部署凭证 token 文件不存在: （未配置 MANAGER_DEPLOY_TOKEN）");
            assertThat(ok).isEqualTo(new Toolkit.ToolAvailability(true, ""));
        } else {
            assertThat(missing.reason()).startsWith("缺少依赖命令: ");
            assertThat(ok.available()).isFalse();
        }
    }

    @Test
    void readToolVersion_presentOrMissing_matchesPython() throws IOException {
        // Given
        Settings settings = DeploymentTestSupport.settings();
        Toolkit toolkit = toolkit(settings, tmp);

        // When / Then
        assertThat(toolkit.readToolVersion()).isEqualTo("unknown");
        Files.writeString(tmp.resolve("TOOL_VERSION"), "  \n", StandardCharsets.UTF_8);
        assertThat(toolkit.readToolVersion()).isEqualTo("unknown");
        Files.writeString(tmp.resolve("TOOL_VERSION"), " 0.0.16y\n", StandardCharsets.UTF_8);
        assertThat(toolkit.readToolVersion()).isEqualTo("0.0.16y");
    }

    @Test
    void parseEnvCustom_quotesAndComments_parsedLikePython() throws IOException {
        // Given
        Files.writeString(tmp.resolve(".env.custom"), String.join("\n",
            "# comment",
            "GATEWAY_IMAGE=\"swr.example/gw:1\"  # trailing",
            "DB_TYPE='mysql'",
            "  SPACED = value  ",
            "1BAD=x",
            "NOEQ",
            "EMPTY=",
            ""), StandardCharsets.UTF_8);
        Toolkit toolkit = toolkit(DeploymentTestSupport.settings(), tmp);

        // When
        Map<String, String> parsed = toolkit.parseEnvCustom();

        // Then
        assertThat(parsed).containsExactly(
            Map.entry("GATEWAY_IMAGE", "swr.example/gw:1"),
            Map.entry("DB_TYPE", "mysql"),
            Map.entry("SPACED", "value"),
            Map.entry("EMPTY", ""));
        assertThat(toolkit.parseEnvExample()).isEmpty();
    }

    @Test
    void parseToolDefaults_declareBlock_extractsQuotedDefaults() throws IOException {
        // Given
        Files.writeString(tmp.resolve("global_vars.sh"), String.join("\n",
            "declare -A DEPLOY_VARS=(",
            "    [\"MARIADB_IMAGE\"]=\"mariadb:11.8\"",
            "    [\"DB_PORT\"]=\"3306\"",
            "    [\"lower\"]=\"skip\"",
            "    [\"UNQUOTED\"]=skip",
            ")",
            ""), StandardCharsets.UTF_8);
        Toolkit toolkit = toolkit(DeploymentTestSupport.settings(), tmp);

        // When / Then
        assertThat(toolkit.parseToolDefaults()).isEqualTo(Map.of("MARIADB_IMAGE", "mariadb:11.8", "DB_PORT", "3306"));
    }

    @Test
    void resolveToolDir_configured_wins() {
        // Given
        Settings settings = DeploymentTestSupport.settings();
        when(settings.deployToolDir()).thenReturn("  " + tmp + "  ");

        // When / Then
        assertThat(new Toolkit(settings).resolveToolDir()).isEqualTo(tmp);
    }
}
