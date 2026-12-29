/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.ServiceConfigContainerCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateCreateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Wiring of the service config (Runtime) template tests: the database part of the Python {@code manager_api}
 * fixture on a temp SQLite file, the real {@link RuntimeConfigSync} / {@link PushTemplateToRuntime} /
 * {@link ServiceConfigTemplateService} / {@link ServiceConfigContainerService} beans, and a stand-in for
 * {@code runtime_request} that records the {@code config_sync} envelopes (Python {@code _RuntimeSim} of
 * tests/unit_tests/manager/test_template_save_after_runtime_accept.py).
 *
 * @since 2026-12-18
 */
final class RuntimeSyncHarness {
    /** Python {@code _BUSY}: the Runtime 409 CONFIG_SYNC_BUSY reason. */
    static final String BUSY = "scope service-x still has sunset pods pending reclaim: ['pod-1']";

    /** Python {@code _DEMO_AGENT_IMAGE}. */
    static final String DEMO_AGENT_IMAGE = "jiuwenclaw/agent-server:latest";

    /** Python {@code _DEMO_MAIN_CID}. */
    static final String DEMO_MAIN_CID = "c-agentserver";

    /** First instance (Python {@code manager_api.cluster_id}). */
    static final String CLUSTER_ID = "cluster-ut-1";

    final SQLiteHandler handler;
    final ServiceConfigContainer containers;
    final PushTemplateToGateway gatewayPush;
    final RuntimeConfigSync runtimeConfigSync;
    final PushTemplateToRuntime pushTemplateToRuntime;
    final ServiceConfigTemplate module;
    final ServiceConfigTemplateService templates;
    final ServiceConfigContainerService containerService;

    /** Recorded {@code runtime_request} calls: (cluster_id, payload). */
    final List<Map.Entry<String, Map<String, Object>>> calls = new ArrayList<>();

    /** Cluster ids whose Runtime rejects the sync (Python {@code _RuntimeSim(reject=True)}). */
    private Predicate<String> rejects = jid -> false;

    RuntimeSyncHarness(Path dir) {
        handler = ServiceTemplateFixture.newHandler(dir);
        containers = new ServiceConfigContainer(ServiceTemplateFixture.emptyProvider(Clock.class));
        gatewayPush = new PushTemplateToGateway(GatewayPushFixture.recordingClient(new ArrayList<>()),
                GatewayPushFixture.reachableEndpoint(Set.of()), GatewayPushFixture.mapper(), GatewayPushFixture.CLOCK);
        runtimeConfigSync = new RuntimeConfigSync(containers, runtimeClient(), new MockEnvironment());
        pushTemplateToRuntime = new PushTemplateToRuntime(handler,
                ServiceTemplateFixture.provider(PushTemplateToGateway.class, gatewayPush),
                ServiceTemplateFixture.provider(RuntimeConfigSync.class, runtimeConfigSync));
        module = new ServiceConfigTemplate(containers);
        templates = new ServiceConfigTemplateService(handler, module, containers, pushTemplateToRuntime);
        containerService = new ServiceConfigContainerService(handler, containers,
                ServiceTemplateFixture.provider(PushTemplateToRuntime.class, pushTemplateToRuntime));
    }

    @SuppressWarnings("unchecked")
    private Client runtimeClient() {
        Client client = mock(Client.class);
        when(client.runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class)))
                .thenAnswer(invocation -> {
                    String jid = invocation.getArgument(0);
                    calls.add(Map.entry(jid, new LinkedHashMap<>((Map<String, Object>) invocation.getArgument(3))));
                    if (rejects.test(jid)) {
                        throw new IllegalArgumentException(BUSY);
                    }
                    return new LinkedHashMap<>(Map.of("ok", true));
                });
        return client;
    }

    /** Python {@code monkeypatch.setattr(rcs, "runtime_request", _RuntimeSim(reject=...))}. */
    void reject(boolean reject) {
        rejects = jid -> reject;
        calls.clear();
    }

    /** Rejects only the given cluster ids. */
    void rejectWhen(Predicate<String> predicate) {
        rejects = predicate;
        calls.clear();
    }

    void close() {
        handler.disconnect();
    }

    /** Python {@code _demo_main_container()}. */
    static Map<String, Object> demoMainContainer() {
        return map("container_id", DEMO_MAIN_CID, "name", "agent-server", "image", DEMO_AGENT_IMAGE,
                "imagePullPolicy", "IfNotPresent",
                "ports", List.of(map("name", "sse", "containerPort", 8080)),
                "readinessProbe", map("httpGet", map("path", "/api/v1/health", "port", 8080),
                        "initialDelaySeconds", 5, "periodSeconds", 5));
    }

    /** Python {@code container_templates()[0][1]} (C1). */
    static Map<String, Object> containerC1() {
        return map("template_name", "Default AgentServer container", "description", "main container template",
                "container_id", DEMO_MAIN_CID, "name", "agent-server", "image", DEMO_AGENT_IMAGE,
                "image_pull_policy", "IfNotPresent",
                "ports", List.of(map("name", "sse", "containerPort", 8080)),
                "readiness_probe", map("httpGet", map("path", "/api/v1/health", "port", 8080),
                        "initialDelaySeconds", 5, "periodSeconds", 5),
                "enabled", true, "data", map());
    }

    /** Python {@code service_config_templates()[0][1]} (S1, built on {@code demo_agent_server_base()}). */
    static Map<String, Object> serviceTemplateS1() {
        return map("namespace", "jiuwenclaw", "pod_name", "agentserver", "sse_path", "/api/v1/events/stream",
                "ready_timeout", 300, "ready_poll_interval", 2, "main_container_id", DEMO_MAIN_CID,
                "sidecar_container_ids", new ArrayList<>(), "min_idle_pods", 2, "pod_concurrency", 5,
                "pod_ttl", 300, "message_timeout", 600, "scope_concurrency", 3, "session_ttl", 60,
                "template_name", "Sales AgentServer pool", "description", "dynamic pool of the sales channel",
                "enabled", true,
                "data", map("demo", "s1", "config_sync", map("containers", List.of(demoMainContainer()))));
    }

    /**
     * Python {@code _bound_online_cluster}: an online instance, the main container template, a runtime template
     * (with {@code data={"demo": "s1"}}) and a service resource binding.
     *
     * @return the runtime template id
     */
    String boundOnlineCluster() {
        ServiceTemplateFixture.createInstance(handler, CLUSTER_ID, "ut-demo-instance", "online", "offline");
        containerService.create(ServiceConfigContainerCreateBody.modelValidate(containerC1()));
        Map<String, Object> body = new LinkedHashMap<>(serviceTemplateS1());
        body.put("data", map("demo", "s1"));
        String templateId = templates.create(ServiceConfigTemplateCreateBody.modelValidate(body)).templateId();
        ServiceTemplateFixture.bindServiceTemplate(handler, CLUSTER_ID, templateId);
        calls.clear();
        return templateId;
    }

    /** Python {@code _add_online_instance}: another online instance bound to the same template. */
    void addOnlineInstance(String clusterId, String name, String templateId) {
        ServiceTemplateFixture.createInstance(handler, clusterId, name, "online", "offline");
        ServiceTemplateFixture.bindServiceTemplate(handler, clusterId, templateId);
    }

    /** Python {@code _rawdata(sim)}: exactly one config_sync envelope was sent; returns its rawdata. */
    @SuppressWarnings("unchecked")
    Map<String, Object> rawdata() {
        assertThat(calls).hasSize(1);
        Map<String, Object> payload = calls.get(0).getValue();
        assertThat(payload.get("type")).isEqualTo("config_sync");
        return (Map<String, Object>) payload.get("rawdata");
    }

    /** {@code {c["container_id"]: c for c in rawdata["containers"]}}. */
    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> byContainerId(Map<String, Object> rawdata) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Object item : (List<Object>) rawdata.get("containers")) {
            Map<String, Object> container = (Map<String, Object>) item;
            out.put(String.valueOf(container.get("container_id")), container);
        }
        return out;
    }

    Map<String, Object> storedContainer(String containerId) {
        return handler.get(ServiceConfigContainer.TABLE, Map.of("container_id", containerId)).orElse(null);
    }

    Map<String, Object> storedTemplate(String templateId) {
        return handler.get(ServiceConfigTemplate.TABLE, Map.of("template_id", templateId)).orElse(null);
    }
}
