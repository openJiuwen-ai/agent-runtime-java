/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.util.List;

/**
 * Repeats the conversations of the personal edition in the enterprise edition, whose agent pool keeps an agent for the
 * next turn, and covers what a kept agent must not carry over between the turns of a tenant.
 *
 * @since 2026-12-25
 */
@TestPropertySource(properties = "openjiuwen.agent-server.edition=enterprise")
@Import(EnterpriseConversationAssemblyTest.WithoutGateway.class)
class EnterpriseConversationAssemblyTest extends ConversationAssemblyTest {

    /** The enterprise edition without a gateway database: no template applies, every other part is the real one. */
    @TestConfiguration
    static class WithoutGateway {
        @Bean
        GatewayAccess gatewayAccess() {
            return GatewayAccess.NONE;
        }

        @Bean
        EnterpriseAgentOptions enterpriseAgentOptions() {
            return EnterpriseAgentOptions.EMPTY;
        }
    }

    @Test
    void chat_skillAddedAndSwitchedOff_followAtTheNextMessageOfTheTenant() throws IOException {
        String session = createSession(TENANT);
        chat(TENANT, session, "query", "one");
        assertThat(systemPrompt()).contains("tenant-skill").doesNotContain("late-skill");

        writeSkill(ExtensionPaths.enterprise(data, TenantKey.of(TENANT.groupId(), TENANT.botId(), TENANT.userId()))
                .skillsDirectory(), "late-skill");
        MODEL_REQUESTS.clear();
        chat(TENANT, session, "query", "two");
        assertThat(systemPrompt()).contains("tenant-skill", "late-skill");

        assertThat(handler.skills(request(TENANT, "skills.toggle", "name", "late-skill", "enabled", false))
                .isSuccess()).isTrue();
        MODEL_REQUESTS.clear();
        chat(TENANT, session, "query", "three");
        assertThat(systemPrompt()).contains("tenant-skill").doesNotContain("late-skill");
    }

    @Test
    void chat_serverSelectedForOneTurn_isGoneFromTheNextTurnOfTheTenant() throws IOException {
        try (EchoMcpServer server = new EchoMcpServer()) {
            connect(TENANT, "echo-tenant", server);
            String session = createSession(TENANT);

            chat(TENANT, session, "query", "one");
            chat(TENANT, session, "query", "two", "mcp", List.of("echo-tenant"));
            chat(TENANT, session, "query", "three", "mcp", List.of());

            assertThat(tools(0)).doesNotContain("mcp_echo-tenant_echo");
            assertThat(tools(1)).contains("mcp_echo-tenant_echo");
            assertThat(tools(2)).doesNotContain("mcp_echo-tenant_echo");
        }
    }
}
