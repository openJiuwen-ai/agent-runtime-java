/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instance.InstanceService;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.manager.server.schemas.CreateInstanceBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_deployment_cluster_id.py (auto-registration with the requested cluster
 * id) and of the executor cases of test_deployment_runner.py ({@code reconcile_stale}, {@code _execute_task}),
 * plus {@code sync_defaults_from_snapshot} from test_deployment_routers.py.
 *
 * @since 2026-12-18
 */
class ServiceTest {
    private static final String TASK_TABLE = DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private static Service newService(DbHandler handler, Settings settings, InstanceService instanceService) {
        EnvBuilder envBuilder = DeploymentTestSupport.envBuilder(settings, Map.of());
        Toolkit toolkit = DeploymentTestSupport.availableToolkit();
        DeploymentService deploymentService = DeploymentTestSupport.deploymentService(handler, envBuilder, toolkit);
        return new Service(handler, settings, envBuilder, toolkit, deploymentService, instanceService,
            DeploymentTestSupport.clockProvider(Clock.systemUTC()));
    }

    private static Map<String, Object> registrationTask(String clusterId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("cluster_id", clusterId);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("namespace", "mz");
        task.put("cluster_name", "gateway");
        task.put("created_by", "tester");
        task.put("deployment_id", "dp-1");
        task.put("params", params);
        return task;
    }

    private static DbHandler instanceLookup(List<Map<String, Object>> existing) {
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq("instance_info"), anyMap(), anyInt(), anyInt())).thenReturn(existing);
        return handler;
    }

    // ---------- test_deployment_cluster_id.py ----------

    @Test
    void registerInstanceForNamespace_requestedClusterId_passedToInstanceCreate() {
        // Given
        InstanceService instances = mock(InstanceService.class);
        when(instances.create(any())).thenAnswer(inv -> {
            CreateInstanceBody body = inv.getArgument(0);
            return Map.of("cluster_id", body.clusterId());
        });
        Service service = newService(instanceLookup(List.of()), DeploymentTestSupport.settings(), instances);

        // When
        Service.RegistrationResult result = service.registerInstanceForNamespace(registrationTask("cluster-mz"));

        // Then
        assertThat(result.instanceJid()).contains("cluster-mz");
        assertThat(result.note()).isEmpty();
        ArgumentCaptor<CreateInstanceBody> captor = ArgumentCaptor.forClass(CreateInstanceBody.class);
        verify(instances).create(captor.capture());
        assertThat(captor.getValue().clusterId()).isEqualTo("cluster-mz");
        assertThat(captor.getValue().clusterName()).isEqualTo("gateway");
        assertThat(captor.getValue().gatewayHost()).isEqualTo("http://jiuwenswarm-gateway.mz:19000");
        assertThat(captor.getValue().runtimeHost()).isEqualTo("http://jiuwenswarm-agent-runtime.mz:8091");
        assertThat(captor.getValue().createdBy()).isEqualTo("tester");
        assertThat(captor.getValue().data()).containsEntry("deploy_source", "manager-deploy")
            .containsEntry("deployment_id", "dp-1");
    }

    @Test
    void registerInstanceForNamespace_existingHostSameId_reused() {
        // Given
        InstanceService instances = mock(InstanceService.class);
        Service service = newService(instanceLookup(List.of(Map.of("cluster_id", "cluster-mz"))),
            DeploymentTestSupport.settings(), instances);

        // When
        Service.RegistrationResult result = service.registerInstanceForNamespace(registrationTask("cluster-mz"));

        // Then
        assertThat(result.instanceJid()).contains("cluster-mz");
        assertThat(result.note()).hasValueSatisfying(note -> assertThat(note).contains("跳过重复注册"));
        verify(instances, never()).create(any());
    }

    @Test
    void registerInstanceForNamespace_existingHostDifferentId_rejected() {
        // Given
        Service service = newService(instanceLookup(List.of(Map.of("cluster_id", "other-id"))),
            DeploymentTestSupport.settings(), mock(InstanceService.class));

        // When
        Service.RegistrationResult result = service.registerInstanceForNamespace(registrationTask("cluster-mz"));

        // Then
        assertThat(result.instanceJid()).isEmpty();
        assertThat(result.note()).hasValueSatisfying(note -> assertThat(note).contains("other-id", "cluster-mz"));
    }

    @Test
    void registerInstanceForNamespace_createRejected_returnsManualNote() {
        // Given
        InstanceService instances = mock(InstanceService.class);
        when(instances.create(any())).thenThrow(new IllegalArgumentException("gateway unreachable"));
        Service service = newService(instanceLookup(List.of()), DeploymentTestSupport.settings(), instances);

        // When
        Service.RegistrationResult result = service.registerInstanceForNamespace(registrationTask(""));

        // Then
        assertThat(result.instanceJid()).isEmpty();
        assertThat(result.note()).contains("部署成功但实例自动注册失败: gateway unreachable（可手工登记）");
    }

    // ---------- test_deployment_runner.py: reconcile_stale ----------

    @Test
    void reconcileStale_staleHeartbeat_interruptedFreshKept() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        OffsetDateTime now = OffsetDateTime.now(Clock.systemUTC());
        insertRunning(handler, "dp-stale", now, now.minusSeconds(600));
        insertRunning(handler, "dp-fresh", now, now);
        Service service = newService(handler, DeploymentTestSupport.settings(), mock(InstanceService.class));

        // When
        int interrupted = service.reconcileStale();

        // Then
        assertThat(interrupted).isEqualTo(1);
        Map<String, Object> stale = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-stale")).orElseThrow();
        Map<String, Object> fresh = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-fresh")).orElseThrow();
        assertThat(stale.get("status")).isEqualTo("interrupted");
        assertThat(String.valueOf(stale.get("error_summary"))).contains("重新发起");
        assertThat(fresh.get("status")).isEqualTo("running");
        handler.disconnect();
    }

    private static void insertRunning(DbHandler handler, String id, OffsetDateTime now, OffsetDateTime heartbeat) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("deployment_id", id);
        row.put("namespace", "ns-" + id);
        row.put("cluster_name", "x");
        row.put("deploy_mode", "full");
        row.put("status", "running");
        row.put("phase", "apply");
        row.put("created_by", "t");
        row.put("created_at", now);
        row.put("updated_at", now);
        row.put("started_at", now);
        row.put("heartbeat_at", heartbeat);
        handler.create(TASK_TABLE, row);
    }

    // ---------- test_deployment_runner.py: _execute_task ----------

    private static Map<String, Object> executorTask(DbHandler handler, String id, String action) {
        OffsetDateTime now = OffsetDateTime.now(Clock.systemUTC());
        insertRunning(handler, id, now, now);
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("AGENT_RUNTIME_DEPLOY_MODE", "full");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("namespace", "ns-run");
        params.put("cluster_name", "run-instance");
        params.put("deploy_mode", "full");
        if (action != null) {
            params.put("action", action);
        }
        params.put("env", env);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("deployment_id", id);
        task.put("namespace", "ns-run");
        task.put("cluster_name", "run-instance");
        task.put("deploy_mode", "full");
        task.put("params", params);
        task.put("defaults_snapshot", new LinkedHashMap<>());
        task.put("created_by", "tester");
        return task;
    }

    private static DeployRunner fakeRunner(DbHandler handler, String id, Map<String, Object> finalProgress) {
        DeployRunner runner = mock(DeployRunner.class);
        when(runner.run()).thenAnswer(inv -> {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "success");
            data.put("phase", "finished");
            data.put("exit_code", 0);
            data.put("error_summary", null);
            data.put("progress", finalProgress);
            data.put("finished_at", OffsetDateTime.now(Clock.systemUTC()));
            handler.update(TASK_TABLE, Map.of("deployment_id", id), data);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "success");
            result.put("exit_code", 0);
            result.put("error_summary", null);
            return result;
        });
        return runner;
    }

    @Test
    @SuppressWarnings("unchecked")
    void executeTask_successAndRegistration_preservesRunnerProgress() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        Service service = spy(newService(handler, DeploymentTestSupport.settings(), mock(InstanceService.class)));
        Map<String, Object> components = Map.of("redis", Map.of("state", "ok", "index", 2, "total", 5));
        Map<String, Object> finalProgress = new LinkedHashMap<>();
        finalProgress.put("components", components);
        finalProgress.put("log_truncated", false);
        Map<String, Object> task = executorTask(handler, "dp-exec-1", null);
        doReturn(fakeRunner(handler, "dp-exec-1", finalProgress)).when(service)
            .newRunner(any(), any(), any(), eq("up"));
        doNothing().when(service).ensureProductDatabases(any(), any());
        doReturn(new Service.RegistrationResult(Optional.of("jid-abc"), Optional.empty())).when(service)
            .registerInstanceForNamespace(any());

        // When
        service.executeTask(task);

        // Then
        Map<String, Object> row = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-exec-1")).orElseThrow();
        assertThat(row.get("status")).isEqualTo("success");
        assertThat(row.get("instance_jid")).isEqualTo("jid-abc");
        Map<String, Object> progress = (Map<String, Object>) row.get("progress");
        Map<String, Object> redis = (Map<String, Object>) ((Map<String, Object>) progress.get("components"))
            .get("redis");
        assertThat(redis).containsEntry("state", "ok");
        assertThat(progress.get("log_truncated")).isEqualTo(false);
        assertThat(progress).doesNotContainKey("auto_register");

        // Given: the registration fails -> note recorded, instance_jid empty
        Map<String, Object> task2 = executorTask(handler, "dp-exec-2", null);
        doReturn(fakeRunner(handler, "dp-exec-2", finalProgress)).when(service)
            .newRunner(any(), any(), any(), eq("up"));
        doReturn(new Service.RegistrationResult(Optional.empty(),
            Optional.of("部署成功但实例自动注册失败: 注册失败（可手工登记）"))).when(service)
            .registerInstanceForNamespace(any());

        // When
        service.executeTask(task2);

        // Then
        Map<String, Object> row2 = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-exec-2")).orElseThrow();
        assertThat(row2.get("status")).isEqualTo("success");
        assertThat(row2.get("instance_jid")).isNull();
        assertThat(String.valueOf(((Map<String, Object>) row2.get("progress")).get("auto_register")))
            .contains("注册失败");
        handler.disconnect();
    }

    @Test
    @SuppressWarnings("unchecked")
    void executeTask_registrationCrash_recordedAsNote() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        Service service = spy(newService(handler, DeploymentTestSupport.settings(), mock(InstanceService.class)));
        Map<String, Object> task = executorTask(handler, "dp-exec-crash", null);
        doReturn(fakeRunner(handler, "dp-exec-crash", new LinkedHashMap<>())).when(service)
            .newRunner(any(), any(), any(), any());
        doNothing().when(service).ensureProductDatabases(any(), any());
        doThrow(new IllegalStateException("db down")).when(service).registerInstanceForNamespace(any());

        // When
        service.executeTask(task);

        // Then
        Map<String, Object> row = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-exec-crash")).orElseThrow();
        assertThat(((Map<String, Object>) row.get("progress")).get("auto_register")).isEqualTo("实例自动注册异常: db down");
        assertThat(row.get("instance_jid")).isNull();
        handler.disconnect();
    }

    @Test
    @SuppressWarnings("unchecked")
    void executeTask_downAction_skipsDatabasesAndRegistration() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        Service service = spy(newService(handler, DeploymentTestSupport.settings(), mock(InstanceService.class)));
        Map<String, Object> task = executorTask(handler, "dp-exec-down", "down");
        doReturn(fakeRunner(handler, "dp-exec-down", Map.of("phases", Map.of("delete", "ok")))).when(service)
            .newRunner(any(), any(), any(), eq("down"));

        // When
        service.executeTask(task);

        // Then
        verify(service, never()).ensureProductDatabases(any(), any());
        verify(service, never()).registerInstanceForNamespace(any());
        Map<String, Object> row = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-exec-down")).orElseThrow();
        assertThat(row.get("status")).isEqualTo("success");
        assertThat(String.valueOf(((Map<String, Object>) row.get("progress")).get("undeploy"))).contains("卸载完成");
        assertThat(row.get("instance_jid")).isNull();
        handler.disconnect();
    }

    @Test
    void executeTask_preflightFails_taskFailedWithoutRunner() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        Service service = spy(newService(handler, DeploymentTestSupport.settings(), mock(InstanceService.class)));
        Map<String, Object> task = executorTask(handler, "dp-exec-pre", null);
        doThrow(new IllegalStateException("connection refused")).when(service).ensureProductDatabases(any(), any());

        // When
        service.executeTask(task);

        // Then
        verify(service, never()).newRunner(any(), any(), any(), any());
        Map<String, Object> row = handler.get(TASK_TABLE, Map.of("deployment_id", "dp-exec-pre")).orElseThrow();
        assertThat(row.get("status")).isEqualTo("failed");
        assertThat(row.get("phase")).isEqualTo("preflight");
        assertThat(row.get("error_summary")).isEqualTo("部署前置失败: connection refused");
        handler.disconnect();
    }

    // ---------- test_deployment_routers.py: test_defaults_sync_from_snapshot ----------

    @Test
    void syncDefaultsFromSnapshot_injectedSnapshot_overridesAllowedNonSensitiveKeys() {
        // Given
        SQLiteHandler handler = DeploymentTestSupport.openSqlite(tmp);
        Settings settings = DeploymentTestSupport.settings();
        when(settings.deployEnvSnapshot()).thenReturn("{\"GATEWAY_IMAGE\":\"swr.example/gw:16y\","
            + "\"MARIADB_ROOT_PASSWORD\":\"should-drop\",\"EVIL_KEY\":\"x\",\"DB_TYPE\":\"mysql\"}");
        Service service = newService(handler, settings, mock(InstanceService.class));
        DeploymentService deployments = DeploymentTestSupport.deploymentService(handler,
            DeploymentTestSupport.envBuilder(settings, Map.of()), DeploymentTestSupport.availableToolkit());

        // When
        int synced = service.syncDefaultsFromSnapshot();

        // Then: sensitive and non-allowed keys are dropped
        assertThat(synced).isEqualTo(2);
        Map<String, String> env = deployments.getDefaults();
        assertThat(env).containsEntry("GATEWAY_IMAGE", "swr.example/gw:16y").containsEntry("DB_TYPE", "mysql")
            .doesNotContainKeys("MARIADB_ROOT_PASSWORD", "EVIL_KEY");

        // Given: second sync follows the new version, operator keys are kept
        when(settings.deployEnvSnapshot()).thenReturn("{\"GATEWAY_IMAGE\":\"swr.example/gw:17y\"}");
        deployments.updateDefaults(Map.of("WEB_REPLICAS", "2"), "admin");

        // When
        service.syncDefaultsFromSnapshot();

        // Then
        Map<String, String> after = deployments.getDefaults();
        assertThat(after).containsEntry("GATEWAY_IMAGE", "swr.example/gw:17y").containsEntry("WEB_REPLICAS", "2");
        handler.disconnect();
    }

    @Test
    void syncDefaultsFromSnapshot_emptyOrInvalid_noop() {
        // Given
        Settings settings = DeploymentTestSupport.settings();
        DbHandler handler = mock(DbHandler.class);
        Service service = newService(handler, settings, mock(InstanceService.class));

        // When / Then
        when(settings.deployEnvSnapshot()).thenReturn("  ");
        assertThat(service.syncDefaultsFromSnapshot()).isZero();
        when(settings.deployEnvSnapshot()).thenReturn("{not json");
        assertThat(service.syncDefaultsFromSnapshot()).isZero();
        verify(handler, never()).update(any(), any(), any());
    }

    // ---------- row views ----------

    @Test
    @SuppressWarnings("unchecked")
    void rowToDict_paramsEnv_maskedAndDefaultsSnapshotHidden() {
        // Given
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("deployment_id", "dp-1");
        row.put("params", Map.of("env", Map.of("DB_PASSWORD", "secret", "GATEWAY_REPLICAS", "2")));
        row.put("defaults_snapshot", Map.of("DB_PASSWORD", "secret"));
        row.put("cancel_requested", 0);
        row.put("created_at", java.time.LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000));

        // When
        Map<String, Object> view = Service.rowToDict(row);

        // Then
        assertThat(view).doesNotContainKey("defaults_snapshot");
        assertThat(view.get("action")).isEqualTo("up");
        assertThat((Map<String, Object>) ((Map<String, Object>) view.get("params")).get("env"))
            .containsEntry("DB_PASSWORD", "******").containsEntry("GATEWAY_REPLICAS", "2");
        assertThat(view.get("cancel_requested")).isEqualTo(false);
        assertThat(view.get("created_at")).isEqualTo("2026-01-02T03:04:05.123456Z");
        assertThat(view.get("finished_at")).isNull();
        assertThat(view.get("progress")).isEqualTo(Map.of());
        assertThat(Service.summaryOf(view)).containsOnlyKeys("deployment_id", "action", "namespace", "cluster_name",
            "deploy_mode", "status", "phase", "instance_jid", "error_summary", "created_by", "created_at",
            "started_at", "finished_at");
    }
}
