/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of {@code split_sync_payload} in tests/conftest.py (full form, including mounts, sidecars, security context,
 * resources and envFrom).
 *
 * <p>Converts legacy inline template dicts (agent_image / sidecars / agent_*_mounts ...) into the three-part
 * {@code {containers, templates, scopes}} config_sync payload, value-equivalent (same values, same deploy_ver).
 * Main container id = {@code c-<template_id>}; sidecar = {@code c-<template_id>-sc<i>}; volume name =
 * {@code v<i>-<kind>} (unique per template).
 *
 * @since 2026-12-18
 */
final class SplitSyncPayload {
    private static final List<String> TEMPLATE_KEYS = List.of(
            "template_id", "template_name", "description", "enabled", "data",
            "namespace", "pod_name", "sse_path", "kubeconfig", "ready_timeout",
            "ready_poll_interval", "scope_concurrency", "pod_concurrency",
            "session_ttl", "pod_ttl", "min_idle_pods");

    private SplitSyncPayload() {
    }

    /**
     * Converts legacy templates; scopes default to one wildcard scope {@code scope-main} on the first template.
     *
     * @param templates legacy template dicts
     * @param scopes scope dicts, or null for the default
     * @return config_sync payload
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> of(List<Map<String, Object>> templates, List<Map<String, Object>> scopes) {
        List<Map<String, Object>> containers = new ArrayList<>();
        List<Map<String, Object>> splitTemplates = new ArrayList<>();
        for (Map<String, Object> t : templates) {
            String tid = (String) t.get("template_id");
            List<Map<String, Object>> volumes = new ArrayList<>();
            List<Map<String, Object>> mounts = new ArrayList<>();

            Object ssePort = t.getOrDefault("sse_port", 8080);
            Object containerPort = t.getOrDefault("container_port", 8080);
            List<Map<String, Object>> ports = new ArrayList<>();
            ports.add(map("name", "sse", "containerPort", ssePort));
            if (!containerPort.equals(ssePort)) {
                ports.add(map("name", "http", "containerPort", containerPort));
            }
            Map<String, Object> probe = map(
                    "httpGet", map("path", t.getOrDefault("health_path", "/health"), "port", ssePort),
                    "initialDelaySeconds", t.getOrDefault("readiness_initial_delay", 5),
                    "periodSeconds", t.getOrDefault("readiness_period", 5));
            Map<String, Object> secctx = new LinkedHashMap<>();
            putIfNotNull(secctx, "runAsUser", t.get("run_as_user"));
            putIfNotNull(secctx, "runAsGroup", t.get("run_as_group"));
            Map<String, Object> resources = resources(t, "agent_cpu_request", "agent_memory_request",
                    "agent_cpu_limit", "agent_memory_limit");
            List<Map<String, Object>> envFrom = envFrom(t.get("agent_env_from"));
            if (truthy(t.get("nfs_server"))) {
                Map<String, Object> nfs = map("server", t.get("nfs_server"));
                if (truthy(t.get("nfs_path"))) {
                    nfs.put("path", t.get("nfs_path"));
                }
                Object mountPath = truthy(t.get("nfs_mount_path")) ? t.get("nfs_mount_path") : "/data";
                addVolume(volumes, mounts, "nfs", map("nfs", nfs), map("mountPath", mountPath));
            }
            for (String[] kindKey : new String[][] {{"hp", "agent_host_path_mounts"},
                {"cm", "agent_configmap_mounts"}, {"pvc", "agent_pvc_mounts"}, {"nfs", "agent_nfs_mounts"}}) {
                for (Map<String, Object> m : listOf(t.get(kindKey[1]))) {
                    Map<String, Object>[] sourceMount = sourceAndMount(kindKey[0], m);
                    addVolume(volumes, mounts, kindKey[0], sourceMount[0], sourceMount[1]);
                }
            }

            List<String> sidecarIds = new ArrayList<>();
            List<Map<String, Object>> sidecars = listOf(t.get("sidecars"));
            for (int i = 0; i < sidecars.size(); i++) {
                Map<String, Object> sc = sidecars.get(i);
                String cid = "c-" + tid + "-sc" + i;
                sidecarIds.add(cid);
                containers.add(sidecarContainer(cid, sc, volumes));
            }

            Map<String, Object> main = new LinkedHashMap<>();
            main.put("container_id", "c-" + tid);
            main.put("name", t.getOrDefault("container_name", "agent"));
            main.put("image", t.getOrDefault("agent_image", ""));
            main.put("ports", ports);
            main.put("readinessProbe", probe);
            if (truthy(t.get("agent_env"))) {
                main.put("env", envList((Map<String, Object>) t.get("agent_env")));
            }
            if (!envFrom.isEmpty()) {
                main.put("envFrom", envFrom);
            }
            if (truthy(t.get("image_pull_policy"))) {
                main.put("imagePullPolicy", t.get("image_pull_policy"));
            }
            if (!resources.isEmpty()) {
                main.put("resources", resources);
            }
            if (!secctx.isEmpty()) {
                main.put("securityContext", secctx);
            }
            if (!mounts.isEmpty()) {
                main.put("volumeMounts", mounts);
            }
            containers.add(main);

            Map<String, Object> template = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : t.entrySet()) {
                if (TEMPLATE_KEYS.contains(entry.getKey())) {
                    template.put(entry.getKey(), entry.getValue());
                }
            }
            if (t.containsKey("node_name")) {
                template.put("nodeName", t.get("node_name"));
            }
            template.put("main_container_id", "c-" + tid);
            if (!sidecarIds.isEmpty()) {
                template.put("sidecar_container_ids", sidecarIds);
            }
            if (!volumes.isEmpty()) {
                template.put("volumes", volumes);
            }
            splitTemplates.add(template);
        }
        List<Map<String, Object>> scopeList = scopes;
        if (scopeList == null) {
            scopeList = new ArrayList<>();
            if (!templates.isEmpty()) {
                scopeList.add(map("scope_id", "scope-main", "index", 0,
                        "template_id", templates.get(0).get("template_id"), "routing_rules", ""));
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("containers", containers);
        payload.put("templates", splitTemplates);
        payload.put("scopes", scopeList);
        return payload;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sidecarContainer(String cid, Map<String, Object> sc,
            List<Map<String, Object>> volumes) {
        List<Map<String, Object>> scMounts = new ArrayList<>();
        for (String[] kindKey : new String[][] {{"hp", "host_path_mounts"}, {"cm", "configmap_mounts"},
            {"pvc", "pvc_mounts"}, {"nfs", "nfs_mounts"}}) {
            for (Map<String, Object> m : listOf(sc.get(kindKey[1]))) {
                Map<String, Object>[] sourceMount = sourceAndMount(kindKey[0], m);
                addVolume(volumes, scMounts, kindKey[0], sourceMount[0], sourceMount[1]);
            }
        }
        Map<String, Object> scSecctx = new LinkedHashMap<>();
        if (truthy(sc.get("privileged"))) {
            scSecctx.put("privileged", true);
        }
        if (truthy(sc.get("capabilities_add")) || truthy(sc.get("capabilities_drop"))) {
            Map<String, Object> caps = new LinkedHashMap<>();
            if (truthy(sc.get("capabilities_add"))) {
                caps.put("add", sc.get("capabilities_add"));
            }
            if (truthy(sc.get("capabilities_drop"))) {
                caps.put("drop", sc.get("capabilities_drop"));
            }
            scSecctx.put("capabilities", caps);
        }
        if (truthy(sc.get("seccomp_unconfined"))) {
            scSecctx.put("seccompProfile", map("type", "Unconfined"));
        }
        if (truthy(sc.get("apparmor_unconfined"))) {
            scSecctx.put("appArmorProfile", map("type", "Unconfined"));
        }
        putIfNotNull(scSecctx, "runAsUser", sc.get("run_as_user"));
        putIfNotNull(scSecctx, "runAsGroup", sc.get("run_as_group"));
        Map<String, Object> scResources = resources(sc, "cpu_request", "memory_request", "cpu_limit",
                "memory_limit");
        Map<String, Object> scProbe = new LinkedHashMap<>();
        if (truthy(sc.get("readiness_probe_type"))) {
            String handlerKey = "tcp".equals(sc.get("readiness_probe_type")) ? "tcpSocket" : "httpGet";
            Map<String, Object> handler = map("port", sc.get("port"));
            if ("httpGet".equals(handlerKey) && truthy(sc.get("readiness_path"))) {
                handler.put("path", sc.get("readiness_path"));
            }
            scProbe.put(handlerKey, handler);
        }
        putIfNotNull(scProbe, "initialDelaySeconds", sc.get("readiness_initial_delay"));
        putIfNotNull(scProbe, "periodSeconds", sc.get("readiness_period"));
        putIfNotNull(scProbe, "timeoutSeconds", sc.get("readiness_timeout_seconds"));
        List<Map<String, Object>> scEnvFrom = envFrom(sc.get("env_from"));
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("container_id", cid);
        wire.put("name", sc.get("name"));
        wire.put("image", sc.get("image"));
        if (!scSecctx.isEmpty()) {
            wire.put("securityContext", scSecctx);
        }
        if (truthy(sc.get("port"))) {
            wire.put("ports", List.of(map("containerPort", sc.get("port"))));
        }
        if (truthy(sc.get("env"))) {
            wire.put("env", envList((Map<String, Object>) sc.get("env")));
        }
        if (!scEnvFrom.isEmpty()) {
            wire.put("envFrom", scEnvFrom);
        }
        if (truthy(sc.get("image_pull_policy"))) {
            wire.put("imagePullPolicy", sc.get("image_pull_policy"));
        }
        if (!scResources.isEmpty()) {
            wire.put("resources", scResources);
        }
        if (!scMounts.isEmpty()) {
            wire.put("volumeMounts", scMounts);
        }
        if (!scProbe.isEmpty()) {
            wire.put("readinessProbe", scProbe);
        }
        wire.values().removeIf(v -> v == null);
        return wire;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object>[] sourceAndMount(String kind, Map<String, Object> m) {
        Map<String, Object> source;
        Map<String, Object> mount = map("mountPath", m.get("mount_path"));
        switch (kind) {
            case "hp": {
                Map<String, Object> hp = map("path", m.get("host_path"));
                if (truthy(m.get("host_path_type"))) {
                    hp.put("type", m.get("host_path_type"));
                }
                source = map("hostPath", hp);
                break;
            }
            case "cm": {
                Map<String, Object> cm = map("name", m.get("config_map_name"));
                if (truthy(m.get("items"))) {
                    cm.put("items", m.get("items"));
                }
                source = map("configMap", cm);
                if (truthy(m.get("sub_path"))) {
                    mount.put("subPath", m.get("sub_path"));
                }
                break;
            }
            case "nfs": {
                Map<String, Object> nfs = map("server", m.get("server"));
                if (truthy(m.get("path"))) {
                    nfs.put("path", m.get("path"));
                }
                source = map("nfs", nfs);
                break;
            }
            default:
                source = map("persistentVolumeClaim", map("claimName", m.get("claim_name")));
                break;
        }
        if (m.get("read_only") != null) {
            mount.put("readOnly", m.get("read_only"));
        }
        return new Map[] {source, mount};
    }

    private static void addVolume(List<Map<String, Object>> volumes, List<Map<String, Object>> mounts,
            String kind, Map<String, Object> source, Map<String, Object> mount) {
        String name = "v" + volumes.size() + "-" + kind;
        Map<String, Object> volume = map("name", name);
        volume.putAll(source);
        volumes.add(volume);
        Map<String, Object> named = map("name", name);
        named.putAll(mount);
        mounts.add(named);
    }

    private static Map<String, Object> resources(Map<String, Object> t, String cpuRequest, String memoryRequest,
            String cpuLimit, String memoryLimit) {
        Map<String, Object> resources = new LinkedHashMap<>();
        Map<String, Object> requests = new LinkedHashMap<>();
        putIfTruthy(requests, "cpu", t.get(cpuRequest));
        putIfTruthy(requests, "memory", t.get(memoryRequest));
        Map<String, Object> limits = new LinkedHashMap<>();
        putIfTruthy(limits, "cpu", t.get(cpuLimit));
        putIfTruthy(limits, "memory", t.get(memoryLimit));
        if (!requests.isEmpty()) {
            resources.put("requests", requests);
        }
        if (!limits.isEmpty()) {
            resources.put("limits", limits);
        }
        return resources;
    }

    private static List<Map<String, Object>> envFrom(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : listOf(raw)) {
            Map<String, Object> item = map("prefix", e.get("prefix"));
            if (truthy(e.get("secret_ref"))) {
                item.put("secretRef", e.get("secret_ref"));
            } else {
                item.put("configMapRef", e.get("config_map_ref"));
            }
            out.add(item);
        }
        return out;
    }

    private static List<Map<String, Object>> envList(Map<String, Object> env) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Object> e : env.entrySet()) {
            out.add(map("name", e.getKey(), "value", e.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object raw) {
        return raw instanceof List ? (List<Map<String, Object>>) raw : List.of();
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static void putIfTruthy(Map<String, Object> target, String key, Object value) {
        if (truthy(value)) {
            target.put(key, value);
        }
    }

    private static boolean truthy(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return false;
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0;
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value instanceof List<?> l) {
            return !l.isEmpty();
        }
        return true;
    }

    /**
     * Ordered mutable map literal (null values allowed).
     *
     * @param keyValues alternating keys and values
     * @return map
     */
    static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }
}
