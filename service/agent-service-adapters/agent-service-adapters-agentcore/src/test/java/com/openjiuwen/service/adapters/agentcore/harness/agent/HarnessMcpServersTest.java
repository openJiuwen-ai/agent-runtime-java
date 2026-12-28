/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Verifies the port of the Python {@code build_mcp_server_config}: the entry rules, the placeholder
 * resolution and the server id that keeps two owners apart.
 */
class HarnessMcpServersTest {
    private final HarnessMcpServers servers = new HarnessMcpServers(name -> "ENV_OF".equals(name)
            ? "secret-value" : null);

    @Test
    void aRemoteEntryBecomesAStreamableServerWithItsHeaders() {
        var config = servers.build("enterprise-bot-1", Map.of("name", "docs", "transport", "http",
                "url", "https://mcp.example.com/mcp", "headers", Map.of("Authorization", "Bearer token-1")))
                .orElseThrow();

        assertThat(config.getServerName()).isEqualTo("docs");
        assertThat(config.getClientType()).isEqualTo("streamable_http");
        assertThat(config.getServerPath()).isEqualTo("https://mcp.example.com/mcp");
        assertThat(config.getAuthHeaders()).containsEntry("Authorization", "Bearer token-1");
    }

    @Test
    void specsCarryEverySettingOfAnEntry() {
        assertThat(servers.specs(List.of(
                Map.of("name", "docs", "transport", "streamable_http", "url", "https://e.com/mcp", "timeout_s", 1.5,
                        "headers", Map.of("Authorization", "Bearer ${ENV_OF}")),
                Map.of("name", "no-address", "transport", "sse"),
                Map.of("name", "events", "transport", "sse", "url", "https://e.com/sse", "timeout_s", "soon"),
                Map.of("name", "files", "transport", "stdio", "command", "npx", "args", List.of("-y"), "cwd", "/srv",
                        "env", Map.of("T", "${ENV_OF}"), "timeout_s", "-1"))))
                .containsExactly(
                        new McpServerSpec("docs", "streamable-http", "", List.of(), Map.of(), "https://e.com/mcp",
                                Map.of("Authorization", "Bearer secret-value"), Duration.ofMillis(1500)),
                        new McpServerSpec("events", "sse", "", List.of(), Map.of(), "https://e.com/sse", Map.of(),
                                null),
                        new McpServerSpec("files", "stdio", "npx", List.of("-y"), Map.of("T", "secret-value"), "",
                                Map.of(), null, "/srv"));
        assertThat(servers.specs(null)).isEmpty();
    }

    @Test
    void transportAliasesResolveToTheSameClientType() {
        for (String transport : List.of("streamable-http", "streamable_http", "HTTP")) {
            assertThat(servers.build("scope", Map.of("name", "docs", "transport", transport,
                    "url", "https://mcp.example.com")).orElseThrow().getClientType())
                    .as(transport).isEqualTo("streamable_http");
        }
        assertThat(servers.build("scope", Map.of("name", "events", "transport", "sse",
                "url", "https://mcp.example.com/sse")).orElseThrow().getClientType()).isEqualTo("sse");
    }

    @Test
    void aStdioEntryCarriesItsProcessParameters() {
        var config = servers.build("enterprise-bot-1", Map.of("name", "files", "transport", "stdio",
                "command", "npx", "args", List.of("-y", "server"), "cwd", "/srv/tools",
                "env", Map.of("TOKEN", "${ENV_OF}"))).orElseThrow();

        assertThat(config.getClientType()).isEqualTo("stdio");
        assertThat(config.getServerPath()).isEqualTo("stdio://files");
        assertThat(config.getParams()).containsEntry("command", "npx")
                .containsEntry("args", List.of("-y", "server"))
                .containsEntry("cwd", "/srv/tools")
                .containsEntry("env", Map.of("TOKEN", "secret-value"));
    }

    @Test
    void anUnsetVariableLeavesThePlaceholderAsWritten() {
        var config = servers.build("scope", Map.of("name", "docs", "transport", "sse",
                "url", "https://mcp.example.com?token=${NOT_SET}")).orElseThrow();

        assertThat(config.getServerPath()).isEqualTo("https://mcp.example.com?token=${NOT_SET}");
    }

    @Test
    void unusableEntriesAreSkippedAndTheOthersKept() {
        List<Map<String, Object>> entries = List.of(
                Map.of("name", "no-transport", "url", "https://mcp.example.com"),
                Map.of("name", "no-url", "transport", "sse"),
                Map.of("name", "no-command", "transport", "stdio"),
                Map.of("transport", "sse", "url", "https://mcp.example.com"),
                Map.of("name", "kept", "transport", "sse", "url", "https://mcp.example.com"));

        assertThat(servers.build("scope", entries)).extracting(config -> config.getServerName())
                .containsExactly("kept");
        assertThat(servers.build("scope", List.of())).isEmpty();
    }

    @Test
    void theServerIdSeparatesTwoOwnersAndFollowsAChangedSetting() {
        Map<String, Object> entry = Map.of("name", "docs", "transport", "sse", "url", "https://a.example.com");
        String first = servers.build("enterprise-bot-1", entry).orElseThrow().getServerId();
        String otherOwner = servers.build("enterprise-bot-2", entry).orElseThrow().getServerId();
        String changed = servers.build("enterprise-bot-1",
                Map.of("name", "docs", "transport", "sse", "url", "https://b.example.com")).orElseThrow()
                .getServerId();

        // Agent Core reuses a registration by server id: the same settings of one owner must map to the
        // same id, and nothing else may.
        assertThat(first).startsWith("mcp_enterprise_bot_1_docs_");
        assertThat(servers.build("enterprise-bot-1", entry).orElseThrow().getServerId()).isEqualTo(first);
        assertThat(otherOwner).isNotEqualTo(first).startsWith("mcp_enterprise_bot_2_docs_");
        assertThat(changed).isNotEqualTo(first).startsWith("mcp_enterprise_bot_1_docs_");
    }
}
