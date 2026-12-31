/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.agent.ConfigRequestHandler;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SkillStores;
import com.openjiuwen.service.server.mcp.McpPackageConnections;
import com.openjiuwen.service.server.skill.SkillRequestHandler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers what the skill and MCP beans take from the configuration directory.
 *
 * @since 2026-12-23
 */
class ExtensionBeansTest {
    @TempDir
    Path data;

    private final AgentServerConfiguration configuration = new AgentServerConfiguration();
    private AgentServerProperties properties;
    private ExtensionPathResolver paths;
    private SkillStores stores;

    @BeforeEach
    void setUp() throws IOException {
        properties = new AgentServerProperties(Map.of("AGENT_GATEWAY_DATA_DIR", data.toString())::get);
        Files.createDirectories(data.resolve("config"));
        paths = configuration.extensionPathResolver(properties);
        stores = configuration.skillStores(paths, properties);
    }

    @Test
    void skillRequestHandler_languageChanged_namesFollowAtTheNextRequest() throws IOException {
        SkillRequestHandler handler = configuration.skillRequestHandler(stores,
                new ConfigRequestHandler(configuration.modelConfigReader(properties)),
                new FileDownloadTokens(data.resolve("config"), name -> null), List.of());

        assertThat(builtinName(handler)).isEqualTo("Skill Creator");
        language("zh-CN");
        assertThat(builtinName(handler)).isEqualTo("\u6280\u80fd\u521b\u5efa\u52a9\u624b");
        language("en");
        assertThat(builtinName(handler)).isEqualTo("Skill Creator");
    }

    @Test
    void turnEquipmentResolver_variableOfTheEnvFile_isInserted() throws IOException {
        Path directory = Files.createDirectories(ExtensionPaths.personal(data).mcpDirectory());
        Files.writeString(directory.resolve("state.json"), """
                {"mcp":{"web":{"url":"https://h","headers":{"X":"${EXTENSION_BEANS_TEST_KEY}"},
                 "state":"connected"}}}""");
        Files.writeString(data.resolve("config/.env"), "EXTENSION_BEANS_TEST_KEY=from-file\n");

        assertThat(configuration.turnEquipmentResolver(stores, paths, properties,
                new McpPackageConnections(null, null, name -> null))
                .resolve(request("chat.send"), List.of("web")).mcpServers()).singleElement()
                .satisfies(server -> assertThat(server.headers()).containsEntry("X", "from-file"));
    }

    private void language(String value) throws IOException {
        Files.writeString(data.resolve("config/config.yaml"), "preferred_language: " + value + "\n");
    }

    private static Object builtinName(SkillRequestHandler handler) {
        List<?> skills = (List<?>) handler.handle(request("skills.list")).getResult().get("skills");
        return ((Map<?, ?>) skills.get(0)).get("display_name");
    }

    private static E2ARequestContext request(String method) {
        return new E2ARequestContext(method, new HashMap<>(), "s1", "r1", "u1", "web", false, null);
    }
}
