/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.protocol.a2a.autoconfigure.A2aProtocolAutoConfiguration;
import com.openjiuwen.service.protocol.a2a.spi.A2aTaskStoreProvider;
import com.openjiuwen.service.protocol.a2a.spi.TaskStoreContext;
import com.openjiuwen.service.protocol.a2a.storage.MemoryTaskStoreProvider;
import com.openjiuwen.service.protocol.a2a.transport.A2aEndpoint;
import com.openjiuwen.service.spec.engine.RuntimeEngine;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Checks per-agent task store selection and resource cleanup.
 *
 * @since 0.1.6
 */
class A2aTaskStoreProviderTest {
    private static final String PREFIX = "openjiuwen.service.engine.a2a.";

    private final List<String> created = new ArrayList<>();
    private final List<String> closed = new ArrayList<>();
    private final WebApplicationContextRunner host = new WebApplicationContextRunner()
            .withBean(RuntimeEngine.class, () -> mock(RuntimeEngine.class))
            .withConfiguration(AutoConfigurations.of(A2aProtocolAutoConfiguration.class))
            .withPropertyValues("spring.application.name=demo", PREFIX + "agents=travel,expense");
    private final WebApplicationContextRunner enabled = host.withPropertyValues(PREFIX + "enabled=true");
    private final WebApplicationContextRunner custom = host.withPropertyValues(PREFIX + "task-store.type=custom")
            .withBean("custom", A2aTaskStoreProvider.class, this::provider);
    private final WebApplicationContextRunner configured = custom.withPropertyValues(PREFIX + "enabled=true");
    private Function<String, TaskStore> factory = id -> new InMemoryTaskStore();

    @Test
    void memoryByDefaultAndDisabledSkipsCreation() {
        for (var config : List.of(enabled, enabled.withPropertyValues(PREFIX + "task-store.type=memory"))) {
            config.run(ctx -> assertThat(ctx).hasSingleBean(A2aEndpoint.class).doesNotHaveBean(TaskStore.class));
        }
        custom.run(ctx -> assertThat(ctx).doesNotHaveBean(A2aEndpoint.class));
        assertThat(created).isEmpty();
        assertThat(closed).isEmpty();
    }

    @Test
    void providerGetsOneScopePerAgentAndShutdownIsIdempotent() {
        configured.run(context -> {
            assertThat(created).containsExactly("demo/travel", "demo/expense");
            assertThat(closed).isEmpty();
            context.getBean(A2aEndpoint.class).close();
        });
        assertThat(closed).containsExactly("expense", "travel");
    }

    @Test
    void noFallbackForEmptyMissingDuplicateOrConflictingConfiguration() {
        for (String config : List.of("task-store.type= ", "task-store.type=unknown", "base-path=/a2a/agents",
                "public-base-url=unsafe")) {
            enabled.withPropertyValues(PREFIX + config).run(ctx -> assertThat(ctx).hasFailed());
        }
        enabled.withBean("overrideMemory", A2aTaskStoreProvider.class, MemoryTaskStoreProvider::new)
                .run(ctx -> assertThat(ctx).hasFailed());
        configured.withBean("duplicate", A2aTaskStoreProvider.class, this::provider)
                .run(ctx -> assertThat(ctx).hasFailed());
        assertThat(created).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void partialCreationCleansBothStores(boolean shouldThrow) {
        factory = id -> {
            if ("travel".equals(id)) {
                return new InMemoryTaskStore();
            }
            if (shouldThrow) {
                throw new IllegalStateException("injected failure");
            }
            return null;
        };
        configured.run(ctx -> assertThat(ctx).hasFailed());
        assertThat(closed).containsExactly("expense", "travel");
    }

    private A2aTaskStoreProvider provider() {
        return new A2aTaskStoreProvider() {
            @Override
            public String type() {
                return "custom";
            }

            @Override
            public TaskStore create(TaskStoreContext context) {
                created.add(context.applicationName() + "/" + context.agentId());
                context.onClose().accept(() -> closed.add(context.agentId()));
                return factory.apply(context.agentId());
            }
        };
    }
}
