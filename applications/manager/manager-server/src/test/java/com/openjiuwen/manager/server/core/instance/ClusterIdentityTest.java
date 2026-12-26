/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link ClusterIdentity}. Ports the cluster_identity cases of
 * tests/unit_tests/manager/test_cluster_identity_push.py.
 *
 * @since 2026-12-18
 */
class ClusterIdentityTest {
    @Test
    void clusterIdentityBody_instanceRow_returnsThreeFields() {
        // Given
        Map<String, Object> row = row("cluster_id", "e0890df1-8409-4cda-a605-25082987f157",
                "cluster_name", "gateway", "namespace", "mz");

        // When / Then
        assertThat(ClusterIdentity.clusterIdentityBody(row)).containsExactly(
                Map.entry("cluster_id", "e0890df1-8409-4cda-a605-25082987f157"),
                Map.entry("cluster_name", "gateway"),
                Map.entry("namespace", "mz"));
    }

    @Test
    void clusterIdentityBody_blankNamespace_defaults() {
        // Given / When / Then
        assertThat(ClusterIdentity.clusterIdentityBody(row("cluster_id", "id-1", "cluster_name", "n",
                "namespace", "  "))).containsEntry("namespace", "default");
    }

    @Test
    void pushClusterIdentityToGateway_existingRow_putsIdentity() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.of(row("cluster_id", "id-1",
                "cluster_name", "gateway", "namespace", "mz")));
        Client client = mock(Client.class);
        when(client.gatewayRequest(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Map.of("success_flag", true));

        // When
        Map<String, Object> result = new ClusterIdentity(client).pushClusterIdentityToGateway(handler, "id-1");

        // Then
        assertThat(result).isEqualTo(Map.of("success_flag", true));
        verify(handler).get(InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName(), Map.of("cluster_id", "id-1"));
        verify(client).gatewayRequest("id-1", "PUT", "/api/v1/cluster-identity",
                Map.of("cluster_id", "id-1", "cluster_name", "gateway", "namespace", "mz"));
    }

    @Test
    void pushClusterIdentityToGateway_missingInstance_skipsPush() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(anyString(), anyMap())).thenReturn(Optional.empty());
        Client client = mock(Client.class);

        // When
        Map<String, Object> result = new ClusterIdentity(client).pushClusterIdentityToGateway(handler, "id-1");

        // Then
        assertThat(result.get("result")).isEqualTo(Map.of("synced", false));
        assertThat(result).containsEntry("success_flag", true).containsEntry("transport", "http");
        verify(client, never()).gatewayRequest(anyString(), anyString(), anyString(), any());
    }
}
