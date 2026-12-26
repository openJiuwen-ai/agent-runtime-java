/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.module;
import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.provider;
import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instance.InstanceTestSupport.MemoryDbHandler;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.schemas.CreateInstanceBody;
import com.openjiuwen.manager.server.schemas.InstanceDetail;
import com.openjiuwen.manager.server.schemas.InstanceUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests of {@link InstanceService}. Ports {@code test_data_update_keeps_marker_out_of_the_response}
 * (tests/unit_tests/manager/test_cluster_identity_push.py) and
 * {@code test_offline_instance_create_update_persist_with_pending_health} (test_local_offline_mode.py).
 *
 * @since 2026-12-18
 */
class InstanceServiceTest {
    private static final String TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private static DevMode devMode(boolean offline) {
        DevMode devMode = mock(DevMode.class);
        when(devMode.offlineDevEnabled()).thenReturn(offline);
        return devMode;
    }

    @Test
    void update_dataWithClientMarker_keepsServerMarkerOutOfResponse() {
        // Given: an instance whose identity push is pending
        MemoryDbHandler handler = new MemoryDbHandler();
        handler.put(TABLE, row("cluster_id", "id-1", "cluster_name", "old", "description", "",
                "namespace", "default", "space_id", "default", "gateway_host", "http://gw",
                "gateway_status", "online", "gateway_last_alive", null, "runtime_host", "http://rt",
                "runtime_status", "online", "runtime_last_alive", null, "created_at", null, "updated_at", null,
                "created_by", "system", "updated_by", "api",
                "data", new LinkedHashMap<>(Map.of("cluster_identity_push_pending", true, "keep", 1))));
        DevMode devMode = devMode(false);
        InstanceService service = new InstanceService(handler, module(), devMode, new ConfigHostProbe(devMode),
                provider(mock(RuntimeIdentity.class)), provider(mock(InstanceDataLifecycle.class)));
        InstanceUpdateBody body = new InstanceUpdateBody();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("keep", 1);
        data.put("extra", 2);
        data.put("cluster_identity_push_pending", false);
        body.setData(data);

        // When
        Optional<InstanceDetail> detail = service.update("id-1", body);

        // Then
        @SuppressWarnings("unchecked")
        Map<String, Object> stored = (Map<String, Object>) handler.tables.get(TABLE).get(0).get("data");
        assertThat(stored).containsEntry("cluster_identity_push_pending", true).containsEntry("extra", 2);
        assertThat(detail).isPresent();
        assertThat(detail.get().data()).isEqualTo(Map.of("keep", 1, "extra", 2));
    }

    @Test
    void createAndUpdate_offlineMode_persistWithPendingHealth() {
        // Given: offline development mode with a real SQLite store
        DbHandler handler = InstanceTestSupport.openSqlite(tmp);
        DevMode devMode = devMode(true);
        RuntimeIdentity runtimeIdentity = mock(RuntimeIdentity.class);
        InstanceServiceModule module = spy(module());
        InstanceService service = new InstanceService(handler, module, devMode, new ConfigHostProbe(devMode),
                provider(runtimeIdentity), provider(mock(InstanceDataLifecycle.class)));

        // When
        Map<String, Object> created = service.create(new CreateInstanceBody(null, "Offline integration cluster",
                "manager API unit test instance", "default", "default", "ut-tester",
                "http://gw.local-dev.invalid:19000", "http://rt.local-dev.invalid:8091", null));
        String jid = (String) created.get("cluster_id");
        InstanceUpdateBody update = new InstanceUpdateBody();
        update.setGatewayHost("http://gw-updated.local-dev.invalid:19000");
        update.setDescription("saved offline");
        Optional<InstanceDetail> updated = service.update(jid, update);

        // Then
        assertThat(created).containsEntry("gateway_status", "pending").containsEntry("runtime_status", "pending");
        assertThat(updated).isPresent();
        Map<String, Object> stored = handler.get(TABLE, Map.of("cluster_id", jid)).orElseThrow();
        assertThat(stored).containsEntry("gateway_host", "http://gw-updated.local-dev.invalid:19000")
                .containsEntry("description", "saved offline")
                .containsEntry("gateway_status", "pending").containsEntry("runtime_status", "pending");
        assertThat(stored.get("gateway_last_alive")).isNull();
        assertThat(stored.get("runtime_last_alive")).isNull();
        verify(runtimeIdentity, never()).fetchRuntimeIdentityFromHealth(anyString());
        verify(module, never()).applyHealthProbeResult(any(), anyString(), anyString(), anyBoolean());
    }

    @Test
    void create_missingHostAfterNormalisation_raisesRequired() {
        // Given
        DevMode devMode = devMode(true);
        InstanceService service = new InstanceService(new MemoryDbHandler(), module(), devMode,
                new ConfigHostProbe(devMode), provider(mock(RuntimeIdentity.class)),
                provider(mock(InstanceDataLifecycle.class)));

        // When / Then
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.create(new CreateInstanceBody(null, "c",
                null, null, null, null, " / ", "http://rt:1", null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("gateway_host is required");
    }
}
