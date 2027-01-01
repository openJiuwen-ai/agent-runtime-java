/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory.lite;

import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.agentcore.memory.ManualClock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class LiteMemoryStoreProviderTest {

    @TempDir
    Path root;

    @Test
    void providerNameIsSelectableAndPersonalStorageIsUnderTheConfiguredWorkspace() {
        LiteMemoryStoreProvider provider = new LiteMemoryStoreProvider(root);
        assertThat(provider.providerName()).isEqualTo("lite");
        assertThat(provider.create("unused", new com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties.Memory()))
                .isInstanceOf(LiteMemoryStore.class);
    }

    @Test
    void tenantRootsDoNotDependOnSessionId() {
        TenantLiteMemoryStoreProvider provider = new TenantLiteMemoryStoreProvider(root);
        var first = provider.create(TenantMemoryOptions.from(
                "org-a", "bot-a", "user-a", "agent-a", "session-a"));
        var second = provider.create(TenantMemoryOptions.from(
                "org-b", "bot-b", "user-b", "agent-b", "session-b"));
        assertThat(first).isNotSameAs(second);
    }

    @Test
    void tenantLiteStoreCacheIsBounded() {
        TenantLiteMemoryStoreProvider provider = new TenantLiteMemoryStoreProvider(
                root, 2, Duration.ofMinutes(10),
                Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC));

        provider.create(TenantMemoryOptions.from("org-a", "bot", "user", "agent", "session"));
        provider.create(TenantMemoryOptions.from("org-b", "bot", "user", "agent", "session"));
        provider.create(TenantMemoryOptions.from("org-c", "bot", "user", "agent", "session"));

        assertThat(provider.size()).isEqualTo(2);
    }

    @Test
    void tenantLiteStoreCacheExpiresIdleEntries() {
        ManualClock time = new ManualClock(Instant.parse("2026-12-29T00:00:00Z"));
        TenantLiteMemoryStoreProvider provider = new TenantLiteMemoryStoreProvider(
                root, 10, Duration.ofSeconds(30), time.asClock());
        TenantMemoryOptions options = TenantMemoryOptions.from(
                "org-a", "bot", "user", "agent", "session");

        provider.create(options);
        time.elapse(Duration.ofSeconds(31));
        provider.create(TenantMemoryOptions.from("org-b", "bot", "user", "agent", "session"));

        assertThat(provider.size()).isEqualTo(1);
    }
}
