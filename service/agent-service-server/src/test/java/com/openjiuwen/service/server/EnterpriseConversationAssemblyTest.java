/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Repeats the conversations of the personal edition in the enterprise edition, whose agent pool keeps an agent for the
 * next turn, and covers what a kept agent must not carry over between the turns of a tenant.
 *
 * @since 2026-12-25
 */
@TestPropertySource(properties = "openjiuwen.agent-server.edition=enterprise")
@Import(EnterpriseConversationAssemblyTest.WithoutGateway.class)
class EnterpriseConversationAssemblyTest extends ConversationAssemblyTest {
    /** MCP templates by instance, in the form of {@code mcp.servers[]}. */
    private static final Map<String, List<Map<String, Object>>> MCP_TEMPLATES = new ConcurrentHashMap<>();

    /** The instances whose extension templates were asked for. */
    private static final List<String> EXTENSION_READS = new CopyOnWriteArrayList<>();

    private static final EnterpriseAgentOptions TEMPLATES = new EnterpriseAgentOptions() {
        @Override
        public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
            return Optional.empty();
        }

        @Override
        public List<Map<String, Object>> mcpServers(String botId) {
            return MCP_TEMPLATES.getOrDefault(botId, List.of());
        }

        @Override
        public List<Map<String, Object>> extensionConfig(String botId) {
            EXTENSION_READS.add(botId);
            return List.of(Map.of("template_name", "extension", "enabled", true));
        }

        @Override
        public Optional<Map<String, Object>> permissionPolicy(String botId) {
            return Optional.empty();
        }

        @Override
        public boolean hasConfig(String botId) {
            return false;
        }
    };

    /** The enterprise edition without a gateway database: only the MCP templates above apply. */
    @TestConfiguration
    static class WithoutGateway {
        @Bean
        GatewayAccess gatewayAccess() {
            return GatewayAccess.NONE;
        }

        @Bean
        EnterpriseAgentOptions enterpriseAgentOptions() {
            return TEMPLATES;
        }
    }

    @AfterEach
    void removeTemplates() {
        MCP_TEMPLATES.clear();
        EXTENSION_READS.clear();
    }

    /**
     * Agent-core would show a server of one agent to every agent of the process.
     *
     * @throws IOException when the MCP server of the test cannot start
     */
    @Test
    void chat_serverOfATemplate_isSeenByItsInstanceOnly() throws IOException {
        E2ARequestContext.TenantIdentity sameUser = new E2ARequestContext.TenantIdentity(TENANT.groupId(), "bot-2",
                TENANT.userId());
        E2ARequestContext.TenantIdentity stranger = new E2ARequestContext.TenantIdentity("group-3", "bot-3", "user-3");
        try (EchoMcpServer server = new EchoMcpServer()) {
            MCP_TEMPLATES.put(TENANT.botId(), List.of(template("docs", server.url())));
            String session = createSession(TENANT);

            chat(TENANT, session, Map.of("query", "one"));
            chat(sameUser, createSession(sameUser), Map.of("query", "two"));
            chat(stranger, createSession(stranger), Map.of("query", "three", "mcp", List.of("docs")));
            chat(TENANT, session, Map.of("query", "four"));

            assertThat(tools(0)).contains("mcp_docs_echo");
            assertThat(tools(1)).doesNotContain("mcp_docs_echo");
            assertThat(tools(2)).doesNotContain("mcp_docs_echo");
            assertThat(tools(3)).contains("mcp_docs_echo");
        }
    }

    @Test
    void chat_keptAgent_readsTheExtensionTemplatesEveryTurn() {
        String session = createSession(TENANT);

        chat(TENANT, session, Map.of("query", "one"));
        chat(TENANT, session, Map.of("query", "two"));

        assertThat(EXTENSION_READS).containsExactly(TENANT.botId(), TENANT.botId());
    }

    @Test
    void chat_serverOfATemplateIsBroken_onlyTheTurnThatSelectsItFails() {
        MCP_TEMPLATES.put(TENANT.botId(), List.of(template("docs", "http://127.0.0.1:1/mcp")));
        String session = createSession(TENANT);

        chat(TENANT, session, Map.of("query", "one"));
        assertThat(tools(0)).isNotEmpty().doesNotContain("mcp_docs_echo");

        MODEL_REQUESTS.clear();
        List<String> frames = send(TENANT, session, Map.of("query", "two", "mcp", List.of("docs")));
        assertThat(MODEL_REQUESTS).isEmpty();
        assertThat(frames).anySatisfy(frame -> assertThat(frame).contains("event_type=chat.error",
                "code=enterprise_preset_mcp_unavailable", "mcp_names=[docs]",
                "error=Requested MCP capability unavailable: docs"));
    }

    private static Map<String, Object> template(String name, String url) {
        return Map.of("name", name, "transport", "http", "url", url);
    }

    @Test
    void chat_skillAddedAndSwitchedOff_followAtTheNextMessageOfTheTenant() throws IOException {
        String session = createSession(TENANT);
        chat(TENANT, session, Map.of("query", "one"));
        assertThat(systemPrompt()).contains("tenant-skill").doesNotContain("late-skill");

        writeSkill(ExtensionPaths.enterprise(data, TenantKey.of(TENANT.groupId(), TENANT.botId(), TENANT.userId()))
                .skillsDirectory(), "late-skill");
        MODEL_REQUESTS.clear();
        chat(TENANT, session, Map.of("query", "two"));
        assertThat(systemPrompt()).contains("tenant-skill", "late-skill");

        assertThat(handler.skills(request(TENANT, "skills.toggle", "name", "late-skill", "enabled", false))
                .isSuccess()).isTrue();
        MODEL_REQUESTS.clear();
        chat(TENANT, session, Map.of("query", "three"));
        assertThat(systemPrompt()).contains("tenant-skill").doesNotContain("late-skill");
    }

    @Test
    void chat_serverSelectedForOneTurn_isGoneFromTheNextTurnOfTheTenant() throws IOException {
        try (EchoMcpServer server = new EchoMcpServer()) {
            connect(TENANT, "echo-tenant", server);
            String session = createSession(TENANT);

            chat(TENANT, session, Map.of("query", "one"));
            chat(TENANT, session, Map.of("query", "two", "mcp", List.of("echo-tenant")));
            chat(TENANT, session, Map.of("query", "three", "mcp", List.of()));

            assertThat(tools(0)).doesNotContain("mcp_echo-tenant_echo");
            assertThat(tools(1)).contains("mcp_echo-tenant_echo");
            assertThat(tools(2)).doesNotContain("mcp_echo-tenant_echo");
        }
    }
}
