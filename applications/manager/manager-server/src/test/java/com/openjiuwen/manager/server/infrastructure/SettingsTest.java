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
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests of {@link Settings}: the environment variable names and defaults of
 * manager_server/infrastructure/config.py and the pydantic-settings parsing rules it relies on.
 *
 * @since 2026-12-18
 */
class SettingsTest {
    @Test
    void of_emptyEnvironment_usesPythonDefaults() {
        // Given / When
        Settings settings = Settings.of(Map.of());

        // Then
        assertThat(settings.restHost()).isEqualTo("0.0.0.0");
        assertThat(settings.restPort()).isEqualTo(8765);
        assertThat(settings.host()).isEqualTo("0.0.0.0");
        assertThat(settings.port()).isEqualTo(8765);
        assertThat(settings.dbType()).isEqualTo("sqlite");
        assertThat(settings.sqlitePath()).isEqualTo("manager.db");
        assertThat(settings.dbHost()).isEqualTo("127.0.0.1");
        assertThat(settings.dbPort()).isEqualTo(3306);
        assertThat(settings.dbUser()).isEqualTo("root");
        assertThat(settings.dbPassword()).isEqualTo("root");
        assertThat(settings.dbName()).isEqualTo("manager");
        assertThat(settings.pgSchema()).isEqualTo("public");
        assertThat(settings.managerHeartbeatScanIntervalSeconds()).isEqualTo(60);
        assertThat(settings.redisUrl()).isEmpty();
        assertThat(settings.redisKeyPrefix()).isEmpty();
        assertThat(settings.scanLockTtlMs()).isEqualTo(30000);
        assertThat(settings.obsRegion()).isEqualTo("default");
        assertThat(settings.obsSecure()).isEqualTo("false");
        assertThat(settings.configEncEnabled()).isFalse();
        assertThat(settings.configSignEnabled()).isFalse();
        assertThat(settings.configSignAlg()).isEqualTo("Ed25519");
        assertThat(settings.managerWebHost()).isEqualTo("localhost");
        assertThat(settings.managerWebPort()).isEqualTo(5273);
        assertThat(settings.managerWebProxyTarget()).isEqualTo("http://127.0.0.1:8765");
        assertThat(settings.managerWebIdpTarget()).isEqualTo("http://127.0.0.1:8770");
        assertThat(settings.identityPublicKeyUrl()).isEqualTo("http://127.0.0.1:8770/v1/auth/public_key");
        assertThat(settings.jwtIssuer()).isEqualTo("openjiuwen-identity");
        assertThat(settings.jwtAudience()).isEqualTo("openjiuwen");
        assertThat(settings.agentRuntimeSyncTimeout()).isEqualTo(10.0);
        assertThat(settings.workspaceQuotaEnabled()).isFalse();
        assertThat(settings.teamSkillsHubBaseUrl()).isEqualTo("https://swarmskills.openjiuwen.com");
        assertThat(settings.teamSkillsHubTimeout()).isEqualTo(30.0);
        assertThat(settings.teamSkillsHubVerifySsl()).isTrue();
        assertThat(settings.deployEnabled()).isTrue();
        assertThat(settings.deployClusterType()).isEqualTo("k8s");
        assertThat(settings.deployMaxConcurrent()).isEqualTo(2);
        assertThat(settings.deployTaskTimeoutSeconds()).isEqualTo(3600);
        assertThat(settings.deployLogMaxLines()).isEqualTo(4000);
        assertThat(settings.deployLogMaxBytes()).isEqualTo(524288);
        assertThat(settings.deployHeartbeatStaleSeconds()).isEqualTo(180);
        assertThat(settings.namespace()).isEmpty();
    }

    @Test
    void of_aliasNames_readEnvironmentVariables() {
        // Given
        Map<String, String> env = Map.of(
            "MANAGER_REST_HOST", "127.0.0.1",
            "MANAGER_REST_PORT", "9000",
            "REDIS_USER", "u",
            "IDENTITY_JWT_ISSUER", "iss",
            "CLAWMANAGER_CONFIG_ENC_ENABLED", "yes",
            "AGENT_RUNTIME_SYNC_TIMEOUT", "2.5",
            "MANAGER_DEPLOY_ENV_JSON", "{}");

        // When
        Settings settings = Settings.of(env);

        // Then
        assertThat(settings.host()).isEqualTo("127.0.0.1");
        assertThat(settings.port()).isEqualTo(9000);
        assertThat(settings.redisUsername()).isEqualTo("u");
        assertThat(settings.jwtIssuer()).isEqualTo("iss");
        assertThat(settings.configEncEnabled()).isTrue();
        assertThat(settings.agentRuntimeSyncTimeout()).isEqualTo(2.5);
        assertThat(settings.deployEnvSnapshot()).isEqualTo("{}");
    }

    @Test
    void of_emptyValue_fallsBackToDefault() {
        // Given: env_ignore_empty=True (``ENV=""`` in unfilled deployment templates)
        Map<String, String> env = Map.of("MANAGER_REST_PORT", "", "MANAGER_DEPLOY_CLUSTER_TYPE", "");

        // When
        Settings settings = Settings.of(env);

        // Then
        assertThat(settings.restPort()).isEqualTo(8765);
        assertThat(settings.deployClusterType()).isEqualTo("k8s");
    }

    @Test
    void of_lowerCaseName_isAccepted() {
        // Given: pydantic-settings matches names case-insensitively
        Settings settings = Settings.of(Map.of("manager_db_type", "mysql"));

        // When / Then
        assertThat(settings.dbType()).isEqualTo("mysql");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "on", "t", "TRUE", "y", "Yes"})
    void of_truthyBooleanStrings_parseTrue(String raw) {
        // Given / When
        Settings settings = Settings.of(Map.of("WORKSPACE_QUOTA_ENABLED", raw));

        // Then
        assertThat(settings.workspaceQuotaEnabled()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "off", "f", "False", "n", "NO"})
    void of_falsyBooleanStrings_parseFalse(String raw) {
        // Given / When
        Settings settings = Settings.of(Map.of("MANAGER_DEPLOY_ENABLED", raw));

        // Then
        assertThat(settings.deployEnabled()).isFalse();
    }

    @Test
    void of_invalidBoolean_failsFast() {
        // Given
        Map<String, String> env = Map.of("MANAGER_LOCAL_DEV", "maybe");

        // When / Then
        assertThatThrownBy(() -> Settings.of(env))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("MANAGER_LOCAL_DEV")
            .hasMessageContaining("Input should be a valid boolean");
    }

    @Test
    void of_invalidInteger_failsFast() {
        // Given
        Map<String, String> env = Map.of("MANAGER_REST_PORT", "http");

        // When / Then
        assertThatThrownBy(() -> Settings.of(env))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("MANAGER_REST_PORT")
            .hasMessageContaining("Input should be a valid integer");
    }

    @Test
    void of_obsSecure_keptAsRawString() {
        // Given: OBS_SECURE is read as a string so an invalid boolean cannot stop the service at startup
        Settings settings = Settings.of(Map.of("OBS_SECURE", "maybe"));

        // When / Then
        assertThat(settings.obsSecure()).isEqualTo("maybe");
    }

    @Test
    void resolveEnvFiles_parentEnvFile_isFound(@TempDir Path dir) throws IOException {
        // Given: the module runs from applications/manager/manager-server; .env lives in applications/manager
        Path module = Files.createDirectories(dir.resolve("manager-server"));
        Path envFile = Files.writeString(dir.resolve(".env"), "MANAGER_REST_PORT=1\n");

        // When / Then
        assertThat(Settings.resolveEnvFiles(module)).containsExactly(envFile.toAbsolutePath().normalize());
        assertThat(Settings.resolveEnvFiles(Files.createDirectories(dir.resolve("a/b")))).isEmpty();
    }
}
