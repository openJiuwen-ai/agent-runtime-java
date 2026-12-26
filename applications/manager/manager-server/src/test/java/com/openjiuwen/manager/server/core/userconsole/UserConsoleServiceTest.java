/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantService;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

/**
 * Port of tests/unit_tests/test_user_console_group_authorization.py.
 *
 * <p>The Python tests patch {@code _load_orgs}; here the organization lookup is served by a loopback HTTP server
 * standing in for the identity service ({@code GET /v1/auth/me/orgs}), so the real {@code _load_orgs} port runs.
 * {@code runtime_config_sync.service_template_wire} is stubbed on a spy of the real {@link RuntimeConfigSync}.
 *
 * @since 2026-12-18
 */
class UserConsoleServiceTest {
    private static final String BEARER = "Bearer t";

    private HttpServer identity;

    private final AtomicReference<String> orgsBody = new AtomicReference<>("{\"orgs\": []}");

    private final AtomicReference<String> seenAuthorization = new AtomicReference<>();

    private DbHandler handler;

    private InstanceGrantService grants;

    private RuntimeConfigSync runtimeConfigSync;

    private UserConsoleService service;

    private final List<Map<String, Object>> agentResources = new ArrayList<>();

    private final List<Map<String, Object>> serviceResources = new ArrayList<>();

    private final Map<String, Map<String, Object>> serviceTemplates = new HashMap<>();

    private final List<Map<String, Object>> instances = new ArrayList<>();

    private final List<Map<String, Object>> agentTemplates = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        identity = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        identity.createContext("/v1/auth/me/orgs", exchange -> {
            seenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = orgsBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        identity.start();
        String publicKeyUrl = "http://127.0.0.1:" + identity.getAddress().getPort() + "/v1/auth/public_key";
        Settings settings = new Settings(key -> "IDENTITY_PUBLIC_KEY_URL".equals(key) ? publicKeyUrl : null);

        instances.add(instance("gw-1", "Cluster One"));
        handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenAnswer(inv -> {
            String table = inv.getArgument(0);
            Map<?, ?> filters = inv.getArgument(1);
            Object jid = filters == null ? null : filters.get("cluster_id");
            List<Map<String, Object>> source;
            switch (table) {
                case "instance_info":
                    return instances;
                case "agent_template":
                    return agentTemplates;
                case "agent_definition":
                    return List.of();
                case "instance_service_resource":
                    source = serviceResources;
                    break;
                default:
                    source = agentResources;
                    break;
            }
            return source.stream().filter(row -> jid == null || jid.equals(row.get("cluster_id")))
                    .collect(Collectors.toList());
        });
        when(handler.get(anyString(), anyMap())).thenAnswer(inv -> {
            String table = inv.getArgument(0);
            Map<?, ?> filters = inv.getArgument(1);
            if ("service_config_template".equals(table)) {
                return Optional.ofNullable(serviceTemplates.get(String.valueOf(filters.get("template_id"))));
            }
            return Optional.empty();
        });

        grants = mock(InstanceGrantService.class);
        // Common patches: user alice is granted gw-1 and admitted.
        when(grants.listInstancesFor(eq("user"), any())).thenReturn(Map.of("alice", List.of("gw-1")));
        when(grants.listInstancesFor(eq("org"), any())).thenReturn(Map.of());
        when(grants.isAdmitted(anyString(), anyString(), any())).thenReturn(true);

        runtimeConfigSync = spy(new RuntimeConfigSync(mock(ServiceConfigContainer.class), mock(Client.class),
                new MockEnvironment()));
        // service_template_wire -> ({}, []) for every template.
        doAnswer(inv -> Optional.of(new RuntimeConfigSync.TemplateWire(Map.of(), List.of())))
                .when(runtimeConfigSync).serviceTemplateWire(any(), any(), isNull());

        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC));
        service = new UserConsoleService(handler, grants, runtimeConfigSync, settings, new ObjectMapper(),
                beans.getBeanProvider(Clock.class));
    }

    @AfterEach
    void tearDown() {
        identity.stop(0);
    }

    /** Stable UUID-shaped template id for a label. */
    private static String uuid(String label) {
        return UUID.nameUUIDFromBytes(label.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Map<String, Object> resource(String resourceId, String resourceName, String refTemplateId,
            Object matchExpr) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", "gw-1");
        row.put("resource_id", resourceId);
        row.put("resource_name", resourceName == null || resourceName.isEmpty() ? resourceId : resourceName);
        row.put("ref_template_id", refTemplateId);
        row.put("match_expr", matchExpr == null ? List.of() : matchExpr);
        row.put("enabled", true);
        row.put("expires_at", null);
        return row;
    }

    private static Map<String, Object> serviceResource(String resourceId, String refTemplateId, int priority) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", "gw-1");
        row.put("resource_id", resourceId);
        row.put("ref_template_id", refTemplateId);
        row.put("priority", priority);
        row.put("match_expr", List.of());
        row.put("enabled", true);
        row.put("expires_at", null);
        return row;
    }

    private void serviceTemplate(String templateId, boolean enabled) {
        Map<String, Object> row = new HashMap<>();
        row.put("template_id", templateId);
        row.put("enabled", enabled);
        serviceTemplates.put(templateId, row);
    }

    private static Map<String, Object> instance(String clusterId, String clusterName) {
        Map<String, Object> row = new HashMap<>();
        row.put("cluster_id", clusterId);
        row.put("cluster_name", clusterName);
        return row;
    }

    private static Map<String, Object> agentTemplate(String templateId, Object data) {
        Map<String, Object> row = new HashMap<>();
        row.put("template_id", templateId);
        row.put("data", data);
        return row;
    }

    /** Common patch of the Python tests: the identity service returns organization g-1. */
    private void orgsG1() {
        orgsBody.set("{\"orgs\": [{\"group_id\": \"g-1\", \"display_name\": \"Group One\"}]}");
    }

    @Test
    void listAccessibleContexts_groupAndUserExpressions_enumeratesMatchingContexts() {
        // Given
        String agentTpl = uuid("agent-tpl-A");
        agentResources.add(resource("bot-sales", "Sales", agentTpl, "group_id in ('g-sales')"));
        agentResources.add(resource("bot-alice", "Alice", agentTpl, "user_id == 'alice'"));
        agentResources.add(resource("bot-all", "All", agentTpl, List.of()));
        orgsBody.set("{\"orgs\": [{\"group_id\": \"g-sales\", \"display_name\": \"Sales Group\"},"
                + " {\"group_id\": \"g-other\", \"display_name\": \"Other Group\"}]}");
        when(grants.listInstancesFor(eq("org"), any()))
                .thenReturn(Map.of("g-sales", List.of("gw-1"), "g-other", List.of()));

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-sales", "g-other"),
                BEARER);

        // Then
        Set<List<Object>> keys = result.stream()
                .map(x -> List.of(x.get("bot_id"), x.get("group_id"), x.get("user_id")))
                .collect(Collectors.toSet());
        assertThat(keys).contains(List.of("bot-sales", "g-sales", "alice"), List.of("bot-alice", "g-sales", "alice"),
                List.of("bot-alice", "g-other", "alice"), List.of("bot-all", "g-sales", "alice"),
                List.of("bot-all", "g-other", "alice"));
        assertThat(keys).doesNotContain(List.of("bot-sales", "g-other", "alice"));
        assertThat(result).allSatisfy(x -> {
            assertThat(x.get("cluster_id")).isEqualTo("gw-1");
            assertThat(x.get("cluster_name")).isEqualTo("Cluster One");
        });
        Map<String, Object> sales = result.stream().filter(x -> "bot-sales".equals(x.get("bot_id"))).findFirst()
                .orElseThrow();
        // The name comes from the resource configuration name (resource_name).
        assertThat(sales.get("agent_name")).isEqualTo("Sales");
        assertThat(sales.get("agent_id")).isEqualTo(AgentIdentity.buildAgentId("", agentTpl));
        assertThat(sales.get("group_name")).isEqualTo("Sales Group");
        assertThat(seenAuthorization.get()).isEqualTo(BEARER);
    }

    @Test
    void listAccessibleContexts_noOrganization_returnsUnconfiguredAgent() {
        // Given: no organizations and no JWT groups
        agentResources.add(resource("bot-1", "", "", List.of()));

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of(), null);

        // Then: no manager agent template is required; the name falls back to the resource name.
        assertThat(result).hasSize(1);
        assertThat(result.get(0).get("bot_id")).isEqualTo("bot-1");
        assertThat(result.get(0).get("agent_name")).isEqualTo("bot-1");
        assertThat(result.get(0).get("group_id")).isEqualTo("__none__");
        assertThat(result.get(0).get("group_name")).isEqualTo("\u65e0\u7ec4\u7ec7");
    }

    @Test
    void listAccessibleContexts_notAdmitted_emptyWithoutResourceQueries() {
        // Given
        orgsBody.set("{\"orgs\": [{\"group_id\": \"g-sales\", \"display_name\": \"Sales Group\"}]}");
        when(grants.isAdmitted(anyString(), anyString(), any())).thenReturn(false);

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-sales"), BEARER);

        // Then
        assertThat(result).isEmpty();
        verify(handler, never()).listRecords(anyString(), anyMap(), anyInt(), anyInt());
    }

    @Test
    void listAccessibleContexts_adminWithoutGrant_noBypass() {
        // Given: platform admins also go through instance_grant
        orgsBody.set("{\"orgs\": [{\"group_id\": \"g-any\", \"display_name\": \"Any\"}]}");
        when(grants.listInstancesFor(eq("user"), any())).thenReturn(Map.of());
        when(grants.isAdmitted(anyString(), anyString(), any())).thenReturn(false);

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("admin", List.of("g-any"), BEARER);

        // Then
        assertThat(result).isEmpty();
    }

    @Test
    void listAccessibleContexts_runtimeScopes_firstFitByPriority() {
        // Given
        String runtimeA = uuid("runtime-A");
        String runtimeB = uuid("runtime-B");
        String agentTpl = uuid("agent-tpl-A");
        agentResources.add(resource("bot-1", "", agentTpl, List.of()));
        serviceResources.add(serviceResource("svc-low", runtimeB, 10));
        serviceResources.add(serviceResource("svc-high", runtimeA, 1));
        serviceTemplate(runtimeA, true);
        serviceTemplate(runtimeB, true);
        orgsG1();

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-1"), BEARER);

        // Then
        assertThat(result).hasSize(1);
        Map<String, Object> item = result.get(0);
        assertThat(item.get("agent_template_id")).isEqualTo(agentTpl);
        assertThat(item.get("runtime_template_id")).isEqualTo(runtimeA);
        assertThat(item.get("agent_id")).isEqualTo(AgentIdentity.buildAgentId(runtimeA, agentTpl));
        assertThat(item.get("agent_name")).isEqualTo("bot-1");
        assertThat(item.get("resource_name")).isEqualTo("bot-1");
    }

    @Test
    void listAccessibleContexts_priorityTie_breaksByScopeId() {
        // Given
        String runtimeA = uuid("runtime-A");
        String runtimeZ = uuid("runtime-Z");
        String agentTpl = uuid("agent-tpl-A");
        agentResources.add(resource("bot-1", "", agentTpl, null));
        serviceResources.add(serviceResource("z", runtimeZ, 1));
        serviceResources.add(serviceResource("a", runtimeA, 1));
        serviceTemplate(runtimeA, true);
        serviceTemplate(runtimeZ, true);
        orgsG1();

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-1"), BEARER);

        // Then
        assertThat(result.get(0).get("runtime_template_id")).isEqualTo(runtimeA);
        assertThat(result.get(0).get("agent_id")).isEqualTo(AgentIdentity.buildAgentId(runtimeA, agentTpl));
        assertThat(result.get(0).get("agent_name")).isEqualTo("bot-1");
    }

    @Test
    void listAccessibleContexts_unusableRuntimeScopes_skipped() {
        // Given
        String agentTpl = uuid("agent-tpl-A");
        String runtimeOk = uuid("runtime-ok");
        Map<String, String> ids = new LinkedHashMap<>();
        for (String name : List.of("runtime-disabled", "runtime-expired", "runtime-bot2", "runtime-disabled-tpl",
                "runtime-unwireable")) {
            ids.put(name, uuid(name));
        }
        agentResources.add(resource("bot-1", "", agentTpl, null));
        Map<String, Object> disabled = serviceResource("svc-disabled", ids.get("runtime-disabled"), 0);
        disabled.put("enabled", false);
        Map<String, Object> expired = serviceResource("svc-expired", ids.get("runtime-expired"), 0);
        expired.put("expires_at", OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC));
        Map<String, Object> bot2 = serviceResource("svc-bot2", ids.get("runtime-bot2"), 0);
        bot2.put("match_expr", "bot_id == 'bot-2'");
        serviceResources.addAll(List.of(disabled, expired, bot2,
                serviceResource("svc-disabled-tpl", ids.get("runtime-disabled-tpl"), 0),
                serviceResource("svc-unwireable", ids.get("runtime-unwireable"), 0),
                serviceResource("svc-ok", runtimeOk, 5)));
        serviceTemplate(ids.get("runtime-disabled"), false);
        serviceTemplate(ids.get("runtime-expired"), true);
        serviceTemplate(ids.get("runtime-bot2"), true);
        serviceTemplate(ids.get("runtime-disabled-tpl"), false);
        serviceTemplate(ids.get("runtime-unwireable"), true);
        serviceTemplate(runtimeOk, true);
        doAnswer(inv -> {
            Map<?, ?> template = inv.getArgument(1);
            if (ids.get("runtime-unwireable").equals(template.get("template_id"))) {
                return Optional.empty();
            }
            return Optional.of(new RuntimeConfigSync.TemplateWire(Map.of(), List.of()));
        }).when(runtimeConfigSync).serviceTemplateWire(any(), any(), isNull());
        orgsG1();

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-1"), BEARER);

        // Then
        assertThat(result.get(0).get("runtime_template_id")).isEqualTo(runtimeOk);
        assertThat(result.get(0).get("agent_id")).isEqualTo(AgentIdentity.buildAgentId(runtimeOk, agentTpl));
        assertThat(result.get(0).get("agent_name")).isEqualTo("bot-1");
    }

    @Test
    void listAccessibleContexts_noRuntimeScope_emptyRuntimeTemplate() {
        // Given
        String agentTpl = uuid("agent-tpl-A");
        agentResources.add(resource("bot-1", "", agentTpl, null));
        orgsG1();

        // When
        Map<String, Object> item = service.listAccessibleContexts("alice", List.of("g-1"), BEARER).get(0);

        // Then
        assertThat(item.get("runtime_template_id")).isEqualTo("");
        assertThat(item.get("agent_id")).isEqualTo(AgentIdentity.buildAgentId("", agentTpl));
        assertThat(item.get("agent_name")).isEqualTo("bot-1");
    }

    @Test
    void listAccessibleContexts_nonUuidTemplate_returnedWithEmptyAgentId() {
        // Given
        agentResources.add(resource("bot-1", "Sales", "legacy-tpl", null));
        orgsG1();

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-1"), BEARER);

        // Then: a non-UUID template cannot derive agent_id, but the combination is still returned.
        assertThat(result).hasSize(1);
        assertThat(result.get(0).get("agent_id")).isEqualTo("");
        assertThat(result.get(0).get("agent_template_id")).isEqualTo("legacy-tpl");
        assertThat(result.get(0).get("agent_name")).isEqualTo("Sales");
    }

    @Test
    void listAccessibleContextsWithMeta_nothingMatches_noGrant() {
        // Given
        agentResources.add(resource("bot-1", "", uuid("agent-tpl-A"), "group_id == 'other'"));
        orgsG1();

        // When
        Map<String, Object> data = service.listAccessibleContextsWithMeta("alice", List.of("g-1"), BEARER);

        // Then
        assertThat((List<?>) data.get("contexts")).isEmpty();
        assertThat(data.get("empty_reason")).isEqualTo("no_grant");
    }

    @Test
    void listAccessibleContextsWithMeta_contextsPresent_emptyReasonNull() {
        // Given
        agentResources.add(resource("bot-1", "", uuid("agent-tpl-A"), List.of()));
        orgsG1();

        // When
        Map<String, Object> data = service.listAccessibleContextsWithMeta("alice", List.of("g-1"), BEARER);

        // Then
        assertThat((List<?>) data.get("contexts")).hasSize(1);
        assertThat(data).containsEntry("empty_reason", null);
    }

    @Test
    void listAccessibleContexts_templateFlags_onlyJsonTrueEnables() {
        // Given
        String[] flagKeys = {"upload_local_skill", "allow_custom_connector", "allow_skill_publish"};
        String[] outKeys = {"allow_local_skill_upload", "allow_custom_connector", "allow_skill_publish"};
        for (int i = 0; i < flagKeys.length; i++) {
            String flag = flagKeys[i];
            String enabledTpl = uuid(flag + "-on");
            String disabledTpl = uuid(flag + "-off");
            String missingTpl = uuid(flag + "-missing");
            String stringTpl = uuid(flag + "-string");
            agentTemplates.add(agentTemplate(enabledTpl, Map.of(flag, true)));
            agentTemplates.add(agentTemplate(disabledTpl, Map.of()));
            agentTemplates.add(agentTemplate(missingTpl, null));
            agentTemplates.add(agentTemplate(stringTpl, Map.of(flag, "true")));
            agentResources.add(resource("bot-" + flag + "-on", "", enabledTpl, null));
            agentResources.add(resource("bot-" + flag + "-off", "", disabledTpl, null));
            agentResources.add(resource("bot-" + flag + "-missing", "", missingTpl, null));
            agentResources.add(resource("bot-" + flag + "-string", "", stringTpl, null));
        }
        // A JSON string payload is decoded like Python json.loads.
        String jsonTpl = uuid("json-string-payload");
        agentTemplates.add(agentTemplate(jsonTpl, "{\"allow_skill_publish\": true}"));
        agentResources.add(resource("bot-json", "", jsonTpl, null));
        orgsG1();

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-1"), BEARER);

        // Then
        assertThat(result).hasSize(13);
        for (int i = 0; i < flagKeys.length; i++) {
            String flag = flagKeys[i];
            for (Map<String, Object> item : result) {
                String botId = (String) item.get("bot_id");
                boolean expected = botId.equals("bot-" + flag + "-on")
                        || ("allow_skill_publish".equals(flag) && botId.equals("bot-json"));
                assertThat(item.get(outKeys[i])).as(botId + " " + outKeys[i]).isEqualTo(expected);
            }
        }
    }

    @Test
    void listAccessibleContexts_expiredOrDisabledGrant_skipped() {
        // Given
        Map<String, Object> expired = resource("bot-expired", "", "", null);
        expired.put("expires_at", "2026-01-01T00:00:00Z");
        Map<String, Object> disabled = resource("bot-disabled", "", "", null);
        disabled.put("enabled", 0);
        Map<String, Object> future = resource("bot-future", "", "", null);
        future.put("expires_at", "2027-01-01 00:00:00");
        Map<String, Object> garbage = resource("bot-garbage", "", "", null);
        garbage.put("expires_at", " 2020-01-01T00:00:00");
        agentResources.addAll(List.of(expired, disabled, future, garbage));
        orgsG1();

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of("g-1"), BEARER);

        // Then: unparsable expiry values never expire (Python fromisoformat ValueError -> False)
        assertThat(result).extracting(x -> x.get("bot_id")).containsExactly("bot-future", "bot-garbage");
    }

    @Test
    void listAccessibleContexts_ordering_sortedByAgentNameThenGroup() {
        // Given
        agentResources.add(resource("bot-b", "beta", "", null));
        agentResources.add(resource("bot-a", "Alpha", "", null));
        agentResources.add(resource("bot-c", "alpha", "", null));
        orgsBody.set("{\"orgs\": [{\"group_id\": \"g-2\", \"name\": \"Zed\"}, {\"group_id\": \"g-1\"}]}");

        // When
        List<Map<String, Object>> result = service.listAccessibleContexts("alice", List.of(), BEARER);

        // Then: code-point order ("A" < "a"); group_name falls back to name, then to the id
        assertThat(result).extracting(x -> x.get("agent_name") + "/" + x.get("group_name"))
                .containsExactly("Alpha/Zed", "Alpha/g-1", "alpha/Zed", "alpha/g-1", "beta/Zed", "beta/g-1");
    }

    @Test
    void userCanAccessContext_matchingTriple_true() {
        // Given
        agentResources.add(resource("bot-1", "", "", null));
        orgsG1();

        // When / Then
        assertThat(service.userCanAccessContext("alice", "gw-1", "g-1", "bot-1", List.of("g-1"), BEARER)).isTrue();
        assertThat(service.userCanAccessContext("alice", "gw-1", "g-2", "bot-1", List.of("g-1"), BEARER)).isFalse();
        assertThat(service.userCanAccessContext("alice", "gw-1", "g-1", " ", List.of("g-1"), BEARER)).isFalse();
    }

    @Test
    void userCanAccessInstance_admittedCluster_true() {
        // Given / When / Then
        assertThat(service.userCanAccessInstance(" alice ", " gw-1 ", List.of(" g-1 ", ""))).isTrue();
        assertThat(service.userCanAccessInstance("alice", "gw-2", null)).isFalse();
        assertThat(service.userCanAccessInstance("alice", "  ", null)).isFalse();
        verify(grants).isAdmitted("gw-1", "alice", Set.of("g-1"));
    }
}
