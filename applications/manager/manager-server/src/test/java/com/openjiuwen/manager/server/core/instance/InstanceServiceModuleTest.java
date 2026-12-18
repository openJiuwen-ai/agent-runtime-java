/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.module;
import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.instance.InstanceTestSupport.MemoryDbHandler;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.core.quota.QuotaPolicySyncResult;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Tests of {@link InstanceServiceModule}. Ports tests/unit_tests/manager/test_cluster_id_config.py,
 * test_cluster_identity_push.py (module functions), test_gateway_online_full_sync.py,
 * test_runtime_online_full_sync.py and test_log_masking_bootstrap.py.
 *
 * @since 2026-12-18
 */
class InstanceServiceModuleTest {
    private static final String TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();

    // ------------------------------------------------------------------ test_cluster_id_config.py

    @Test
    void normalizeRequestedClusterId_uuidAndShortId_accepted() {
        // Given / When / Then
        assertThat(InstanceServiceModule.normalizeRequestedClusterId("e0890df1-8409-4cda-a605-25082987f157"))
                .isEqualTo("e0890df1-8409-4cda-a605-25082987f157");
        assertThat(InstanceServiceModule.normalizeRequestedClusterId(" gateway ")).isEqualTo("gateway");
    }

    @Test
    void normalizeRequestedClusterId_blankSlashOverlong_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> InstanceServiceModule.normalizeRequestedClusterId("  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InstanceServiceModule.normalizeRequestedClusterId("a/b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InstanceServiceModule.normalizeRequestedClusterId("a".repeat(65)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cluster_id must be 1-64 characters of letters, digits, '_' or '-'");
    }

    @Test
    void resolveClusterId_requestedFree_used() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.empty());

        // When / Then
        assertThat(module().resolveClusterId(handler, "cluster-mz")).isEqualTo("cluster-mz");
    }

    @Test
    void resolveClusterId_requestedTaken_throwsAlreadyExists() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        handler.put(TABLE, row("cluster_id", "cluster-mz"));

        // When / Then
        assertThatThrownBy(() -> module().resolveClusterId(handler, "cluster-mz"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already exists");
    }

    @Test
    void createInstanceRow_insertConflict_raisesAlreadyExists() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.create(anyString(), anyMap())).thenThrow(new DataIntegrityViolationException("duplicate key"));

        // When / Then
        assertThatThrownBy(() -> module().createInstanceRow(handler,
                row("cluster_id", "cluster-mz", "cluster_name", "mz")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cluster_id already exists: cluster-mz");
    }

    @Test
    void createInstanceRow_explicitNone_keptLikeSetdefault() {
        // Given: Python dict.setdefault keeps an explicit None
        DbHandler handler = mock(DbHandler.class);
        ArgumentCaptor<Map<String, Object>> payload = captor();
        when(handler.create(anyString(), payload.capture())).thenReturn(Map.of());

        // When
        module().createInstanceRow(handler, row("cluster_id", "c1", "description", null, "space_id", null));

        // Then
        assertThat(payload.getValue()).containsEntry("space_id", null).containsEntry("namespace", "default")
                .containsEntry("gateway_status", "pending").containsEntry("user_web_host", "")
                .containsEntry("runtime_last_alive", null);
    }

    @Test
    void resolveClusterId_omitted_generated() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        InstanceServiceModule module = spy(module());
        doReturn("generated-id").when(module).generateUniqueClusterId(handler);

        // When / Then
        assertThat(module.resolveClusterId(handler, null)).isEqualTo("generated-id");
        assertThat(module.resolveClusterId(handler, "  ")).isEqualTo("generated-id");
    }

    // ------------------------------------------------------------------ test_cluster_identity_push.py

    private static MemoryDbHandler store(Map<String, Object> data) {
        MemoryDbHandler handler = new MemoryDbHandler();
        handler.put(TABLE, row("cluster_id", "id-1", "data", data));
        return handler;
    }

    private static Object storedData(MemoryDbHandler handler) {
        return handler.tables.get(TABLE).get(0).get("data");
    }

    private static InstanceServiceModule moduleWithPush(ClusterIdentity identity) {
        return module(null, null, null, null, identity, null);
    }

    @Test
    void pushClusterIdentity_transientFailure_marksRetry() {
        // Given
        ClusterIdentity identity = mock(ClusterIdentity.class);
        when(identity.pushClusterIdentityToGateway(any(), eq("id-1"))).thenThrow(new IllegalArgumentException(
                "gateway HTTP push failed cluster_id='id-1' url=http://gw: timed out"));
        MemoryDbHandler handler = store(new LinkedHashMap<>(Map.of("keep", 1)));

        // When
        moduleWithPush(identity).pushClusterIdentity(handler, "id-1");

        // Then
        assertThat(storedData(handler)).isEqualTo(Map.of("keep", 1, "cluster_identity_push_pending", true));
        assertThat(handler.updates).containsExactly(Map.of("data", storedData(handler)));
    }

    @Test
    void pushClusterIdentity_gateway5xx_marksRetry() {
        // Given
        ClusterIdentity identity = mock(ClusterIdentity.class);
        when(identity.pushClusterIdentityToGateway(any(), eq("id-1"))).thenThrow(
                new IllegalArgumentException("gateway HTTP push rejected status=503 detail='unavailable'"));
        MemoryDbHandler handler = store(null);

        // When
        moduleWithPush(identity).pushClusterIdentity(handler, "id-1");

        // Then
        assertThat(storedData(handler)).isEqualTo(Map.of("cluster_identity_push_pending", true));
    }

    @Test
    void pushClusterIdentity_missingEndpoint_doesNotMarkRetry() {
        // Given
        ClusterIdentity identity = mock(ClusterIdentity.class);
        when(identity.pushClusterIdentityToGateway(any(), eq("id-1"))).thenThrow(
                new IllegalArgumentException("gateway HTTP push rejected status=404 detail='missing'"));
        MemoryDbHandler handler = store(new LinkedHashMap<>(Map.of("keep", 1)));

        // When
        moduleWithPush(identity).pushClusterIdentity(handler, "id-1");

        // Then
        assertThat(handler.updates).isEmpty();
        assertThat(storedData(handler)).isEqualTo(Map.of("keep", 1));
    }

    @Test
    void pushClusterIdentity_missingEndpoint_clearsPendingMarker() {
        // Given
        ClusterIdentity identity = mock(ClusterIdentity.class);
        when(identity.pushClusterIdentityToGateway(any(), eq("id-1"))).thenThrow(
                new IllegalArgumentException("gateway HTTP push rejected status=404 detail='missing'"));
        MemoryDbHandler handler = store(new LinkedHashMap<>(Map.of("keep", 1, "cluster_identity_push_pending",
                true)));

        // When
        moduleWithPush(identity).pushClusterIdentity(handler, "id-1");

        // Then
        assertThat(storedData(handler)).isEqualTo(Map.of("keep", 1));
    }

    @Test
    void pushClusterIdentity_success_clearsPendingMarker() {
        // Given
        ClusterIdentity identity = mock(ClusterIdentity.class);
        when(identity.pushClusterIdentityToGateway(any(), eq("id-1"))).thenReturn(Map.of("success_flag", true));
        MemoryDbHandler handler = store(new LinkedHashMap<>(Map.of("keep", 1, "cluster_identity_push_pending",
                true)));

        // When
        moduleWithPush(identity).pushClusterIdentity(handler, "id-1");

        // Then
        assertThat(storedData(handler)).isEqualTo(Map.of("keep", 1));
    }

    @Test
    void applyHealthProbeResult_gatewayMarkerSet_retriesPushOnlyThen() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        InstanceServiceModule module = spy(module());
        doNothing().when(module).maybeFullSyncGatewayOnOnline(any(), anyString(), any());
        doNothing().when(module).pushClusterIdentity(any(), anyString());
        doReturn(Optional.of(row("gateway_status", "online", "runtime_status", "online",
                "data", Map.of("cluster_identity_push_pending", true))))
                .when(module).getInstanceRow(handler, "id-1");

        // When / Then: the marker triggers one retry
        assertThat(module.applyHealthProbeResult(handler, "id-1", "gateway", true)).isTrue();
        verify(module, times(1)).pushClusterIdentity(handler, "id-1");
        verify(module, times(1)).maybeFullSyncGatewayOnOnline(handler, "id-1", "online");

        // Given an idle row
        doReturn(Optional.of(row("gateway_status", "online", "data", Map.of("keep", 1))))
                .when(module).getInstanceRow(handler, "id-1");

        // When / Then: no further retry
        assertThat(module.applyHealthProbeResult(handler, "id-1", "gateway", true)).isTrue();
        verify(module, times(1)).pushClusterIdentity(handler, "id-1");
    }

    @Test
    void applyHealthProbeResult_runtimeSide_doesNotRetryClusterIdentity() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        InstanceServiceModule module = spy(module());
        doNothing().when(module).maybeFullSyncRuntimeOnOnline(any(), anyString(), any());
        doReturn(Optional.of(row("runtime_status", "online", "data", Map.of("cluster_identity_push_pending", true))))
                .when(module).getInstanceRow(handler, "id-1");

        // When / Then
        assertThat(module.applyHealthProbeResult(handler, "id-1", "runtime", true)).isTrue();
        verify(module, never()).pushClusterIdentity(any(), anyString());
    }

    @Test
    void applyHealthProbeResult_deadOnlineSide_marksOfflineAndDeadPendingUnchanged() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        handler.put(TABLE, row("cluster_id", "on", "gateway_status", "online"));
        handler.put(TABLE, row("cluster_id", "pend", "gateway_status", "pending"));
        InstanceServiceModule module = module();

        // When
        boolean changedOnline = module.applyHealthProbeResult(handler, "on", "gateway", false);
        boolean changedPending = module.applyHealthProbeResult(handler, "pend", "gateway", false);

        // Then
        assertThat(changedOnline).isTrue();
        assertThat(changedPending).isFalse();
        assertThat(handler.tables.get(TABLE).get(0)).containsEntry("gateway_status", "offline")
                .containsEntry("updated_by", "health-probe");
        assertThat(handler.tables.get(TABLE).get(1)).containsEntry("gateway_status", "pending");
    }

    @Test
    void applyHealthProbeResult_unknownServiceType_raises() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        handler.put(TABLE, row("cluster_id", "c1", "gateway_status", "online"));

        // When / Then
        assertThatThrownBy(() -> module().applyHealthProbeResult(handler, "c1", "web", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unsupported service_type: 'web'");
    }

    // ------------------------------------------------------------------ test_gateway_online_full_sync.py

    @Test
    void maybeFullSyncGatewayOnOnline_alreadyOnline_skips() {
        // Given
        InstanceDataLifecycle lifecycle = mock(InstanceDataLifecycle.class);
        InstanceServiceModule module = module(null, mock(Endpoint.class), lifecycle);

        // When
        module.maybeFullSyncGatewayOnOnline(mock(DbHandler.class), "jid-1", "online");

        // Then
        verify(lifecycle, never()).syncDataToGatewayOnRegister(any(), anyString());
    }

    @Test
    void maybeFullSyncGatewayOnOnline_pendingToOnline_syncs() {
        // Given
        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.requireGatewayEndpoint("jid-1")).thenReturn("http://gw:8080");
        InstanceDataLifecycle lifecycle = mock(InstanceDataLifecycle.class);
        when(lifecycle.syncDataToGatewayOnRegister(any(), anyString())).thenReturn(Map.of("ok", true));
        DbHandler handler = mock(DbHandler.class);

        // When
        module(null, endpoint, lifecycle).maybeFullSyncGatewayOnOnline(handler, "jid-1", "pending");

        // Then
        verify(lifecycle).syncDataToGatewayOnRegister(handler, "jid-1");
    }

    @Test
    void maybeFullSyncGatewayOnOnline_offlineToOnline_syncs() {
        // Given
        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.requireGatewayEndpoint("jid-1")).thenReturn("http://gw:8080");
        InstanceDataLifecycle lifecycle = mock(InstanceDataLifecycle.class);
        when(lifecycle.syncDataToGatewayOnRegister(any(), anyString())).thenReturn(Map.of("ok", true));

        // When
        module(null, endpoint, lifecycle).maybeFullSyncGatewayOnOnline(mock(DbHandler.class), "jid-1", "offline");

        // Then
        verify(lifecycle, times(1)).syncDataToGatewayOnRegister(any(), eq("jid-1"));
    }

    @Test
    void maybeFullSyncGatewayOnOnline_noGatewayHost_skips() {
        // Given
        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.requireGatewayEndpoint("jid-1")).thenThrow(new IllegalArgumentException("no gateway_host"));
        InstanceDataLifecycle lifecycle = mock(InstanceDataLifecycle.class);

        // When
        module(null, endpoint, lifecycle).maybeFullSyncGatewayOnOnline(mock(DbHandler.class), "jid-1", "offline");

        // Then
        verify(lifecycle, never()).syncDataToGatewayOnRegister(any(), anyString());
    }

    @Test
    void quotaSyncPartiallyFailed_typedResultWithFailures_detected() {
        // Given: the quota sync returns QuotaPolicySyncResult records (Python TypedDict)
        Map<String, Object> failed = Map.of("quota_policy", new QuotaPolicySyncResult(1, List.of("p1")));
        Map<String, Object> clean = Map.of("quota_policy", new QuotaPolicySyncResult(2, List.of()));

        // When / Then
        assertThat(InstanceServiceModule.quotaSyncPartiallyFailed(failed)).isTrue();
        assertThat(InstanceServiceModule.quotaSyncPartiallyFailed(clean)).isFalse();
        assertThat(InstanceServiceModule.quotaSyncPartiallyFailed(
                Map.of("t", Map.of("failed_policy_ids", List.of("x"))))).isTrue();
        assertThat(InstanceServiceModule.quotaSyncPartiallyFailed(null)).isFalse();
    }

    // ------------------------------------------------------------------ test_runtime_online_full_sync.py

    @Test
    void maybeFullSyncRuntimeOnOnline_alreadyOnline_skips() {
        // Given
        RuntimeConfigSync sync = mock(RuntimeConfigSync.class);

        // When
        module(null, null, null, sync).maybeFullSyncRuntimeOnOnline(mock(DbHandler.class), "jid-1", "online");

        // Then
        verify(sync, never()).syncRuntimeConfig(any(), anyString());
    }

    @Test
    void maybeFullSyncRuntimeOnOnline_pendingToOnline_syncs() {
        // Given
        RuntimeConfigSync sync = mock(RuntimeConfigSync.class);
        when(sync.syncRuntimeConfig(any(), anyString())).thenReturn(Map.of("ok", true));
        DbHandler handler = mock(DbHandler.class);

        // When
        module(null, null, null, sync).maybeFullSyncRuntimeOnOnline(handler, "jid-1", "pending");

        // Then
        verify(sync).syncRuntimeConfig(handler, "jid-1");
    }

    @Test
    void maybeFullSyncRuntimeOnOnline_offlineToOnline_syncs() {
        // Given
        RuntimeConfigSync sync = mock(RuntimeConfigSync.class);
        when(sync.syncRuntimeConfig(any(), anyString())).thenReturn(Map.of("ok", true));

        // When
        module(null, null, null, sync).maybeFullSyncRuntimeOnOnline(mock(DbHandler.class), "jid-1", "offline");

        // Then
        verify(sync, times(1)).syncRuntimeConfig(any(), eq("jid-1"));
    }

    @Test
    void maybeFullSyncRuntimeOnOnline_endpointMissing_callsOnce() {
        // Given
        RuntimeConfigSync sync = mock(RuntimeConfigSync.class);
        when(sync.syncRuntimeConfig(any(), anyString())).thenReturn(Map.of("skipped", true));
        DbHandler handler = mock(DbHandler.class);

        // When
        module(null, null, null, sync).maybeFullSyncRuntimeOnOnline(handler, "jid-1", "offline");

        // Then
        verify(sync, times(1)).syncRuntimeConfig(handler, "jid-1");
    }

    @Test
    void maybeFullSyncRuntimeOnOnline_failure_doesNotRaise() {
        // Given
        RuntimeConfigSync sync = mock(RuntimeConfigSync.class);
        when(sync.syncRuntimeConfig(any(), anyString())).thenThrow(new IllegalStateException("boom"));

        // When / Then
        assertThatCode(() -> module(null, null, null, sync)
                .maybeFullSyncRuntimeOnOnline(mock(DbHandler.class), "jid-1", "offline"))
                .doesNotThrowAnyException();
    }

    @Test
    void applyHealthProbeResult_runtimeOffline_triggersRuntimeFullSync() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        InstanceServiceModule module = spy(module());
        doReturn(Optional.of(row("runtime_status", "offline"))).when(module).getInstanceRow(handler, "jid-1");
        doNothing().when(module).maybeFullSyncRuntimeOnOnline(any(), anyString(), any());

        // When
        boolean ok = module.applyHealthProbeResult(handler, "jid-1", "runtime", true);

        // Then
        assertThat(ok).isTrue();
        verify(module).maybeFullSyncRuntimeOnOnline(handler, "jid-1", "offline");
    }

    // ------------------------------------------------------------------ test_log_masking_bootstrap.py

    @Test
    void isLogMaskingSeeded_flagInData_true() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.of(row("data", Map.of("log_masking_seeded",
                true))));

        // When / Then
        assertThat(module().isLogMaskingSeeded(handler, "sp-abc")).isTrue();
        verify(handler, times(1)).get(anyString(), anyMap());
    }

    @Test
    void bootstrapGatewayLogMasking_alreadySeeded_skipsSeed() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.of(row("data", Map.of("log_masking_seeded",
                true))));
        LogMaskingRule rules = mock(LogMaskingRule.class);
        when(rules.pushLogMaskingRulesSyncToGateway(any(), anyString())).thenReturn(Map.of("success_flag", true));
        InstanceServiceModule module = spy(module(rules));

        // When
        module.bootstrapGatewayLogMasking(handler, "sp-abc");

        // Then
        verify(rules, never()).seedBuiltinLogMaskingRules(any(), anyString());
        verify(rules).pushLogMaskingRulesSyncToGateway(handler, "sp-abc");
        verify(module, never()).mergeInstanceData(any(), anyString(), anyMap());
    }

    @Test
    void bootstrapGatewayLogMasking_notSeeded_seedsOnceAndSetsFlag() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.of(row("data", null)));
        LogMaskingRule rules = mock(LogMaskingRule.class);
        when(rules.seedBuiltinLogMaskingRules(any(), anyString())).thenReturn(3);
        when(rules.pushLogMaskingRulesSyncToGateway(any(), anyString())).thenReturn(Map.of("success_flag", true));
        InstanceServiceModule module = spy(module(rules));
        doReturn(Optional.empty()).when(module).mergeInstanceData(any(), anyString(), anyMap());

        // When
        module.bootstrapGatewayLogMasking(handler, "sp-new");

        // Then
        verify(rules).seedBuiltinLogMaskingRules(handler, "sp-new");
        verify(module).mergeInstanceData(handler, "sp-new", Map.of("log_masking_seeded", true));
    }

    @Test
    void mergeInstanceData_patch_mergedIntoExistingData() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.of(row("data",
                Map.of("gateway_version", "1.0", "user_web_host", "retired"))));
        ArgumentCaptor<Map<String, Object>> updates = captor();
        when(handler.update(anyString(), anyMap(), updates.capture())).thenReturn(Optional.of(Map.of()));

        // When
        module().mergeInstanceData(handler, "sp-x", Map.of("log_masking_seeded", true));

        // Then
        verify(handler, times(1)).update(anyString(), anyMap(), anyMap());
        assertThat(updates.getValue().get("data"))
                .isEqualTo(Map.of("gateway_version", "1.0", "log_masking_seeded", true));
        assertThat(updates.getValue()).containsEntry("updated_by", "system").containsKey("updated_at");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> captor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
