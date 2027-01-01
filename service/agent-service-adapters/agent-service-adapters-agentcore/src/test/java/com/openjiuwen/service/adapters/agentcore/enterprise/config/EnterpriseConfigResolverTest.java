/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.InMemoryGatewayStore;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies the resolver that the server and the harness consult: model selection by id, alias and model name
 * with the timeout of the template, and the pass-through of the MCP and permission answers.
 */
class EnterpriseConfigResolverTest {
    private static final String BOT = "bot-1";

    private final InMemoryGatewayStore store = new InMemoryGatewayStore();
    private final EnterpriseConfigResolver resolver =
            new EnterpriseConfigResolver(new EffectiveConfigLoader(store));

    @Test
    void theTimeoutOfTheTemplateTravelsWithTheModel() {
        bindDefaultModels("tpl-m-1", "tpl-m-2");
        store.putTemplate(TemplateSlot.DEFAULT_MODEL, "tpl-m-2", Map.of("enabled", true, "template_id", "tpl-m-2",
                "model_id", "gpt-2", "model_provider", "openai", "api_key", "key",
                "api_base", "https://api.example.com", "timeout", 900));

        // A row without a timeout answers the Python default of 1800 seconds.
        assertThat(resolver.resolveModel(BOT, "tpl-m-1")).map(model -> model.timeout())
                .contains(Duration.ofSeconds(1800));
        assertThat(resolver.resolveModel(BOT, "tpl-m-2")).map(model -> model.timeout())
                .contains(Duration.ofSeconds(900));
    }

    @Test
    void aBlankRequestedModelResolvesTheFirstTemplateEntry() {
        bindDefaultModels("tpl-m-1", "tpl-m-2");

        var resolved = resolver.resolveModel(BOT, "").orElseThrow();

        assertThat(resolved.definition().modelName()).isEqualTo("gpt-1");
    }

    @Test
    void aRequestedModelMatchesByIdAliasOrModelName() {
        bindDefaultModels("tpl-m-1", "tpl-m-2");

        assertThat(resolver.resolveModel(BOT, "tpl-m-2")).map(model -> model.definition().modelName()).contains("gpt-2");
        assertThat(resolver.resolveModel(BOT, "备用模型")).map(model -> model.definition().modelName()).contains("gpt-2");
        assertThat(resolver.resolveModel(BOT, "gpt-2")).map(model -> model.definition().modelName()).contains("gpt-2");
    }

    @Test
    void aRequestNamingAnAgentRereadsTheAgentTemplateRow() {
        bindDefaultModels("tpl-m-1");
        resolver.resolveModel(BOT, "");

        EnterpriseAgentOptions refreshed = resolver.forAgentIdentity();
        refreshed.resolveModel(BOT, "");

        // The Agent template row was read again; the instance resource row still came from its cache.
        assertThat(store.agentTemplateLookups()).isEqualTo(2);
        assertThat(store.instanceResourceLookups()).isEqualTo(1);
        // The refreshed row replaced the cached copy, so an ordinary request does not read the row again.
        resolver.resolveModel(BOT, "");
        assertThat(store.agentTemplateLookups()).isEqualTo(2);
    }

    @Test
    void agentIdentityRefreshKeepsTheTaskMemoryConfiguration() {
        EnterpriseConfigResolver configured = new EnterpriseConfigResolver(
                new EffectiveConfigLoader(store),
                () -> Optional.of(Map.of("enabled", true, "llm_model", "llm")));

        assertThat(configured.forAgentIdentity().taskMemoryConfig())
                .isPresent()
                .get()
                .satisfies(map -> assertThat(map).containsEntry("llm_model", "llm"));
    }

    @Test
    void anUnknownRequestedModelAnswersEmptySoTheCallerFallsBack() {
        bindDefaultModels("tpl-m-1", "tpl-m-2");

        assertThat(resolver.resolveModel(BOT, "no-such-model")).isEmpty();
    }

    @Test
    void anInstanceWithoutTemplatesAnswersEmptyEverywhere() {
        assertThat(resolver.resolveModel(BOT, "")).isEmpty();
        assertThat(resolver.mcpServers(BOT)).isEmpty();
        assertThat(resolver.permissionPolicy(BOT)).isEmpty();
        assertThat(resolver.hasConfig(BOT)).isFalse();
    }

    @Test
    void mcpServersAndPermissionPolicyComeFromTheTemplates() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref",
                "{\"default_model\":[\"m1\"],\"mcp\":[\"c1\",\"c2\"],\"permissions\":[\"p1\"]}"));
        store.putTemplate(TemplateSlot.DEFAULT_MODEL, "m1", Map.of("enabled", true, "model_id", "gpt-1",
                "model_provider", "openai", "api_key", "key-1", "api_base", "https://api.example.com"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true,
                "mcp_entry", Map.of("name", "mcp-1", "transport", "streamable_http")));
        store.putTemplate(TemplateSlot.MCP, "c2", Map.of("enabled", false,
                "mcp_entry", Map.of("name", "mcp-2")));
        store.putTemplate(TemplateSlot.PERMISSIONS, "p1", Map.of("enabled", true,
                "body", Map.of("enabled", true, "defaults", Map.of("*", "ask"))));

        assertThat(resolver.mcpServers(BOT)).extracting(entry -> entry.get("name")).containsExactly("mcp-1");
        assertThat(resolver.permissionPolicy(BOT)).contains(
                Map.of("enabled", true, "defaults", Map.of("*", "ask")));
        assertThat(resolver.hasConfig(BOT)).isTrue();
        assertThat(resolver.resolveModel(BOT, "").orElseThrow().definition().modelName()).isEqualTo("gpt-1");
    }

    private static final String AGENT_TEMPLATE = "tpl-agent-1";

    private void bindDefaultModels(String... templateIds) {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                "template_ref", "{\"default_model\":[%s]}".formatted(quoted(templateIds))));
        for (int index = 0; index < templateIds.length; index++) {
            store.putTemplate(TemplateSlot.DEFAULT_MODEL, templateIds[index], Map.of("enabled", true,
                    "template_id", templateIds[index],
                    "template_name", index == 1 ? "备用模型" : "主模型",
                    "model_id", "gpt-" + (index + 1), "model_provider", "openai",
                    "api_key", "key-" + index, "api_base", "https://api.example.com"));
        }
    }

    private static String quoted(String... values) {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < values.length; index++) {
            builder.append(index == 0 ? "" : ",").append('"').append(values[index]).append('"');
        }
        return builder.toString();
    }
}
