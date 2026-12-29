/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.managerconfigpush;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule.InstanceRows;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule.InstanceRowsFilter;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of tests/unit_tests/manager/test_runtime_config_sync_link.py plus the gateway-side and
 * {@code list_reachable_cluster_ids} behaviour of manager_server/manager_config_push/endpoint.py.
 *
 * @since 2026-12-18
 */
class EndpointTest {
    private DbHandler handler;

    private InstanceServiceModule instances;

    private Endpoint endpoint;

    @BeforeEach
    void setUp() {
        handler = mock(DbHandler.class);
        Db db = mock(Db.class);
        when(db.getDbHandler()).thenReturn(handler);
        instances = mock(InstanceServiceModule.class);
        when(instances.getInstanceRow(eq(handler), anyString())).thenReturn(Optional.empty());
        endpoint = new Endpoint(db, instances);
    }

    private static Map<String, Object> row(String clusterId, Object gatewayHost, Object runtimeHost) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", clusterId);
        row.put("gateway_host", gatewayHost);
        row.put("runtime_host", runtimeHost);
        return row;
    }

    @Test
    void requireRuntimeEndpoint_instanceRow_stripsTrailingSlash() {
        // Given
        when(instances.getInstanceRow(handler, "jid-a"))
                .thenReturn(Optional.of(row("jid-a", null, " https://runtime-a:8091/ ")));

        // When / Then
        assertThat(endpoint.requireRuntimeEndpoint("jid-a")).isEqualTo("https://runtime-a:8091");
    }

    @Test
    void requireRuntimeEndpoint_missingInstance_raisesInstanceNotFound() {
        // Given / When / Then
        assertThatThrownBy(() -> endpoint.requireRuntimeEndpoint("missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("instance not found: 'missing'");
    }

    @Test
    void requireRuntimeEndpoint_noRuntimeHost_raisesHint() {
        // Given
        when(instances.getInstanceRow(handler, "jid-a")).thenReturn(Optional.of(row("jid-a", "http://gw", "/")));

        // When / Then
        assertThatThrownBy(() -> endpoint.requireRuntimeEndpoint("jid-a"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("no runtime_host for cluster_id='jid-a'; set runtime_host on the instance");
    }

    @Test
    void requireGatewayEndpoint_rowWithAndWithoutHost_resolvesOrRaises() {
        // Given
        when(instances.getInstanceRow(handler, "jid-a")).thenReturn(Optional.of(row("jid-a", "http://gw:8188//",
                null)));
        when(instances.getInstanceRow(handler, "jid-b")).thenReturn(Optional.of(row("jid-b", "", null)));

        // When / Then
        assertThat(endpoint.requireGatewayEndpoint("jid-a")).isEqualTo("http://gw:8188");
        assertThatThrownBy(() -> endpoint.requireGatewayEndpoint("jid-b"))
                .hasMessage("no gateway_host for cluster_id='jid-b'; set gateway_host on the instance");
        assertThatThrownBy(() -> endpoint.requireGatewayEndpoint("missing"))
                .hasMessage("instance not found: 'missing'");
    }

    @Test
    void listReachableClusterIds_onlineRows_keepsThoseWithGatewayHost() {
        // Given
        InstanceRowsFilter filter = new InstanceRowsFilter("online", null, 0, 10_000, null, null);
        when(instances.listInstanceRows(handler, filter)).thenReturn(new InstanceRows(List.of(
                row("jid-a", "http://gw-a", null),
                row("jid-b", null, "http://rt-b"),
                row(" ", "http://gw-c", null),
                row("jid-d", "http://gw-d/", null)), 4));

        // When
        List<String> ids = endpoint.listReachableClusterIds();

        // Then
        assertThat(ids).containsExactly("jid-a", "jid-d");
        verify(instances).listInstanceRows(handler, filter);
    }
}
