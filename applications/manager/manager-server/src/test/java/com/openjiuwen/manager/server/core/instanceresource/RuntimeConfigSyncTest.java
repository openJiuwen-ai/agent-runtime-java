/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import static com.openjiuwen.manager.server.core.instanceresource.InstanceResourceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.core.template.TemplateValidationError;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.configcontract.Validate;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_runtime_config_sync.py, the {@code runtime_config_sync} cases of
 * test_runtime_config_validation.py and test_runtime_validation_friendly.py, and the scope-index logic that
 * test_user_console_group_authorization.py checks through {@code build_service_scope_index}.
 *
 * <p>The Python {@code FakeHandler} becomes a Mockito {@link DbHandler}; the real {@link ServiceConfigContainer}
 * loads the container rows from it, as {@code load_wires_for_template} does in Python.
 *
 * @since 2026-12-18
 */
class RuntimeConfigSyncTest {
    private static final String RESOURCES = "instance_service_resource";

    private static final String TEMPLATES = TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    private static final String CONTAINERS = TemplateModels.SERVICE_CONFIG_CONTAINER_TABLE_DEF.tableName();

    private Client client;

    private MockEnvironment env;

    private RuntimeConfigSync sync;

    @BeforeEach
    void setUp() {
        client = mock(Client.class);
        env = new MockEnvironment();
        sync = new RuntimeConfigSync(new ServiceConfigContainer(InstanceResourceTestSupport.noClock()), client, env,
                InstanceResourceTestSupport.fixedClock());
    }

    // ------------------------------------------------------------------ fixtures (Python _CONTAINERS etc.)

    private static Map<String, Map<String, Object>> containerRows() {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        rows.put("c-agentserver", row(
                "container_id", "c-agentserver",
                "name", "jiuwenclaw-agentserver",
                "image", "agent:latest",
                "image_pull_policy", "IfNotPresent",
                "ports", List.of(Map.of("name", "sse", "containerPort", 8766)),
                "volume_mounts", List.of(Map.of("name", "data", "mountPath", "/data"))));
        rows.put("c-jiuwenbox", row(
                "container_id", "c-jiuwenbox",
                "name", "jiuwenbox",
                "image", "box:latest",
                "image_pull_policy", "IfNotPresent",
                "ports", List.of(Map.of("containerPort", 8321)),
                "volume_mounts", List.of(Map.of("name", "data", "mountPath", "/data"))));
        return rows;
    }

    private static Map<String, Object> templateRow(Object... overrides) {
        Map<String, Object> base = row(
                "template_id", "svc-1",
                "template_name", "svc",
                "description", "",
                "enabled", true,
                "namespace", "tenant",
                "node_name", "arm-master",
                "fs_group", 1000,
                "pod_name", "agentserver",
                "sse_path", "/api/v1/events/stream",
                "scope_concurrency", 3,
                "pod_concurrency", 2,
                "session_ttl", 60,
                "pod_ttl", 300,
                "min_idle_pods", 0,
                "ready_timeout", 300,
                "ready_poll_interval", 2,
                "message_timeout", 600,
                "main_container_id", "c-agentserver",
                "sidecar_container_ids", new ArrayList<>(List.of("c-jiuwenbox")),
                "volumes", List.of(Map.of("name", "data", "persistentVolumeClaim", Map.of("claimName", "pvc-1"))),
                "kubeconfig", null,
                "data", new LinkedHashMap<>(Map.of("demo", "svc")));
        for (int i = 0; i < overrides.length; i += 2) {
            base.put((String) overrides[i], overrides[i + 1]);
        }
        return base;
    }

    private static Map<String, Object> resourceRow(Object... overrides) {
        Map<String, Object> base = row(
                "resource_id", "service-1",
                "ref_template_id", "svc-1",
                "enabled", true,
                "priority", 10,
                "expires_at", null,
                "match_expr", "bot_id == 'bot-1' and group_id in ['group-1']");
        for (int i = 0; i < overrides.length; i += 2) {
            base.put((String) overrides[i], overrides[i + 1]);
        }
        return base;
    }

    /** Python {@code FakeHandler}: one resource row, template rows by id, container rows by id. */
    private static DbHandler fakeHandler(List<Map<String, Object>> resources, Map<String, Map<String, Object>> tpls,
            Map<String, Map<String, Object>> containers) {
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(eq(RESOURCES), anyMap(), anyInt(), anyInt())).thenReturn(resources);
        when(handler.get(eq(TEMPLATES), anyMap())).thenAnswer(inv -> {
            Map<?, ?> filters = inv.getArgument(1);
            return Optional.ofNullable(tpls.get(String.valueOf(filters.get("template_id"))));
        });
        when(handler.get(eq(CONTAINERS), anyMap())).thenAnswer(inv -> {
            Map<?, ?> filters = inv.getArgument(1);
            return Optional.ofNullable(containers.get(String.valueOf(filters.get("container_id"))));
        });
        return handler;
    }

    private static DbHandler defaultHandler() {
        return fakeHandler(List.of(resourceRow()), Map.of("svc-1", templateRow()), containerRows());
    }

    // ------------------------------------------------------------------ test_runtime_config_sync.py

    @Test
    void buildRuntimeConfig_serviceResource_routesToSplitPayload() {
        // Given / When
        Map<String, List<Map<String, Object>>> payload = sync.buildRuntimeConfig(defaultHandler(), "jid-1");

        // Then
        assertThat(payload).containsKey("containers");
        assertThat(payload.get("containers")).extracting(c -> c.get("container_id"))
                .containsExactlyInAnyOrder("c-agentserver", "c-jiuwenbox");

        Map<String, Object> tpl = payload.get("templates").get(0);
        assertThat(tpl).containsEntry("template_id", "svc-1")
                .containsEntry("main_container_id", "c-agentserver")
                .containsEntry("sidecar_container_ids", List.of("c-jiuwenbox"))
                .containsEntry("nodeName", "arm-master")
                .containsEntry("fsGroup", 1000)
                // The namespace is no longer configured by the management plane: the stored "tenant" is not passed
                // through, an empty string (= inherit) is always sent.
                .containsEntry("namespace", "")
                .doesNotContainKeys("agent_image", "node_name", "fs_group")
                .containsEntry("scope_concurrency", 3)
                .containsEntry("pod_concurrency", 2)
                .containsEntry("min_idle_pods", 0)
                .containsEntry("data", Map.of("demo", "svc"));

        Map<String, Object> scope = payload.get("scopes").get(0);
        assertThat(scope).containsEntry("scope_id", "service-service-1")
                .containsEntry("index", 10)
                .containsEntry("routing_rules", "bot_id in ('bot-1') and group_id in ('group-1')")
                .containsEntry("data", null);
    }

    @Test
    void buildRuntimeConfig_unsavedTargetState_replacesDbValues() {
        // Given target template row / container wire not yet persisted
        Map<String, Map<String, Object>> tplOverrides = new HashMap<>();
        tplOverrides.put("svc-1", templateRow("sidecar_container_ids", List.of("c-jiuwenbox"),
                "data", Map.of("demo", "target")));
        Map<String, Map<String, Object>> containerOverrides = new HashMap<>();
        containerOverrides.put("c-jiuwenbox", row(
                "container_id", "c-jiuwenbox",
                "name", "jiuwenbox",
                "image", "box:v2",
                "imagePullPolicy", "IfNotPresent",
                "ports", List.of(Map.of("containerPort", 8321))));

        // When
        Map<String, List<Map<String, Object>>> payload = sync.buildRuntimeConfig(defaultHandler(), "jid-1", null,
                tplOverrides, containerOverrides);

        // Then
        Map<Object, Map<String, Object>> byId = new HashMap<>();
        payload.get("containers").forEach(c -> byId.put(c.get("container_id"), c));
        assertThat(byId.get("c-jiuwenbox")).containsEntry("image", "box:v2");
        assertThat(byId.get("c-agentserver")).containsEntry("image", "agent:latest");
        assertThat(payload.get("templates").get(0)).containsEntry("data", Map.of("demo", "target"))
                .containsEntry("sidecar_container_ids", List.of("c-jiuwenbox"));
    }

    @Test
    void serviceTemplateWire_noContainerRows_returnsEmpty() {
        // Given / When / Then
        DbHandler handler = fakeHandler(List.of(), Map.of(), Map.of());
        assertThat(sync.serviceTemplateWire(handler, templateRow(), null)).isEmpty();
    }

    @Test
    void serviceTemplateWire_noMainContainerId_returnsEmpty() {
        // Given / When / Then
        assertThat(sync.serviceTemplateWire(defaultHandler(), templateRow("main_container_id", null), null))
                .isEmpty();
    }

    @Test
    void serviceTemplateWire_noTableRows_fallsBackToDataJson() {
        // Given legacy rows: containers only in data.config_sync.containers
        Map<String, Object> row = templateRow("data", Map.of("config_sync", Map.of("containers", List.of(
                row("container_id", "c-agentserver", "name", "agent", "image", "from-json:latest",
                        "imagePullPolicy", "IfNotPresent"),
                row("container_id", "c-jiuwenbox", "name", "box", "image", "box:json",
                        "imagePullPolicy", "IfNotPresent")))));

        // When
        Optional<RuntimeConfigSync.TemplateWire> wired =
                sync.serviceTemplateWire(fakeHandler(List.of(), Map.of(), Map.of()), row, null);

        // Then
        assertThat(wired).isPresent();
        Map<Object, Map<String, Object>> byId = new HashMap<>();
        wired.get().containers().forEach(c -> byId.put(c.get("container_id"), c));
        assertThat(byId.keySet()).containsExactlyInAnyOrder("c-agentserver", "c-jiuwenbox");
        assertThat(byId.get("c-agentserver")).containsEntry("image", "from-json:latest");
    }

    @Test
    void ruleGroupsToRoutingRules_orAndGroups_parenthesisesAndGroups() {
        // Given two groups, the second with two expressions
        List<Object> rules = List.of(
                Map.of("expressions", List.of(Map.of("field", "user_id", "op", "in", "values", List.of("u1")))),
                Map.of("expressions", List.of(
                        Map.of("field", "bot_id", "op", "not_in", "values", List.of("b1")),
                        Map.of("field", "group_id", "op", "in", "values", List.of("g1")))));

        // When
        String expr = RuntimeConfigSync.ruleGroupsToRoutingRules(rules);

        // Then
        assertThat(expr).isEqualTo("user_id in ('u1') or (bot_id not in ('b1') and group_id in ('g1'))");
    }

    @Test
    void ruleGroupsToRoutingRules_emptyOrMalformed_returnsWildcardAndEscapes() {
        // Given / When / Then
        assertThat(RuntimeConfigSync.ruleGroupsToRoutingRules(List.of())).isEmpty();
        assertThat(RuntimeConfigSync.ruleGroupsToRoutingRules(List.of(Map.of("expressions", List.of()), "x")))
                .isEmpty();
        assertThat(RuntimeConfigSync.ruleGroupsToRoutingRules(List.of(Map.of("expressions", List.of(
                Map.of("field", "user_id", "values", List.of("o'k\\x", "b")))))))
                .isEqualTo("user_id in ('o\\'k\\\\x', 'b')");
    }

    @Test
    void syncRuntimeConfig_emptyProjection_postsToInstanceRuntimeHost() {
        // Given no resources and a Runtime that accepts
        DbHandler handler = fakeHandler(List.of(), Map.of(), Map.of());
        when(client.runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class)))
                .thenReturn(new LinkedHashMap<>(Map.of("ok", true)));

        // When
        Map<String, Object> result = sync.syncRuntimeConfig(handler, "jid-wx2");

        // Then
        assertThat(result).isEqualTo(Map.of("ok", true));
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> envelope = ArgumentCaptor.forClass((Class) Map.class);
        verify(client).runtimeRequest(eq("jid-wx2"), eq("POST"), eq("/api/session/config_sync"),
                envelope.capture(), eq(handler));
        assertThat(envelope.getValue()).containsEntry("type", "config_sync")
                .containsEntry("rawdata", Map.of("containers", List.of(), "templates", List.of(), "scopes",
                        List.of()));
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) envelope.getValue().get("metadata");
        assertThat((String) metadata.get("request_id")).matches("manager-[0-9a-f]{32}");
        assertThat(metadata).containsEntry("session_id", null).containsEntry("user_id", "manager")
                .containsEntry("bot_id", "manager").containsEntry("extra", Map.of("group_id", "jid-wx2"));
    }

    @Test
    void syncRuntimeConfig_noRuntimeEndpoint_returnsSkipped() {
        // Given
        when(client.runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class)))
                .thenThrow(new IllegalArgumentException("instance jid-1 has no runtime_host"));

        // When / Then
        assertThat(sync.syncRuntimeConfig(fakeHandler(List.of(), Map.of(), Map.of()), "jid-1"))
                .isEqualTo(Map.of("skipped", true));
    }

    @Test
    void syncRuntimeConfig_otherValueError_propagates() {
        // Given
        when(client.runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class)))
                .thenThrow(new IllegalArgumentException("agent runtime request failed"));

        // When / Then
        assertThatThrownBy(() -> sync.syncRuntimeConfig(fakeHandler(List.of(), Map.of(), Map.of()), "jid-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("agent runtime request failed");
    }

    @Test
    void syncRuntimeConfig_invalidProjection_rejectedBeforePush() {
        // Given a template whose container mounts an undefined volume
        DbHandler handler = fakeHandler(List.of(resourceRow()), Map.of("svc-1", templateRow("volumes", null)),
                containerRows());

        // When / Then
        assertThatThrownBy(() -> sync.syncRuntimeConfig(handler, "jid-1"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(client, never()).runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class));
    }

    @Test
    void syncRuntimeConfig_routingMode_registersExternalPodsPerScope() {
        // Given routing mode with two pod DNS names
        env.setProperty("AGENT_RUNTIME_DEPLOY_MODE", " Routing ");
        env.setProperty("AGENTSERVER_POD_DNS_LIST", "as-0.svc.ns, as-1.svc.ns ,");
        when(client.runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class)))
                .thenReturn(new LinkedHashMap<>(Map.of("ok", true)));

        // When
        sync.syncRuntimeConfig(defaultHandler(), "jid-1");

        // Then
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> envelope = ArgumentCaptor.forClass((Class) Map.class);
        verify(client).runtimeRequest(eq("jid-1"), eq("POST"), eq("/api/session/register_pods"), envelope.capture(),
                any(DbHandler.class));
        assertThat(envelope.getValue()).containsEntry("type", "register_pods");
        assertThat(envelope.getValue().get("rawdata")).isEqualTo(Map.of("scope_id", "service-service-1", "pods",
                List.of(Map.of("name", "as-0", "host", "as-0.svc.ns"), Map.of("name", "as-1", "host",
                        "as-1.svc.ns"))));
    }

    @Test
    void syncRuntimeConfig_registerPodsFails_doesNotFailSync() {
        // Given
        env.setProperty("AGENT_RUNTIME_DEPLOY_MODE", "routing");
        env.setProperty("AGENTSERVER_POD_DNS_LIST", "as-0.svc");
        when(client.runtimeRequest(anyString(), anyString(), eq("/api/session/config_sync"), anyMap(),
                any(DbHandler.class))).thenReturn(new LinkedHashMap<>(Map.of("ok", true)));
        when(client.runtimeRequest(anyString(), anyString(), eq("/api/session/register_pods"), anyMap(),
                any(DbHandler.class))).thenThrow(new IllegalStateException("boom"));

        // When / Then
        assertThat(sync.syncRuntimeConfig(defaultHandler(), "jid-1")).isEqualTo(Map.of("ok", true));
    }

    @Test
    void registerExternalPods_notRoutingOrNoDnsList_returnsEmpty() {
        // Given / When / Then
        assertThat(sync.registerExternalPods(defaultHandler(), "jid-1", null)).isEmpty();
        env.setProperty("AGENT_RUNTIME_DEPLOY_MODE", "routing");
        assertThat(sync.registerExternalPods(defaultHandler(), "jid-1", null)).isEmpty();
        env.setProperty("AGENTSERVER_POD_DNS_LIST", " , ");
        assertThat(sync.registerExternalPods(defaultHandler(), "jid-1", null)).isEmpty();
        verify(client, never()).runtimeRequest(anyString(), anyString(), anyString(), anyMap(), any(DbHandler.class));
    }

    // ------------------------------------------------------------------ resource filtering / scope index

    @Test
    void buildRuntimeConfig_skipsDisabledExpiredAndUnusableResources() {
        // Given
        List<Map<String, Object>> resources = List.of(
                resourceRow("resource_id", "", "ref_template_id", "svc-1"),
                resourceRow("resource_id", "disabled", "enabled", false),
                resourceRow("resource_id", "expired", "expires_at", "2000-01-01T00:00:00"),
                resourceRow("resource_id", "expired-aware",
                        "expires_at", OffsetDateTime.of(2026, 6, 1, 11, 0, 0, 0, ZoneOffset.UTC)),
                resourceRow("resource_id", "no-template", "ref_template_id", "missing"),
                resourceRow("resource_id", "tpl-disabled", "ref_template_id", "svc-off"),
                resourceRow("resource_id", "unwireable", "ref_template_id", "svc-broken"),
                resourceRow("resource_id", "ok", "expires_at", "2999-01-01T00:00:00Z", "data", Map.of("a", 1)));
        Map<String, Map<String, Object>> tpls = new HashMap<>();
        tpls.put("svc-1", templateRow());
        tpls.put("svc-off", templateRow("template_id", "svc-off", "enabled", false));
        tpls.put("svc-broken", templateRow("template_id", "svc-broken", "main_container_id", "c-missing"));

        // When
        Map<String, List<Map<String, Object>>> payload = sync.buildRuntimeConfig(
                fakeHandler(resources, tpls, containerRows()), "jid-1");

        // Then
        assertThat(payload.get("scopes")).extracting(s -> s.get("scope_id")).containsExactly("service-ok");
        assertThat(payload.get("scopes").get(0)).containsEntry("data", Map.of("a", 1))
                .containsEntry("expires_at", "2999-01-01T00:00:00Z").containsEntry("enabled", true);
        assertThat(payload.get("templates")).hasSize(1);
    }

    @Test
    void buildServiceScopeIndex_priorityTie_breaksByScopeId() {
        // Given two usable scopes with the same priority
        List<Map<String, Object>> resources = List.of(
                resourceRow("resource_id", "z", "ref_template_id", "rt-z", "priority", 1, "match_expr", List.of()),
                resourceRow("resource_id", "a", "ref_template_id", "rt-a", "priority", 1, "match_expr", List.of()),
                resourceRow("resource_id", "low", "ref_template_id", "rt-a", "priority", 0,
                        "match_expr", "bot_id == 'bot-2'"));
        Map<String, Map<String, Object>> tpls = new HashMap<>();
        tpls.put("rt-a", templateRow("template_id", "rt-a"));
        tpls.put("rt-z", templateRow("template_id", "rt-z"));

        // When
        List<Map<String, Object>> entries = sync.buildServiceScopeIndex(fakeHandler(resources, tpls,
                containerRows()), "jid-1");

        // Then
        assertThat(entries).extracting(e -> e.get("scope_id"))
                .containsExactly("service-low", "service-a", "service-z");
        assertThat(entries.get(0).keySet()).containsExactly("scope_id", "priority", "ref_template_id", "match_expr");
        assertThat(RuntimeConfigSync.resolveServiceTemplateId(entries, "alice", "g-1", "bot-1")).isEqualTo("rt-a");
        assertThat(RuntimeConfigSync.resolveServiceTemplateId(entries.subList(0, 1), "alice", "g-1", "bot-1"))
                .isEmpty();
    }

    @Test
    void buildServiceScopeIndex_skipsDisabledExpiredAndUnusableScopes() {
        // Given
        List<Map<String, Object>> resources = List.of(
                resourceRow("resource_id", "svc-disabled", "ref_template_id", "rt-ok", "enabled", false),
                resourceRow("resource_id", "svc-expired", "ref_template_id", "rt-ok",
                        "expires_at", OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)),
                resourceRow("resource_id", "svc-disabled-tpl", "ref_template_id", "rt-off"),
                resourceRow("resource_id", "svc-unwireable", "ref_template_id", "rt-broken"),
                resourceRow("resource_id", "svc-unwireable-2", "ref_template_id", "rt-broken"),
                resourceRow("resource_id", "svc-ok", "ref_template_id", "rt-ok", "priority", 5));
        Map<String, Map<String, Object>> tpls = new HashMap<>();
        tpls.put("rt-ok", templateRow("template_id", "rt-ok"));
        tpls.put("rt-off", templateRow("template_id", "rt-off", "enabled", false));
        tpls.put("rt-broken", templateRow("template_id", "rt-broken", "main_container_id", null));
        DbHandler handler = fakeHandler(resources, tpls, containerRows());

        // When
        List<Map<String, Object>> entries = sync.buildServiceScopeIndex(handler, "jid-1");

        // Then
        assertThat(entries).extracting(e -> e.get("scope_id")).containsExactly("service-svc-ok");
        assertThat(entries.get(0)).containsEntry("priority", 5).containsEntry("ref_template_id", "rt-ok");
        // The usability of a template is memoised per template id.
        verify(handler, times(1)).get(eq(TEMPLATES), eq(Map.of("template_id", "rt-broken")));
    }

    @Test
    void scopeId_unsafeCharacters_replacedAndPrefixed() {
        // Given / When / Then
        assertThat(RuntimeConfigSync.scopeId("service-1")).isEqualTo("service-service-1");
        assertThat(RuntimeConfigSync.scopeId("a b/c")).isEqualTo("service-a-b-c");
        // Python: uuid.uuid5(uuid.NAMESPACE_URL, "---").hex
        assertThat(RuntimeConfigSync.scopeId("---")).isEqualTo("service-0dc8bd732c795f10ac5e72b6e7c77738");
        assertThat(RuntimeConfigSync.scopeId("中文")).isEqualTo("service-d484afe23c63521ea25b6295b8295982");
        assertThat(RuntimeConfigSync.scopeId("x".repeat(200))).hasSize(128);
    }

    // ------------------------------------------------------------------ match_expr -> rule groups

    @Test
    void matchExprToRuleGroups_andExpression_convertsToSingleGroup() {
        // Given / When
        String routing = RuntimeConfigSync.ruleGroupsToRoutingRules(
                ScopeMatchExprParser.matchExprToRuleGroups("bot_id == 'bot-1' and group_id in ['group-1']"));

        // Then
        assertThat(routing).isEqualTo("bot_id in ('bot-1') and group_id in ('group-1')");
    }

    @Test
    void matchExprToRuleGroups_listOfExpressions_joinsWithOr() {
        // Given / When
        String routing = RuntimeConfigSync.ruleGroupsToRoutingRules(ScopeMatchExprParser.matchExprToRuleGroups(
                List.of("user_id != 'u1' and group_id not in ('g1', \"g2\")", "bot_id in {'b'} or user_id == 'x'")));

        // Then
        assertThat(routing).isEqualTo(
                "(user_id not in ('u1') and group_id not in ('g1', 'g2')) or bot_id in ('b') or user_id in ('x')");
    }

    @Test
    void matchExprToRuleGroups_wildcards_returnEmpty() {
        // Given / When / Then
        assertThat(ScopeMatchExprParser.matchExprToRuleGroups(null)).isEmpty();
        assertThat(ScopeMatchExprParser.matchExprToRuleGroups("")).isEmpty();
        assertThat(ScopeMatchExprParser.matchExprToRuleGroups(List.of())).isEmpty();
    }

    @Test
    void matchExprToRuleGroups_unsupportedShapes_throwPythonMessages() {
        // Given / When / Then
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups(
                "user_id == 'a' and (group_id == 'g' or bot_id == 'b')"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("nested OR inside AND is not supported");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("tenant == 'a'"))
                .hasMessage("unsupported runtime scope field: tenant");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("'a' == user_id"))
                .hasMessage("runtime scope only supports a single comparison");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("'a' < user_id < 'b'"))
                .hasMessage("runtime scope only supports a single comparison");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("user_id in ()"))
                .hasMessage("runtime scope values must be non-empty strings");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("user_id in ('a', 1)"))
                .hasMessage("runtime scope values must be non-empty strings");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("user_id < 'a'"))
                .hasMessage("unsupported runtime scope operator");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("not user_id == 'a'"))
                .hasMessage("unsupported runtime scope match expression");
        assertThatThrownBy(() -> ScopeMatchExprParser.matchExprToRuleGroups("user_id =="))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ template wire (pure)

    private static Map<String, Object> container(String id, String image) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("container_id", id);
        c.put("name", id);
        c.put("image", image);
        return c;
    }

    @Test
    void serviceTemplateWireFromContainers_validRow_buildsSplitWire() {
        // Given
        List<Map<String, Object>> containers = List.of(container("c-agentserver", "agent:latest"),
                container("c-jiuwenbox", "box:latest"));

        // When
        Optional<RuntimeConfigSync.TemplateWire> wired =
                RuntimeConfigSync.serviceTemplateWireFromContainers(templateRow(), containers);

        // Then
        assertThat(wired).isPresent();
        Map<String, Object> tpl = wired.get().wire();
        assertThat(tpl.get("main_container_id")).isEqualTo("c-agentserver");
        assertThat(tpl.get("sidecar_container_ids")).isEqualTo(List.of("c-jiuwenbox"));
        assertThat(tpl.get("nodeName")).isEqualTo("arm-master");
        assertThat(tpl.get("fsGroup")).isEqualTo(1000);
        assertThat(tpl.get("namespace")).isEqualTo("");
        assertThat(tpl).doesNotContainKeys("node_name", "fs_group", "kubeconfig");
        assertThat(tpl.get("scope_concurrency")).isEqualTo(3);
        assertThat(tpl.get("min_idle_pods")).isEqualTo(0);
        assertThat(tpl.get("data")).isEqualTo(Map.of("demo", "svc"));
        assertThat(wired.get().containers()).hasSize(2);
    }

    @Test
    void serviceTemplateWireFromContainers_defaultsAndProbe_matchPython() {
        // Given a sparse row, a main container probe with timeoutSeconds and pod labels with non-string values
        Map<String, Object> sparse = row("template_id", "t", "main_container_id", " c-1 ",
                "data", Map.of("sse_path", "/from-data"), "pod_labels", Map.of("app", "x", "n", 1),
                "kubeconfig", "kc", "periodic_refresh_times", "not-a-list");
        Map<String, Object> main = container("c-1", "img");
        main.put("readinessProbe", Map.of("timeoutSeconds", 5, "periodSeconds", 3));

        // When
        Map<String, Object> wire = RuntimeConfigSync.serviceTemplateWireFromContainers(sparse, List.of(main))
                .orElseThrow().wire();
        List<Map<String, Object>> used = RuntimeConfigSync.serviceTemplateWireFromContainers(sparse, List.of(main))
                .orElseThrow().containers();

        // Then
        assertThat(wire).containsEntry("main_container_id", "c-1")
                .containsEntry("template_name", "")
                .containsEntry("enabled", true)
                .containsEntry("pod_name", "agentserver")
                .containsEntry("sse_path", "/from-data")
                .containsEntry("ready_timeout", 300)
                .containsEntry("ready_poll_interval", 2)
                .containsEntry("scope_concurrency", 3)
                .containsEntry("pod_concurrency", 2)
                .containsEntry("session_ttl", 60)
                .containsEntry("pod_ttl", 300)
                .containsEntry("min_idle_pods", 0)
                .containsEntry("message_timeout", 600)
                .containsEntry("periodic_refresh_enabled", false)
                .containsEntry("periodic_refresh_times", List.of())
                .containsEntry("periodic_refresh_timezone", "Asia/Shanghai")
                .containsEntry("kubeconfig", "kc")
                .containsEntry("pod_labels", Map.of("app", "x"))
                .doesNotContainKeys("sidecar_container_ids", "volumes", "nodeName", "fsGroup");
        assertThat(used.get(0).get("readinessProbe")).isEqualTo(Map.of("periodSeconds", 3));
        assertThat(main.get("readinessProbe")).isEqualTo(Map.of("timeoutSeconds", 5, "periodSeconds", 3));
    }

    @Test
    void serviceTemplateWireFromContainers_invalidInitSidecars_returnsEmpty() {
        // Given init sidecars that are not a duplicate-free subset of the sidecars
        List<Map<String, Object>> containers = List.of(container("c-agentserver", "a"), container("c-jiuwenbox", "b"));
        String initColumn = TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN;

        // When / Then
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(
                templateRow(initColumn, List.of("c-other")), containers)).isEmpty();
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(
                templateRow(initColumn, List.of("c-jiuwenbox", "c-jiuwenbox")), containers)).isEmpty();
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(
                templateRow(initColumn, List.of("c-jiuwenbox")), containers).orElseThrow().wire())
                .containsEntry("init_sidecar_container_ids", List.of("c-jiuwenbox"));
    }

    @Test
    void serviceTemplateWireFromContainers_missingSidecarOrEmptyImage_returnsEmpty() {
        // Given / When / Then
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(templateRow(),
                List.of(container("c-agentserver", "a")))).isEmpty();
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(templateRow(),
                List.of(container("c-agentserver", " "), container("c-jiuwenbox", "b")))).isEmpty();
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(row("template_id", ""),
                List.of())).isEmpty();
    }

    @Test
    void serviceTemplateWireFromContainers_missingMainContainer_returnsEmpty() {
        // Given / When / Then
        assertThat(RuntimeConfigSync.serviceTemplateWireFromContainers(templateRow(), List.of())).isEmpty();
    }

    // ------------------------------------------------------------------ test_runtime_config_validation.py

    private static Map<String, Object> validationTemplateRow(Object... overrides) {
        Map<String, Object> r = row(
                "template_id", "tpl-1",
                "main_container_id", "c-1",
                "sidecar_container_ids", null,
                "volumes", null,
                "enabled", true,
                "data", new LinkedHashMap<>());
        for (int i = 0; i < overrides.length; i += 2) {
            r.put((String) overrides[i], overrides[i + 1]);
        }
        return r;
    }

    private static Map<String, Object> containerWire(Object... overrides) {
        Map<String, Object> r = row(
                "container_id", "c-1",
                "name", "agent",
                "image", "agentserver:1.0",
                "volumeMounts", List.of(Map.of("name", "data", "mountPath", "/data")));
        for (int i = 0; i < overrides.length; i += 2) {
            r.put((String) overrides[i], overrides[i + 1]);
        }
        return r;
    }

    @Test
    void preflightTemplateBinding_undefinedVolume_raisesWithIssueDetail() {
        // Given / When / Then: the container mounts a volume the template does not define (issue #203)
        assertThatThrownBy(() -> RuntimeConfigSync.preflightTemplateBinding(validationTemplateRow(),
                List.of(containerWire())))
                .isInstanceOfSatisfying(TemplateValidationError.class, e -> {
                    assertThat(e.getCode()).isEqualTo("volume_mount_undefined");
                    assertThat(e.getFields()).containsEntry("name", "data");
                    assertThat(e.getMessage()).contains("data");
                });
    }

    @Test
    void preflightTemplateBinding_validCombination_passes() {
        // Given / When / Then
        assertThatCode(() -> RuntimeConfigSync.preflightTemplateBinding(validationTemplateRow("volumes",
                List.of(Map.of("name", "data", "hostPath", Map.of("path", "/tmp/data")))), List.of(containerWire())))
                .doesNotThrowAnyException();
    }

    @Test
    void preflightTemplateBinding_csiVolume_passes() {
        // Given a CSI volume source (csi.spiffe.io SPIRE workload API shape)
        Map<String, Object> row = validationTemplateRow("volumes", List.of(Map.of("name", "spire-workload-api",
                "csi", Map.of("driver", "csi.spiffe.io", "readOnly", true))));

        // When / Then
        assertThatCode(() -> RuntimeConfigSync.preflightTemplateBinding(row, List.of(containerWire("volumeMounts",
                List.of(Map.of("name", "spire-workload-api", "mountPath", "/run/secrets/workload-api"))))))
                .doesNotThrowAnyException();
    }

    @Test
    void preflightTemplateBinding_csiMissingDriver_rejected() {
        // Given
        Map<String, Object> row = validationTemplateRow("volumes", List.of(Map.of("name", "spire", "csi", Map.of())));

        // When / Then
        assertThatThrownBy(() -> RuntimeConfigSync.preflightTemplateBinding(row, List.of(containerWire())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("driver");
    }

    @Test
    void preflightTemplateBinding_disabledTemplate_skipped() {
        // Given / When / Then
        assertThatCode(() -> RuntimeConfigSync.preflightTemplateBinding(validationTemplateRow("enabled", false),
                List.of(containerWire()))).doesNotThrowAnyException();
    }

    @Test
    void validateRuntimeConfigPayload_undefinedVolume_aggregatesErrors() {
        // Given
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("containers", List.of(containerWire()));
        payload.put("templates", List.of(row("template_id", "tpl-1", "main_container_id", "c-1")));
        payload.put("scopes", List.of());

        // When
        List<Map<String, String>> errors = RuntimeConfigSync.validateRuntimeConfigPayload(payload);

        // Then
        assertThat(errors).isNotEmpty();
        assertThat(Validate.formatValidationErrors(errors)).contains("not defined in the template volumes");
    }

    // ------------------------------------------------------------------ test_runtime_validation_friendly.py

    private static Map<String, Object> friendlyTemplateRow(Object... overrides) {
        Map<String, Object> r = validationTemplateRow("volumes",
                List.of(Map.of("name", "data", "hostPath", Map.of("path", "/tmp/data"))));
        for (int i = 0; i < overrides.length; i += 2) {
            r.put((String) overrides[i], overrides[i + 1]);
        }
        return r;
    }

    private static Map<String, Object> friendlyContainer(Object... overrides) {
        Map<String, Object> r = containerWire(
                "ports", List.of(Map.of("name", "sse", "containerPort", 8766)),
                "env", List.of(Map.of("name", "A", "value", "1")));
        for (int i = 0; i < overrides.length; i += 2) {
            r.put((String) overrides[i], overrides[i + 1]);
        }
        return r;
    }

    @Test
    void preflightTemplateBinding_duplicateEnv_raisesStructuredError() {
        // Given / When / Then
        assertThatThrownBy(() -> RuntimeConfigSync.preflightTemplateBinding(friendlyTemplateRow(),
                List.of(friendlyContainer("env", List.of(Map.of("name", "QA_V_RUN", "value", "NEW"),
                        Map.of("name", "QA_V_RUN", "value", "OLD"))))))
                .isInstanceOfSatisfying(TemplateValidationError.class, e -> {
                    assertThat(e.getCode()).isEqualTo("duplicate_env_name");
                    assertThat(e.getFields()).containsEntry("name", "QA_V_RUN");
                });
    }

    @Test
    void preflightTemplateBinding_undefinedVolume_raisesStructuredError() {
        // Given / When / Then
        assertThatThrownBy(() -> RuntimeConfigSync.preflightTemplateBinding(friendlyTemplateRow("volumes", null),
                List.of(friendlyContainer())))
                .isInstanceOfSatisfying(TemplateValidationError.class, e -> {
                    assertThat(e.getCode()).isEqualTo("volume_mount_undefined");
                    assertThat(e.getFields()).containsEntry("name", "data");
                });
    }

    @Test
    void preflightTemplateBinding_unusedVolume_raisesStructuredError() {
        // Given / When / Then
        assertThatThrownBy(() -> RuntimeConfigSync.preflightTemplateBinding(friendlyTemplateRow("volumes", List.of(
                Map.of("name", "data", "hostPath", Map.of("path", "/tmp/data")),
                Map.of("name", "data1", "emptyDir", Map.of()))), List.of(friendlyContainer())))
                .isInstanceOfSatisfying(TemplateValidationError.class, e -> {
                    assertThat(e.getCode()).isEqualTo("volumes_not_mounted");
                    assertThat((List<?>) e.getFields().get("names")).asList().contains("data1");
                });
    }
}
