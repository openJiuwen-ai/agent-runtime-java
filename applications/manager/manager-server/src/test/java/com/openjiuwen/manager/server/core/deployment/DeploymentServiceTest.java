/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.manager.server.schemas.DeploymentCreateBody;
import com.openjiuwen.manager.server.schemas.DeploymentListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of the seeding cases of tests/unit_tests/manager/test_deployment_env_builder.py
 * ({@code TestSeedingFromEnvCustom}) plus service-level checks of the behaviour that test_deployment_routers.py
 * exercises through HTTP.
 *
 * @since 2026-12-18
 */
class DeploymentServiceTest {
    private static final String TASK_TABLE = DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF.tableName();

    private static final String LOG_TABLE = DeploymentModels.DEPLOYMENT_LOG_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private static Map<String, String> baseEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("AGENT_RUNTIME_IMAGE", "swr.example/agent-runtime:1.0");
        env.put("JIUWENBOX_IMAGE", "swr.example/jiuwenswarm-sandbox:1.0");
        return env;
    }

    private static DeploymentCreateBody body(String namespace, String action, String clusterId,
        Map<String, String> env, String text) {
        return new DeploymentCreateBody(action, namespace, "instance", clusterId, "full", env, text, null);
    }

    private static DbHandler emptyDefaultsHandler() {
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.empty());
        return handler;
    }

    private Toolkit realToolkit(Path toolDir) {
        Settings settings = DeploymentTestSupport.settings();
        when(settings.deployToolDir()).thenReturn(toolDir.toString());
        return new Toolkit(settings);
    }

    // ---------- TestSeedingFromEnvCustom ----------

    @Test
    void getDefaults_envCustomPresent_isSoleSeedSource() throws IOException {
        // Given: tool defaults and .env.example carry distracting values, the versioned .env.custom only two images
        Path toolDir = Files.createDirectories(tmp.resolve("tool"));
        Files.writeString(toolDir.resolve("deploy.sh"), "#!/bin/sh\n", StandardCharsets.UTF_8);
        Files.writeString(toolDir.resolve("global_vars.sh"),
            "declare -A DEPLOY_VARS=(\n    [\"GATEWAY_IMAGE\"]=\"example/gw:public\"\n)\n", StandardCharsets.UTF_8);
        Files.writeString(toolDir.resolve(".env.example"), "GATEWAY_IMAGE=\"example/gw:example\"\nDB_TYPE=mariadb\n",
            StandardCharsets.UTF_8);
        Files.writeString(toolDir.resolve(".env.custom"),
            "GATEWAY_IMAGE=\"swr.example/jiuwenswarm-core:0.0.16y\"\n"
                + "AGENT_RUNTIME_IMAGE=\"swr.example/jiuwenswarm-agent-runtime:0.0.16y\"\n"
                + "CLUSTER_TYPE=k8s\n", StandardCharsets.UTF_8);
        Settings settings = DeploymentTestSupport.settings();
        DeploymentService service = DeploymentTestSupport.deploymentService(emptyDefaultsHandler(),
            DeploymentTestSupport.envBuilder(settings, Map.of()), realToolkit(toolDir));

        // When
        Map<String, String> seeded = service.getDefaults();

        // Then: not diluted by tool defaults / example; keys not covered (DB_TYPE ...) are not seeded
        assertThat(seeded).isEqualTo(Map.of(
            "GATEWAY_IMAGE", "swr.example/jiuwenswarm-core:0.0.16y",
            "AGENT_RUNTIME_IMAGE", "swr.example/jiuwenswarm-agent-runtime:0.0.16y"));
    }

    @Test
    void getDefaults_envCustomAbsent_seedsEmpty() throws IOException {
        // Given
        Path toolDir = Files.createDirectories(tmp.resolve("tool"));
        Files.writeString(toolDir.resolve("global_vars.sh"),
            "declare -A DEPLOY_VARS=(\n    [\"MARIADB_IMAGE\"]=\"mariadb:11.8\"\n)\n", StandardCharsets.UTF_8);
        Files.writeString(toolDir.resolve(".env.example"), "MARIADB_IMAGE=\"mariadb:11.8\"\n", StandardCharsets.UTF_8);
        Settings settings = DeploymentTestSupport.settings();
        DeploymentService service = DeploymentTestSupport.deploymentService(emptyDefaultsHandler(),
            DeploymentTestSupport.envBuilder(settings, Map.of()), realToolkit(toolDir));

        // When / Then
        assertThat(service.getDefaults()).isEmpty();
    }

    @Test
    void getDefaults_seedConflict_firstWriterWins() {
        // Given: concurrent seeding hits the unique key
        DbHandler handler = emptyDefaultsHandler();
        when(handler.create(anyString(), anyMap())).thenThrow(new IllegalStateException("UNIQUE constraint"));
        Toolkit toolkit = DeploymentTestSupport.availableToolkit();
        when(toolkit.parseEnvCustom()).thenReturn(Map.of("GATEWAY_IMAGE", "gw:1", "DB_PASSWORD", "  "));
        DeploymentService service = DeploymentTestSupport.deploymentService(handler,
            DeploymentTestSupport.envBuilder(DeploymentTestSupport.settings(), Map.of()), toolkit);

        // When / Then: empty values are not seeded and the conflict is swallowed
        assertThat(service.getDefaults()).isEqualTo(Map.of("GATEWAY_IMAGE", "gw:1"));
    }

    // ---------- task lifecycle (service level) ----------

    private DeploymentService sqliteService(SQLiteHandler handler, Toolkit toolkit) {
        return DeploymentTestSupport.deploymentService(handler,
            DeploymentTestSupport.envBuilder(DeploymentTestSupport.settings(), Map.of()), toolkit);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createTask_textImportAndExplicitEnv_persistedIntoParamsEnv() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        DeploymentService service = sqliteService(handler, DeploymentTestSupport.availableToolkit());
        Map<String, String> env = baseEnv();
        env.put("GATEWAY_REPLICAS", "5");
        String text = "# comment\nGATEWAY_REPLICAS=\"3\"\nWEB_REPLICAS=2\nCLUSTER_TYPE=k8s\nJUNK\n";

        // When
        Map<String, Object> created = service.createTask(body("ns-a", null, " cluster-mz ", env, text), "admin");

        // Then
        String id = String.valueOf(created.get("deployment_id"));
        assertThat(id).startsWith("dp-").hasSize(23);
        assertThat(created.get("status")).isEqualTo("pending");
        Map<String, Object> row = handler.get(TASK_TABLE, Map.of("deployment_id", id)).orElseThrow();
        Map<String, Object> params = (Map<String, Object>) row.get("params");
        assertThat(params).doesNotContainKey("env_custom_text").containsEntry("cluster_id", "cluster-mz")
            .containsEntry("action", "up");
        assertThat((Map<String, Object>) params.get("env")).containsEntry("GATEWAY_REPLICAS", "5")
            .containsEntry("WEB_REPLICAS", "2").containsEntry("AGENT_RUNTIME_DEPLOY_MODE", "full")
            .doesNotContainKey("CLUSTER_TYPE");
        assertThat(row.get("created_by")).isEqualTo("admin");
        assertThat(row.get("cluster_name")).isEqualTo("instance");
        assertThat(row.get("tool_version")).isEqualTo("test-version");
        handler.disconnect();
    }

    @Test
    void createTask_toolUnavailable_503() {
        // Given
        DbHandler handler = emptyDefaultsHandler();
        Toolkit toolkit = DeploymentTestSupport.availableToolkit();
        when(toolkit.checkToolAvailable()).thenReturn(new Toolkit.ToolAvailability(false, "缺少依赖命令: yq"));
        DeploymentService service = DeploymentTestSupport.deploymentService(handler,
            DeploymentTestSupport.envBuilder(DeploymentTestSupport.settings(), Map.of()), toolkit);

        // When / Then
        assertThatThrownBy(() -> service.createTask(body("ns-a", "up", null, baseEnv(), null), "admin"))
            .isInstanceOfSatisfying(DeploymentError.class, exc -> {
                assertThat(exc.getStatusCode()).isEqualTo(503);
                assertThat(exc.getMessage()).isEqualTo("部署功能不可用: 缺少依赖命令: yq");
            });
    }

    @Test
    @SuppressWarnings("unchecked")
    void createTask_downActionWithBadClusterId_clusterIdIgnored() {
        // Given: the cluster id is only validated for up
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        DeploymentService service = sqliteService(handler, DeploymentTestSupport.availableToolkit());

        // When
        Map<String, Object> created = service.createTask(body("ns-d", "down", "-bad", baseEnv(), null), "");

        // Then
        Map<String, Object> row = handler.get(TASK_TABLE, Map.of("deployment_id", created.get("deployment_id")))
            .orElseThrow();
        assertThat((Map<String, Object>) row.get("params")).doesNotContainKey("cluster_id")
            .containsEntry("action", "down");
        assertThat(row.get("created_by")).isEqualTo("system");
        assertThatThrownBy(() -> service.createTask(body("ns-e", "up", "-bad", baseEnv(), null), "a"))
            .isInstanceOfSatisfying(DeploymentError.class, exc -> assertThat(exc.getStatusCode()).isEqualTo(400));
        handler.disconnect();
    }

    @Test
    void listTasks_searchAndPaging_matchPython() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        DeploymentService service = sqliteService(handler, DeploymentTestSupport.availableToolkit());
        for (String ns : List.of("alpha-1", "alpha-2", "beta-1")) {
            service.createTask(body(ns, "up", null, baseEnv(), null), "admin");
        }

        // When
        Map<String, Object> all = service.listTasks(new DeploymentListQuery(1, 2, null, null, null));
        Map<String, Object> searched = service.listTasks(new DeploymentListQuery(1, 20, null, null, " ALPHA "));
        Map<String, Object> page2 = service.listTasks(new DeploymentListQuery(2, 2, "pending", null, null));

        // Then
        assertThat(all.get("total")).isEqualTo(3);
        assertThat((List<?>) all.get("items")).hasSize(2);
        assertThat(all.get("page_size")).isEqualTo(2);
        assertThat(searched.get("total")).isEqualTo(2);
        assertThat((List<?>) page2.get("items")).hasSize(1);
        handler.disconnect();
    }

    @Test
    @SuppressWarnings("unchecked")
    void listLogs_afterSeqAndLimit_returnsCursor() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        DeploymentService service = sqliteService(handler, DeploymentTestSupport.availableToolkit());
        String id = String.valueOf(service.createTask(body("ns-l", "up", null, baseEnv(), null), "a")
            .get("deployment_id"));
        OffsetDateTime now = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        for (int seq = 1; seq <= 5; seq++) {
            Map<String, Object> log = new LinkedHashMap<>();
            log.put("deployment_id", id);
            log.put("seq", seq);
            log.put("content", "line-" + seq);
            log.put("created_at", now);
            handler.create(LOG_TABLE, log);
        }

        // When
        Map<String, Object> chunk = service.listLogs(id, 2, 2).orElseThrow();
        Map<String, Object> empty = service.listLogs(id, 5, 500).orElseThrow();

        // Then
        List<Map<String, Object>> items = (List<Map<String, Object>>) chunk.get("items");
        assertThat(items).extracting(i -> i.get("content")).containsExactly("line-3", "line-4");
        assertThat(((Number) chunk.get("last_seq")).intValue()).isEqualTo(4);
        assertThat(items.get(0).get("created_at")).isEqualTo("2026-01-01T00:00:00Z");
        assertThat(chunk.get("truncated")).isEqualTo(false);
        assertThat((List<?>) empty.get("items")).isEmpty();
        assertThat(empty.get("last_seq")).isEqualTo(5);
        assertThat(service.listLogs("dp-missing", 0, 500)).isEmpty();
        handler.disconnect();
    }

    @Test
    void requestCancel_runningTask_flagsCancelRequested() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        DeploymentService service = sqliteService(handler, DeploymentTestSupport.availableToolkit());
        String id = String.valueOf(service.createTask(body("ns-c", "up", null, baseEnv(), null), "a")
            .get("deployment_id"));
        handler.update(TASK_TABLE, Map.of("deployment_id", id), Map.of("status", "running"));

        // When
        Map<String, Object> result = service.requestCancel(id);

        // Then
        assertThat(result).containsEntry("status", "cancelling");
        Object flag = handler.get(TASK_TABLE, Map.of("deployment_id", id)).orElseThrow().get("cancel_requested");
        assertThat(EnvBuilder.truthy(flag)).isTrue();
        assertThatThrownBy(() -> service.requestCancel("dp-missing"))
            .isInstanceOfSatisfying(DeploymentError.class, exc -> {
                assertThat(exc.getStatusCode()).isEqualTo(404);
                assertThat(exc.getMessage()).isEqualTo("任务不存在");
            });
        handler.disconnect();
    }

    @Test
    void updateDefaults_maskedAndForcedKeys_neverStored() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        DeploymentService service = sqliteService(handler, DeploymentTestSupport.availableToolkit());
        service.updateDefaults(Map.of("MARIADB_ROOT_PASSWORD", "Real@1"), "admin");

        // When
        Map<String, String> merged = service.updateDefaults(Map.of(" gateway_replicas ", "3",
            "MARIADB_ROOT_PASSWORD", "******"), "admin");

        // Then
        assertThat(merged).containsEntry("GATEWAY_REPLICAS", "3").containsEntry("MARIADB_ROOT_PASSWORD", "Real@1")
            .doesNotContainKeys("CLUSTER_TYPE", "MODE", "MANAGER_PLANE_NS");
        assertThat(service.getDefaults()).isEqualTo(merged);
        assertThatThrownBy(() -> service.updateDefaults(Map.of("NOT_A_KEY", "x"), "admin"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("不支持的配置键: NOT_A_KEY");
        handler.disconnect();
    }

    @Test
    void createTask_activeTaskInNamespace_409() {
        // Given
        DbHandler handler = emptyDefaultsHandler();
        when(handler.listRecords(anyString(), anyMap(), any(Integer.class), any(Integer.class)))
            .thenReturn(List.of(Map.of("deployment_id", "dp-busy")));
        DeploymentService service = DeploymentTestSupport.deploymentService(handler,
            DeploymentTestSupport.envBuilder(DeploymentTestSupport.settings(), Map.of()),
            DeploymentTestSupport.availableToolkit());

        // When / Then
        assertThatThrownBy(() -> service.createTask(body("ns-x", "up", null, baseEnv(), null), "a"))
            .isInstanceOfSatisfying(DeploymentError.class, exc -> {
                assertThat(exc.getStatusCode()).isEqualTo(409);
                assertThat(exc.getMessage()).isEqualTo("命名空间 ns-x 已有进行中的部署任务 (dp-busy)，待其结束后再发");
            });
    }
}
