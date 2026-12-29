/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.provider;
import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.ComponentInventory;
import com.openjiuwen.manager.server.infrastructure.K8sInventory;
import com.openjiuwen.manager.server.infrastructure.NamespaceInventory;
import com.openjiuwen.manager.server.infrastructure.PodInventoryItem;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link ComponentStatus}. Ports tests/unit_tests/manager/test_component_status.py (the
 * {@code format_cpu_millicores}/{@code format_memory_mib} case belongs to infrastructure/k8s_inventory). The Python
 * test patches {@code runtime_probe_enabled} to True; the Java check reads {@code AGENT_RUNTIME_DEPLOY_MODE}, which
 * is unset in the test environment.
 *
 * @since 2026-12-18
 */
class ComponentStatusTest {
    private static PodInventoryItem pod(String name, boolean ready, int restarts, String cpu, String memory) {
        return new PodInventoryItem(name, "Running", ready, restarts, null, cpu, memory, null, null);
    }

    private static ComponentInventory component(String type, PodInventoryItem... pods) {
        ComponentInventory inv = new ComponentInventory(type, null, null);
        inv.pods().addAll(List.of(pods));
        return inv;
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildComponentStatus_agentserverPartlyReady_aggregatesPending() {
        // Given
        InstanceServiceModule module = mock(InstanceServiceModule.class);
        when(module.getInstanceRow(any(), anyString())).thenReturn(Optional.of(row("cluster_id", "jc-1",
                "namespace", "wx", "gateway_host", "http://gw:19000", "runtime_host", "http://rt:8091",
                "gateway_status", "online", "gateway_last_alive", null, "runtime_status", "online",
                "runtime_last_alive", null)));
        K8sInventory k8s = mock(K8sInventory.class);
        when(k8s.listComponentInventory("wx")).thenReturn(new NamespaceInventory("wx", List.of(
                component("gateway", pod("jiuwenswarm-gateway-a", true, 0, "120m", "256Mi")),
                component("runtime", pod("jiuwenswarm-agent-runtime-a", true, 1, "80m", "512Mi")),
                component("agentserver", pod("jiuwenswarm-agentserver-0", true, 0, "200m", "1.0Gi"),
                        pod("jiuwenswarm-agentserver-1", false, 2, "10m", "64Mi"))), null));

        // When
        Optional<Map<String, Object>> data = new ComponentStatus(provider(module), k8s)
                .buildComponentStatus(mock(DbHandler.class), "jc-1");

        // Then
        assertThat(data).isPresent();
        assertThat(data.get()).containsEntry("namespace", "wx").containsEntry("cluster_id", "jc-1")
                .containsEntry("gateway_host", "http://gw:19000");
        Map<String, Map<String, Object>> byType = new HashMap<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) data.get().get("components")) {
            byType.put((String) item.get("type"), item);
        }
        assertThat(byType.get("gateway")).containsEntry("status", "online");
        assertThat(byType.get("runtime")).containsEntry("status", "online");
        assertThat(byType.get("agentserver")).containsEntry("status", "pending").containsEntry("last_alive", null);
        assertThat((List<?>) byType.get("agentserver").get("pods")).hasSize(2);
        assertThat(((List<Map<String, Object>>) byType.get("gateway").get("pods")).get(0))
                .containsEntry("cpu", "120m");
    }

    @Test
    void buildComponentStatus_k8sError_agentserverUnknown() {
        // Given
        InstanceServiceModule module = mock(InstanceServiceModule.class);
        when(module.getInstanceRow(any(), anyString())).thenReturn(Optional.of(row("cluster_id", "jc-1",
                "namespace", null, "gateway_status", null)));
        K8sInventory k8s = mock(K8sInventory.class);
        when(k8s.listComponentInventory("default")).thenReturn(new NamespaceInventory("default", List.of(),
                "k8s unavailable"));

        // When
        Map<String, Object> data = new ComponentStatus(provider(module), k8s)
                .buildComponentStatus(mock(DbHandler.class), "jc-1").orElseThrow();

        // Then
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> components = (List<Map<String, Object>>) data.get("components");
        assertThat(components).extracting(c -> c.get("type")).containsExactly("gateway", "runtime", "agentserver");
        assertThat(components.get(0)).containsEntry("status", "pending").containsEntry("pods_error",
                "k8s unavailable");
        assertThat(components.get(2)).containsEntry("status", "unknown");
        assertThat(data).containsEntry("k8s_error", "k8s unavailable").containsEntry("gateway_host", "");
    }

    @Test
    void buildComponentStatus_missingInstance_empty() {
        // Given
        InstanceServiceModule module = mock(InstanceServiceModule.class);
        when(module.getInstanceRow(any(), anyString())).thenReturn(Optional.empty());

        // When / Then
        assertThat(new ComponentStatus(provider(module), mock(K8sInventory.class))
                .buildComponentStatus(mock(DbHandler.class), "missing")).isEmpty();
    }
}
