/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.InMemoryGatewayStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verifies the port of the Python {@code load_effective_enterprise_config}: resource, Agent template, slots
 * and the three cache lifetimes.
 */
class EffectiveConfigLoaderTest {

    private static final String BOT = "bot-1";
    private static final String AGENT_TEMPLATE = "tpl-agent-1";

    private final InMemoryGatewayStore store = new InMemoryGatewayStore();
    private final MutableClock clock = new MutableClock(0);
    private final EffectiveConfigLoader loader = new EffectiveConfigLoader(store, clock);

    @Test
    void aFullChainResolvesEveryRequestedSlot() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                "template_ref", "{\"default_model\":[\"m1\"],\"mcp\":[\"c1\"],\"permissions\":[\"p1\"]}"));
        store.putTemplate(TemplateSlot.DEFAULT_MODEL, "m1", Map.of("enabled", true, "model_id", "gpt-x"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true, "mcp_entry", Map.of("name", "mcp-1")));
        store.putTemplate(TemplateSlot.PERMISSIONS, "p1", Map.of("enabled", true, "body", Map.of("enabled", true)));

        EnterpriseEffectiveConfig config = loader.load(BOT, Set.of(TemplateSlot.DEFAULT_MODEL, TemplateSlot.MCP,
                TemplateSlot.PERMISSIONS), false).orElseThrow();
        assertThat(config.resourceId()).isEqualTo(BOT);
        assertThat(config.agentTemplateId()).isEqualTo(AGENT_TEMPLATE);
        assertThat(config.slot(TemplateSlot.DEFAULT_MODEL)).extracting(row -> row.get("model_id"))
                .containsExactly("gpt-x");
        assertThat(config.slot(TemplateSlot.MCP)).hasSize(1);
        assertThat(config.slot(TemplateSlot.PERMISSIONS)).hasSize(1);
        assertThat(config.slot(TemplateSlot.SKILL_PREBUILT)).isEmpty();
    }

    @Test
    void aMissingBotIdOrRowAnswersEmpty() {
        assertThat(loader.load("", Set.of(TemplateSlot.MCP), false)).isEmpty();
        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), false)).isEmpty();

        store.putInstanceResource(BOT, Map.of("enabled", true));
        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), false)).isEmpty();

        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true));
        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), false)).isEmpty();
    }

    @Test
    void anAgentTemplateWithoutMatchingSlotsAnswersEmpty() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                "template_ref", "{\"a2a_access_policy\":[\"p1\"]}"));

        assertThat(loader.load(BOT, Set.of(TemplateSlot.DEFAULT_MODEL), false)).isEmpty();
    }

    @Test
    void theInstanceResourceAndAgentTemplateCachesExpireAfterSixHundredSeconds() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                "template_ref", "{\"mcp\":[\"c1\"]}"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true));
        loadOnce();

        clock.advance(Duration.ofSeconds(601));
        loadOnce();

        assertThat(store.instanceResourceLookups()).isEqualTo(2);
        assertThat(store.agentTemplateLookups()).isEqualTo(2);
    }

    @Test
    void templateEntitiesExpireAfterAnHour() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref", "{\"mcp\":[\"c1\"]}"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true));
        loadOnce();

        clock.advance(Duration.ofSeconds(600));
        loadOnce();
        assertThat(store.templateEntityLookups()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(3601));
        loadOnce();
        assertThat(store.templateEntityLookups()).isEqualTo(2);
    }

    @Test
    void anAgentIdentityRereadsTheAgentTemplateAndKeepsTheCacheInStep() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref", "{\"mcp\":[\"c1\"]}"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true, "template_id", "c1"));
        loader.load(BOT, Set.of(TemplateSlot.MCP), false);
        // The management side changes the template while the cached copy is still fresh.
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref", "{\"mcp\":[\"c2\"]}"));
        store.putTemplate(TemplateSlot.MCP, "c2", Map.of("enabled", true, "template_id", "c2"));

        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), true).orElseThrow().slot(TemplateSlot.MCP))
                .extracting(row -> row.get("template_id")).containsExactly("c2");
        // Only the Agent template row was read again; the instance resource row came from its cache.
        assertThat(store.agentTemplateLookups()).isEqualTo(2);
        assertThat(store.instanceResourceLookups()).isEqualTo(1);

        // The refreshed row replaced the cached copy, so a request without an identity sees the change too.
        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), false).orElseThrow().slot(TemplateSlot.MCP))
                .extracting(row -> row.get("template_id")).containsExactly("c2");
        assertThat(store.agentTemplateLookups()).isEqualTo(2);
    }

    @Test
    void anAgentIdentitySeesATemplateThatWasWithdrawn() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref", "{\"mcp\":[\"c1\"]}"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true));
        loader.load(BOT, Set.of(TemplateSlot.MCP), false);
        store.removeAgentTemplate(AGENT_TEMPLATE);

        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), true)).isEmpty();

        // The withdrawn row is gone from the cache as well.
        assertThat(loader.load(BOT, Set.of(TemplateSlot.MCP), false)).isEmpty();
        assertThat(store.agentTemplateLookups()).isEqualTo(3);
    }

    @Test
    void aReferencedSlotWhoseRowsAreMissingStaysPresentAndEmpty() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref", "{\"mcp\":[\"c404\"]}"));

        EnterpriseEffectiveConfig config = loader.load(BOT, Set.of(TemplateSlot.MCP), false).orElseThrow();

        assertThat(config.agentTemplateId()).isEqualTo(AGENT_TEMPLATE);
        assertThat(config.slot(TemplateSlot.MCP)).isEmpty();
    }

    @Test
    void invalidateDropsEveryCache() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true, "template_ref", "{\"mcp\":[\"c1\"]}"));
        store.putTemplate(TemplateSlot.MCP, "c1", Map.of("enabled", true));
        loadOnce();
        loader.invalidate();
        loadOnce();

        assertThat(store.instanceResourceLookups()).isEqualTo(2);
        assertThat(store.agentTemplateLookups()).isEqualTo(2);
        assertThat(store.templateEntityLookups()).isEqualTo(2);
    }

    @Test
    void emptySlotsAreRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> loader.load(BOT, Set.of(), false));
    }

    private void loadOnce() {
        loader.load(BOT, Set.of(TemplateSlot.DEFAULT_MODEL, TemplateSlot.MCP, TemplateSlot.PERMISSIONS), false);
    }

    static final class MutableClock extends Clock {

        private long millis;

        MutableClock(long startMillis) {
            millis = startMillis;
        }

        void advance(Duration duration) {
            millis += duration.toMillis();
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }

    @Test
    void theSingleValueAdvancedSlotKeepsOnlyTheFirstReference() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                "template_ref", "{\"advanced_config\":[\"a1\",\"a2\"]}"));
        store.putTemplate(TemplateSlot.ADVANCED_CONFIG, "a1", Map.of("enabled", true, "template_id", "a1"));
        store.putTemplate(TemplateSlot.ADVANCED_CONFIG, "a2", Map.of("enabled", true, "template_id", "a2"));

        EnterpriseEffectiveConfig config = loader.load(BOT, Set.of(TemplateSlot.ADVANCED_CONFIG), false)
                .orElseThrow();

        assertThat(config.slot(TemplateSlot.ADVANCED_CONFIG)).hasSize(1);
        assertThat(config.slot(TemplateSlot.ADVANCED_CONFIG).get(0)).containsEntry("template_id", "a1");
    }

    @Test
    void theA2aAccessPolicyAcceptsASingleLiteralPolicyIdOnly() {
        store.putInstanceResource(BOT, Map.of("enabled", true, "ref_template_id", AGENT_TEMPLATE));
        store.putTemplate(TemplateSlot.A2A_ACCESS_POLICY, "p1", Map.of("enabled", true, "policy_id", "p1"));
        store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                "template_ref", "{\"a2a_access_policy\":[\"p1\"]}"));

        assertThat(loader.load(BOT, Set.of(TemplateSlot.A2A_ACCESS_POLICY), false).orElseThrow()
                .slot(TemplateSlot.A2A_ACCESS_POLICY)).hasSize(1);

        for (String refs : List.of("[\"p1\",\"p2\"]", "[\"${POLICY}\"]", "[\"a or b\"]")) {
            store.putAgentTemplate(AGENT_TEMPLATE, Map.of("enabled", true,
                    "template_ref", "{\"a2a_access_policy\":" + refs + "}"));
            loader.invalidate();
            assertThat(loader.load(BOT, Set.of(TemplateSlot.A2A_ACCESS_POLICY), false)).as(refs).isEmpty();
        }
    }
}
