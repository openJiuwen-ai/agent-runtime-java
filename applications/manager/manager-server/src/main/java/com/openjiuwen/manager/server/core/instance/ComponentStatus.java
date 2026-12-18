/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.infrastructure.ComponentInventory;
import com.openjiuwen.manager.server.infrastructure.K8sInventory;
import com.openjiuwen.manager.server.infrastructure.NamespaceInventory;
import com.openjiuwen.manager.server.infrastructure.PodInventoryItem;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/instance/component_status.py.
 *
 * <p>Cluster connection status: HTTP probe results plus the aggregated K8s Pod / resource usage.
 *
 * @since 2026-12-18
 */
@Component
public class ComponentStatus {
    private static final List<String> COMPONENT_TYPES = List.of("gateway", "runtime", "agentserver");

    private final ObjectProvider<InstanceServiceModule> instanceService;

    private final K8sInventory k8sInventory;

    /**
     * Creates the bean.
     *
     * @param instanceService instance service module functions ({@code get_instance_row}), resolved lazily
     * @param k8sInventory K8s inventory ({@code list_component_inventory})
     */
    public ComponentStatus(ObjectProvider<InstanceServiceModule> instanceService, K8sInventory k8sInventory) {
        this.instanceService = instanceService;
        this.k8sInventory = k8sInventory;
    }

    private static String aggregateAgentserverStatus(List<Map<String, Object>> pods, String podsError) {
        if (podsError != null && !podsError.isEmpty()) {
            return "unknown";
        }
        if (pods.isEmpty()) {
            return "pending";
        }
        if (pods.stream().allMatch(item -> Boolean.TRUE.equals(item.get("ready")))) {
            return "online";
        }
        if (pods.stream().anyMatch(item -> "Failed".equals(String.valueOf(orEmpty(item.get("phase")))))) {
            return "offline";
        }
        if (pods.stream().anyMatch(item -> Boolean.TRUE.equals(item.get("ready")))) {
            return "pending";
        }
        return "offline";
    }

    /** Returns {@code [status, last_alive]} of a component as recorded on the instance row. */
    private static String[] componentStatusFromInstance(Map<String, Object> row, String ctype) {
        if ("gateway".equals(ctype)) {
            return new String[] {statusOrPending(row.get("gateway_status")),
                Utils.isoDatetime(row.get("gateway_last_alive"))};
        }
        if ("runtime".equals(ctype)) {
            if (!ConfigHostProbe.runtimeProbeEnabled()) {
                return new String[] {"skipped", null};
            }
            return new String[] {statusOrPending(row.get("runtime_status")),
                Utils.isoDatetime(row.get("runtime_last_alive"))};
        }
        return new String[] {"pending", null};
    }

    /** Python {@code str(value or "pending").strip() or "pending"}. */
    private static String statusOrPending(Object value) {
        String text = ConfigHostProbe.truthy(value) ? String.valueOf(value).strip() : "pending";
        return text.isEmpty() ? "pending" : text;
    }

    private static Object orEmpty(Object value) {
        return ConfigHostProbe.truthy(value) ? value : "";
    }

    private static String firstTruthy(String preferred, String fallback) {
        return preferred != null && !preferred.isEmpty() ? preferred : fallback;
    }

    /**
     * Builds the component status of one instance.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @return {@code cluster_id}, {@code namespace}, {@code k8s_error}, {@code components}, {@code gateway_host},
     *     {@code runtime_host}; empty when the instance does not exist
     */
    public Optional<Map<String, Object>> buildComponentStatus(DbHandler handler, String clusterId) {
        Optional<Map<String, Object>> found = instanceService.getObject().getInstanceRow(handler, clusterId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = found.get();

        Object rawNs = row.get("namespace");
        String namespace = (ConfigHostProbe.truthy(rawNs) ? String.valueOf(rawNs) : "default").strip();
        if (namespace.isEmpty()) {
            namespace = "default";
        }
        NamespaceInventory inventory = k8sInventory.listComponentInventory(namespace);
        Map<String, ComponentInventory> byType = new HashMap<>();
        for (ComponentInventory item : inventory.components()) {
            byType.put(String.valueOf(item.type()), item);
        }

        List<Map<String, Object>> components = new ArrayList<>();
        for (String ctype : COMPONENT_TYPES) {
            ComponentInventory inv = byType.get(ctype);
            List<Map<String, Object>> pods = new ArrayList<>();
            String podsError = inventory.k8sError();
            String metricsError = inventory.k8sError();
            if (inv != null) {
                podsError = firstTruthy(inv.podsError(), podsError);
                metricsError = firstTruthy(inv.metricsError(), metricsError);
                for (PodInventoryItem pod : inv.pods()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", pod.name());
                    item.put("phase", pod.phase());
                    item.put("ready", pod.ready());
                    item.put("restarts", pod.restarts());
                    item.put("started_at", pod.startedAt());
                    item.put("cpu", pod.cpu());
                    item.put("memory", pod.memory());
                    item.put("cpu_limit", pod.cpuLimit());
                    item.put("memory_limit", pod.memoryLimit());
                    pods.add(item);
                }
            }

            String[] statusAlive = componentStatusFromInstance(row, ctype);
            String status = statusAlive[0];
            String lastAlive = statusAlive[1];
            if ("agentserver".equals(ctype)) {
                status = aggregateAgentserverStatus(pods, podsError);
                lastAlive = null;
            }

            Map<String, Object> component = new LinkedHashMap<>();
            component.put("type", ctype);
            component.put("status", status);
            component.put("last_alive", lastAlive);
            component.put("pods", pods);
            component.put("pods_error", podsError);
            component.put("metrics_error", metricsError);
            components.add(component);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cluster_id", String.valueOf(orEmpty(row.get("cluster_id"))));
        result.put("namespace", namespace);
        result.put("k8s_error", inventory.k8sError());
        result.put("components", components);
        result.put("gateway_host", String.valueOf(orEmpty(row.get("gateway_host"))));
        result.put("runtime_host", String.valueOf(orEmpty(row.get("runtime_host"))));
        return Optional.of(result);
    }
}
