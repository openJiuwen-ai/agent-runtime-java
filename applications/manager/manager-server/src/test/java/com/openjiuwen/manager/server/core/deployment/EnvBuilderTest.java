/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_deployment_env_builder.py (env_builder parts).
 *
 * @since 2026-12-18
 */
class EnvBuilderTest {
    private static final Path NO_FILE = Path.of("/nonexistent/namespace");

    private static Map<String, String> minEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("AGENT_RUNTIME_IMAGE", "swr.example/jiuwenswarm-agent-runtime:1.0");
        env.put("GATEWAY_IMAGE", "swr.example/jiuwenswarm-core:1.0");
        env.put("WEB_IMAGE", "swr.example/jiuwenswarm-web:1.0");
        env.put("IDENTITY_IMAGE", "swr.example/jiuwenswarm-identity:1.0");
        env.put("MANAGER_SERVER_IMAGE", "swr.example/jiuwenswarm-manager-server:1.0");
        env.put("MANAGER_WEB_IMAGE", "swr.example/jiuwenswarm-manager-web:1.0");
        env.put("MARIADB_IMAGE", "mariadb:11.8");
        env.put("MYSQL_IMAGE", "mysql:8.0");
        env.put("POSTGRESQL_IMAGE", "postgres:16");
        env.put("REDIS_IMAGE", "redis:7-alpine");
        env.put("MINIO_IMAGE", "minio/minio:latest");
        env.put("AGENTSERVER_IMAGE", "swr.example/jiuwenswarm-core:1.0");
        env.put("JIUWENBOX_IMAGE", "swr.example/jiuwenswarm-sandbox:1.0");
        env.put("MARIADB_ROOT_PASSWORD", "Root@123456");
        return env;
    }

    private static EnvBuilder builder(String clusterType, Map<String, String> processEnv, Path nsFile) {
        Settings settings = mock(Settings.class);
        when(settings.deployClusterType()).thenReturn(clusterType);
        return new EnvBuilder(settings, processEnv::get, nsFile);
    }

    private static EnvBuilder k8s() {
        return builder("k8s", new HashMap<>(), NO_FILE);
    }

    @Test
    void mergeEnv_unknownKey_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> k8s().mergeEnv(Map.of(), Map.of("EVIL_KEY", "x")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不支持的配置键");
    }

    @Test
    void mergeEnv_forcedKeysInInputs_ignoredAndForced() {
        // Given
        Map<String, String> poisoned = minEnv();
        poisoned.put("CLUSTER_TYPE", "openshift");
        poisoned.put("MODE", "dev");
        // When
        Map<String, String> merged = k8s().mergeEnv(poisoned, Map.of("CLUSTER_TYPE", "openshift"));
        // Then
        assertThat(merged).containsEntry("CLUSTER_TYPE", "k8s").containsEntry("MODE", "product");
    }

    @Test
    void mergeEnv_overrideWins_overDefaults() {
        // Given / When
        Map<String, String> merged = k8s().mergeEnv(Map.of("GATEWAY_REPLICAS", "1"), Map.of("GATEWAY_REPLICAS", "3"));
        // Then
        assertThat(merged).containsEntry("GATEWAY_REPLICAS", "3");
    }

    @Test
    void mergeEnv_invalidValues_rejectedWithPythonMessages() {
        // Given
        EnvBuilder env = k8s();
        // When / Then
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("DB_PASSWORD", "bad\"quote")))
            .hasMessageContaining("非法字符");
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("DB_HOST", "host\ninjection")))
            .hasMessageContaining("非法字符");
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("GATEWAY_REPLICAS", "0")))
            .hasMessageContaining("正整数");
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("GATEWAY_REPLICAS", "abc")))
            .hasMessageContaining("正整数");
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("GATEWAY_IMAGE", "bad image;rm -rf")))
            .hasMessageContaining("镜像名非法");
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("AGENT_RUNTIME_DEPLOY_MODE", "off")))
            .hasMessage("AGENT_RUNTIME_DEPLOY_MODE 仅支持 routing/full");
        assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of("DB_TYPE", "sqlite")))
            .hasMessage("DB_TYPE 仅支持 mariadb/mysql/postgresql");
        assertThatThrownBy(() -> env.mergeEnv(minEnv(), Map.of("CLUSTER_API_SERVER", "ftp://bad")))
            .hasMessageContaining("http(s) URL");
        assertThatThrownBy(() -> env.mergeEnv(minEnv(), Map.of("CLUSTER_API_INSECURE", "yes")))
            .hasMessageContaining("true/false");
    }

    @Test
    void validateMergedEnv_variousInputs_matchPythonRules() {
        // Given
        EnvBuilder env = k8s();
        Map<String, String> merged = env.mergeEnv(minEnv(), Map.of("AGENT_RUNTIME_DEPLOY_MODE", "full"));
        // When / Then
        EnvBuilder.validateMergedEnv(merged, "team-a");
        assertThatThrownBy(() -> EnvBuilder.validateMergedEnv(merged, "Bad_NS")).hasMessageContaining("namespace");
        assertThatThrownBy(() -> EnvBuilder.validateMergedEnv(merged, "-lead")).hasMessageContaining("namespace");
        Map<String, String> noImage = new LinkedHashMap<>(merged);
        noImage.remove("AGENT_RUNTIME_IMAGE");
        assertThatThrownBy(() -> EnvBuilder.validateMergedEnv(noImage, "team-a"))
            .hasMessageContaining("AGENT_RUNTIME_IMAGE");
        Map<String, String> noSandbox = minEnv();
        noSandbox.remove("JIUWENBOX_IMAGE");
        assertThatThrownBy(() -> EnvBuilder.validateMergedEnv(env.mergeEnv(noSandbox, Map.of()), "team-a"))
            .hasMessageContaining("JIUWENBOX_IMAGE");
        EnvBuilder.validateMergedEnv(env.mergeEnv(noSandbox, Map.of("SANDBOX_TYPE", "off")), "team-a");
        EnvBuilder.validateMergedEnv(builder("openshift", new HashMap<>(), NO_FILE).mergeEnv(noSandbox, Map.of()),
            "team-a");
    }

    @Test
    void validateMergedEnv_externalDbWithoutPassword_rejected() {
        // Given
        Map<String, String> noPw = minEnv();
        noPw.remove("MARIADB_ROOT_PASSWORD");
        Map<String, String> merged = k8s().mergeEnv(noPw, Map.of("DB_HOST", "db.example.com"));
        // When / Then
        assertThatThrownBy(() -> EnvBuilder.validateMergedEnv(merged, "team-a")).hasMessageContaining("DB_PASSWORD");
        EnvBuilder.validateMergedEnv(
            k8s().mergeEnv(noPw, Map.of("DB_HOST", "db.example.com", "DB_PASSWORD", "p@ss")), "team-a");
    }

    @Test
    void forcedEnv_invalidClusterType_fallsBackToK8s() {
        // Given / When / Then
        assertThat(builder(" bogus ", new HashMap<>(), NO_FILE).mergeEnv(minEnv(), Map.of()))
            .containsEntry("CLUSTER_TYPE", "k8s");
        assertThat(builder("openshift", new HashMap<>(), NO_FILE).mergeEnv(minEnv(), Map.of()))
            .containsEntry("CLUSTER_TYPE", "openshift");
    }

    @Test
    void buildEnvCustom_env_namespaceFirstAndQuoted() {
        // Given / When
        String content = EnvBuilder.buildEnvCustom(Map.of("GATEWAY_REPLICAS", "2"), "team-a");
        // Then
        assertThat(content).isEqualTo("NAMESPACE=\"team-a\"\nGATEWAY_REPLICAS=\"2\"\n");
    }

    @Test
    void deriveDbConnection_builtinAndExternal_matchPython() {
        // Given / When
        Map<String, Object> builtin = EnvBuilder.deriveDbConnection(
            Map.of("DB_TYPE", "mariadb", "MARIADB_ROOT_PASSWORD", "pw"), null, null);
        Map<String, Object> pg = EnvBuilder.deriveDbConnection(Map.of("DB_TYPE", "postgresql", "DB_HOST", "pg.example",
            "DB_PORT", "5433", "DB_USER", "app", "DB_PASSWORD", "pw2"), null, null);
        Map<String, Object> ocp = EnvBuilder.deriveDbConnection(
            Map.of("DB_TYPE", "mariadb", "CLUSTER_TYPE", "openshift"), null, "proj-x");
        // Then
        assertThat(builtin).isEqualTo(Map.of("db_type", "mariadb", "host", "mariadb-headless.default", "port", 3306,
            "user", "root", "password", "pw"));
        assertThat(pg).containsEntry("host", "pg.example").containsEntry("port", 5433)
            .containsEntry("user", "app").containsEntry("password", "pw2");
        assertThat(ocp).containsEntry("host", "mariadb-headless.proj-x");
    }

    @Test
    void deriveProductDatabases_mysqlAndPg_isolatedAsPython() {
        // Given / When
        List<Map<String, Object>> mysql = EnvBuilder.deriveProductDatabases(Map.of("DB_TYPE", "mysql"), "ns1");
        List<Map<String, Object>> pg = EnvBuilder.deriveProductDatabases(Map.of("DB_TYPE", "postgresql"), "ns1");
        // Then
        assertThat(mysql).extracting(d -> d.get("database")).containsExactly("gateway_ns1", "web_ns1");
        assertThat(mysql).allSatisfy(d -> assertThat(d.get("schema")).isNull());
        assertThat(pg).extracting(d -> d.get("database")).containsExactly("gateway", "web");
        assertThat(pg).extracting(d -> d.get("schema")).containsExactly("ns1", "ns1");
    }

    @Test
    void maskSensitiveEnv_secrets_masked() {
        // Given / When
        Map<String, Object> masked = EnvBuilder.maskSensitiveEnv(
            Map.of("DB_PASSWORD", "secret", "OBS_ACCESS_KEY", "ak", "GATEWAY_IMAGE", "img:1"));
        // Then
        assertThat(masked).containsEntry("DB_PASSWORD", "******").containsEntry("OBS_ACCESS_KEY", "******")
            .containsEntry("GATEWAY_IMAGE", "img:1");
    }

    @Test
    void detectManagerPlaneNs_sources_explicitThenFile(@TempDir Path tmp) throws IOException {
        // Given
        Path nsFile = tmp.resolve("namespace");
        Files.writeString(nsFile, "pod-ns\n", StandardCharsets.UTF_8);
        // When / Then
        assertThat(builder("k8s", Map.of("MANAGER_PLANE_NS", "explicit-ns"), NO_FILE).detectManagerPlaneNs())
            .isEqualTo("explicit-ns");
        assertThat(builder("k8s", Map.of(), nsFile).detectManagerPlaneNs()).isEqualTo("pod-ns");
        assertThat(builder("k8s", Map.of(), NO_FILE).detectManagerPlaneNs()).isEmpty();
        Map<String, String> merged = builder("k8s", Map.of("MANAGER_PLANE_NS", "mgr-ns"), NO_FILE)
            .mergeEnv(minEnv(), Map.of("MANAGER_PLANE_NS", "evil"));
        assertThat(merged).containsEntry("MANAGER_PLANE_NS", "mgr-ns");
    }

    @Test
    void managerPlaneDefaults_inCluster_fillsOnlyMissing() {
        // Given
        Map<String, String> processEnv = Map.of("MANAGER_PLANE_NS", "mgr", "MANAGER_DB_NAME", "manager_wmq",
            "WEB_SERVER_DB_USER", "user_backend_wmq", "WEB_SERVER_DB_PASSWORD", "Readonly@1");
        EnvBuilder env = builder("k8s", processEnv, NO_FILE);
        // When
        Map<String, String> filled = env.managerPlaneDefaults(Map.of("WEB_SERVER_DB_USER", "custom"));
        // Then
        assertThat(filled).isEqualTo(Map.of("MANAGER_DB_NAME", "manager_wmq", "WEB_SERVER_DB_PASSWORD", "Readonly@1"));
        assertThat(builder("k8s", Map.of("MANAGER_DB_NAME", "m"), NO_FILE).managerPlaneDbEnv()).isEmpty();
    }

    @Test
    void mergeEnv_webServerParameters_surviveTaskGeneration() {
        // Given
        Map<String, String> values = new LinkedHashMap<>();
        values.put("WEB_SERVER_IMAGE", "swr.example/web-server:1.0");
        values.put("WEB_SERVER_REPLICAS", "2");
        values.put("WEB_SERVER_DB_USER", "web_server_team_a");
        values.put("WEB_SERVER_DB_PASSWORD", "Readonly@1");
        values.put("WEB_NODE_PORT", "30080");
        values.put("WEB_TLS_VERIFY", "false");
        // When
        Map<String, String> merged = k8s().mergeEnv(Map.of(), values);
        String content = EnvBuilder.buildEnvCustom(merged, "team-a");
        // Then
        values.forEach((key, value) -> assertThat(content).contains(key + "=\"" + value + "\""));
        Map<String, Object> masked = EnvBuilder.maskSensitiveEnv(merged);
        assertThat(masked).containsEntry("WEB_SERVER_DB_PASSWORD", "******")
            .containsEntry("WEB_SERVER_DB_USER", "web_server_team_a");
    }

    @Test
    void mergeEnv_invalidWebServerParameters_rejected() {
        // Given
        EnvBuilder env = k8s();
        // When / Then
        for (Map.Entry<String, String> bad : List.of(Map.entry("WEB_SERVER_IMAGE", "bad image"),
            Map.entry("WEB_SERVER_REPLICAS", "0"), Map.entry("WEB_TLS_VERIFY", "flase"))) {
            assertThatThrownBy(() -> env.mergeEnv(Map.of(), Map.of(bad.getKey(), bad.getValue())))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(env.mergeEnv(Map.of(), Map.of("WEB_TLS_VERIFY", " TRUE "))).containsEntry("WEB_TLS_VERIFY", "true");
    }

    @Test
    void mergeEnv_forcedEnvAlwaysApplied_requestValuesIgnored() {
        // Given / When
        Map<String, String> merged = k8s().mergeEnv(minEnv(), Map.of("CLUSTER_TYPE", "openshift", "MODE", "dev"));
        // Then
        assertThat(merged).containsEntry("CLUSTER_TYPE", "k8s").containsEntry("MODE", "product");
        assertThat(k8s().mergeEnv(minEnv(), Map.of())).containsEntry("CLUSTER_TYPE", "k8s")
            .containsEntry("MODE", "product").doesNotContainKey("MANAGER_PLANE_NS");
        assertThat(EnvBuilder.FORCED_ENV).isEqualTo(Map.of("CLUSTER_TYPE", "k8s", "MODE", "product"));
    }

    @Test
    void mergeEnv_clusterApiServer_whitelistedAndValidated() {
        // Given / When
        Map<String, String> overrides = Map.of("CLUSTER_API_SERVER", "https://api.ocp.example:6443",
            "CLUSTER_API_INSECURE", "true");
        Map<String, String> merged = k8s().mergeEnv(minEnv(), overrides);
        // Then
        assertThat(merged).containsEntry("CLUSTER_API_SERVER", "https://api.ocp.example:6443");
    }

    @Test
    void mergeEnv_agentMemoryFromManager_rendersMemoryKeys() {
        // Given: the Java side of test_agent_memory_deployment_from_manager (the render half needs yq)
        Map<String, String> defaults = EnvBuilder.parseEnvCustomText(String.join("\n",
            "MARIADB_IMAGE=\"mariadb:11.8\"",
            "AGENT_RUNTIME_IMAGE=\"example/jiuwenswarm-agent-runtime:1.0\"",
            "JIUWENBOX_IMAGE=\"example/jiuwenswarm-sandbox:1.0\"",
            "AGENT_RUNTIME_DEPLOY_MODE=\"full\"",
            "CLUSTER_TYPE=k8s",
            ""));
        Map<String, String> memory = Map.of("AGENT_MEMORY_IMAGE", "example/agent-memory:ee",
            "AGENT_MEMORY_STORAGE_SIZE", "8Gi");
        // When
        String env = EnvBuilder.buildEnvCustom(k8s().mergeEnv(defaults, memory), "ut-memory");
        // Then
        assertThat(env).startsWith("NAMESPACE=\"ut-memory\"\n")
            .contains("AGENT_MEMORY_IMAGE=\"example/agent-memory:ee\"\n")
            .contains("AGENT_MEMORY_STORAGE_SIZE=\"8Gi\"\n")
            .contains("CLUSTER_TYPE=\"k8s\"\n").contains("MODE=\"product\"\n");
        assertThatThrownBy(() -> k8s().mergeEnv(Map.of(), Map.of("AGENT_MEMORY_STORAGE_SIZE", "8G")))
            .hasMessage("AGENT_MEMORY_STORAGE_SIZE 非法（如 4Gi）");
        assertThatThrownBy(() -> k8s().mergeEnv(Map.of(), Map.of("AGENT_MEMORY_IMAGE", "a+b")))
            .hasMessage("AGENT_MEMORY_IMAGE 镜像名非法");
    }

    @Test
    void parseEnvCustomText_lines_parsedTolerantly() {
        // Given / When
        Map<String, String> parsed = EnvBuilder.parseEnvCustomText(
            "# c\nGATEWAY_REPLICAS=\"3\"\r\nWEB_REPLICAS=2\nA='x'\nB=\"unbalanced\nJUNK\n9X=1\nC=\"\"\n");
        // Then
        assertThat(parsed).containsExactly(Map.entry("GATEWAY_REPLICAS", "3"), Map.entry("WEB_REPLICAS", "2"),
            Map.entry("A", "x"), Map.entry("B", "\"unbalanced"), Map.entry("C", ""));
    }

    @Test
    void validateMergedEnv_explicitJiuwenboxWithoutImage_rejected() {
        // Given
        Map<String, String> merged = k8s().mergeEnv(minEnv(), Map.of("SANDBOX_TYPE", "jiuwenbox"));
        merged.remove("JIUWENBOX_IMAGE");
        // When / Then
        assertThatThrownBy(() -> EnvBuilder.validateMergedEnv(merged, "team-a"))
            .hasMessageContaining("JIUWENBOX_IMAGE");
    }

    @Test
    void deriveDbConnection_openshiftExternalHost_unaffected() {
        // Given / When
        Map<String, Object> k8sHost = EnvBuilder.deriveDbConnection(
            Map.of("DB_TYPE", "mariadb", "CLUSTER_TYPE", "k8s"), null, null);
        Map<String, Object> external = EnvBuilder.deriveDbConnection(
            Map.of("DB_TYPE", "mariadb", "CLUSTER_TYPE", "openshift", "DB_HOST", "db.example"), null, "proj-x");
        Map<String, Object> toolDefaults = EnvBuilder.deriveDbConnection(Map.of("DB_TYPE", "postgresql"),
            Map.of("DB_PORT", "15432", "DB_USER", "pgadmin", "POSTGRES_PASSWORD", "fromTool"), null);
        // Then
        assertThat(k8sHost).containsEntry("host", "mariadb-headless.default").containsEntry("password", "Root@123456");
        assertThat(external).containsEntry("host", "db.example");
        assertThat(toolDefaults).containsEntry("host", "postgresql-headless.default").containsEntry("port", 15432)
            .containsEntry("user", "pgadmin").containsEntry("password", "fromTool");
    }

    @Test
    void deriveProductDatabases_explicitName_respected() {
        // Given / When
        List<Map<String, Object>> dbs = EnvBuilder.deriveProductDatabases(
            Map.of("DB_TYPE", "mysql", "GATEWAY_DB_NAME", "custom_gw"), "ns1");
        List<Map<String, Object>> defaultType = EnvBuilder.deriveProductDatabases(Map.of(), "ns2");
        // Then
        assertThat(dbs.get(0).get("database")).isEqualTo("custom_gw");
        assertThat(defaultType).extracting(d -> d.get("database")).containsExactly("gateway_ns2", "web_ns2");
    }

    @Test
    void deriveInstanceHosts_namespace_matchesFrontendConvention() {
        // Given / When
        Map<String, String> hosts = EnvBuilder.deriveInstanceHosts("ns1");
        // Then
        assertThat(hosts).containsEntry("gateway_host", "http://jiuwenswarm-gateway.ns1:19000")
            .containsEntry("runtime_host", "http://jiuwenswarm-agent-runtime.ns1:8091");
    }

    @Test
    void allowedEnvKeys_coverage_deployModeInForcedKeysOut() {
        // Given / When / Then
        assertThat(EnvBuilder.ALLOWED_ENV_KEYS).contains("AGENT_RUNTIME_DEPLOY_MODE")
            .doesNotContain("CLUSTER_TYPE", "MODE", "MANAGER_PLANE_NS");
        assertThat(EnvBuilder.maskSensitiveEnv(Map.of("DB_PASSWORD", ""))).containsEntry("DB_PASSWORD", "");
        assertThat(EnvBuilder.isSensitiveKey("obs_secret_key")).isTrue();
    }

    @Test
    void managerPlaneDefaults_planeNsPresence_controlsCompletion() {
        // Given
        Map<String, String> facts = Map.of("MANAGER_DB_NAME", "manager_wmq", "WEB_SERVER_DB_USER",
            "user_backend_wmq", "WEB_SERVER_DB_PASSWORD", "Readonly@1");
        Map<String, String> inCluster = new HashMap<>(facts);
        inCluster.put("MANAGER_PLANE_NS", "wmq");
        // When / Then: no plane ns (source run) -> nothing
        assertThat(builder("k8s", facts, NO_FILE).managerPlaneDefaults(Map.of())).isEmpty();
        EnvBuilder env = builder("k8s", inCluster, NO_FILE);
        Map<String, String> seeded = env.managerPlaneDefaults(Map.of());
        assertThat(seeded).containsEntry("MANAGER_DB_NAME", "manager_wmq")
            .containsEntry("WEB_SERVER_DB_USER", "user_backend_wmq");
        Map<String, String> composed = new LinkedHashMap<>(seeded);
        composed.putAll(minEnv());
        Map<String, String> merged = env.mergeEnv(composed, Map.of());
        assertThat(merged).containsEntry("MANAGER_DB_NAME", "manager_wmq").containsEntry("MANAGER_PLANE_NS", "wmq");
        assertThat(EnvBuilder.buildEnvCustom(merged, "team-a")).contains("MANAGER_DB_NAME=\"manager_wmq\"");
    }
}
