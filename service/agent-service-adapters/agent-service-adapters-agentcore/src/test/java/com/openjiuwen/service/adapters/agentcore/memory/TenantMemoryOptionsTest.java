/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TenantMemoryOptionsTest {

    @Test
    void mapsTrustedTripleToTheFiveAgentMemoryDimensions() {
        TenantMemoryOptions options = TenantMemoryOptions.from("group", "bot", "user", "agent", "session");

        assertThat(options.toWireScope())
                .containsEntry("org", "group")
                .containsEntry("space", "bot")
                .containsEntry("user", "user")
                .containsEntry("agent", "agent")
                .containsEntry("session", "session");
    }

    @Test
    void rejectsBlankAndDefaultParts() {
        assertThatThrownBy(() -> TenantMemoryOptions.from("", "bot", "user", "agent", "session"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantMemoryOptions.from("group", "default", "user", "agent", "session"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsPrintableAsciiWithInternalSpacesAndDefaultsMissingAgent() {
        TenantMemoryOptions options = TenantMemoryOptions.from("acme team", "bot", "user", null, "session");

        assertThat(options.org()).isEqualTo("acme team");
        assertThat(options.agent()).isEqualTo("main_agent");
    }

    @Test
    void acceptsUnicodeTenantIdentifiers() {
        TenantMemoryOptions options = TenantMemoryOptions.from("研发组织", "机器人", "用户一", "助手一", "会话一");

        assertThat(options.toWireScope())
                .containsEntry("org", "研发组织")
                .containsEntry("space", "机器人")
                .containsEntry("user", "用户一")
                .containsEntry("agent", "助手一")
                .containsEntry("session", "会话一");
    }

    @Test
    void rejectsControlCharacters() {
        assertThatThrownBy(() -> TenantMemoryOptions.from("group\nline", "bot", "user", "agent", "session"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void personalScopeAllowsTheDefaultProjectSpace() {
        TenantMemoryOptions options = TenantMemoryOptions.personal(
                "local", "default", "jiuwenswarm-user", "main_agent", "session");

        assertThat(options.toWireScope())
                .containsEntry("org", "local")
                .containsEntry("space", "default")
                .containsEntry("user", "jiuwenswarm-user")
                .containsEntry("agent", "main_agent");
        assertThatThrownBy(() -> TenantMemoryOptions.from(
                "group", "default", "user", "agent", "session"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void personalScopeRoundTripsThroughRequestContextMetadata() {
        TenantMemoryOptions options = TenantMemoryOptions.personal(
                "local", "default", "jiuwenswarm-user", "main_agent", "session");
        java.util.Map<String, Object> metadata = new java.util.LinkedHashMap<>();

        com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext
                .attachPersonal(metadata, options);

        java.util.Optional<TenantMemoryOptions> resolved = com.openjiuwen.service.adapters.agentcore.harness.memory
                .MemoryRequestContext.resolve(metadata);
        assertThat(resolved).isPresent();
        assertThat(resolved.orElseThrow().space()).isEqualTo("default");
        assertThat(resolved.orElseThrow().org()).isEqualTo("local");
    }

    @Test
    void tenantScopeOverrideReplacesStaticJiuwenScope() {
        com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStore store =
                new com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStore(
                        "key",
                        new com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties.Memory(),
                        null,
                        TenantMemoryOptions.from("group", "bot", "user", "agent", "session").toWireScope()
                );

        assertThat(store.effectiveRequestScope(
                new com.openjiuwen.service.adapters.common.memory.MemoryScope("", "", "new-session", "")))
                .containsEntry("org", "group")
                .containsEntry("space", "bot")
                .containsEntry("user", "user")
                .containsEntry("session", "new-session");
    }
}
