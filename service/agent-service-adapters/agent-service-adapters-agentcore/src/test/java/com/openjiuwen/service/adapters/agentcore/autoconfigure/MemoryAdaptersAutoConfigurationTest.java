/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptorAutoConfiguration;
import com.openjiuwen.service.adapters.common.credential.CredentialSceneType;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemorySearchObserver;
import com.openjiuwen.service.adapters.common.memory.MemorySearchRequest;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;
import java.nio.file.Path;

/**
 * Tests Spring auto-configuration for the governed runtime memory store.
 *
 * @since 0.1.0
 */
class MemoryAdaptersAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner().withConfiguration(
            AutoConfigurations.of(CredentialDecryptorAutoConfiguration.class, MemoryAdaptersAutoConfiguration.class));

    @Test
    void disabledMemoryRegistersNoMemoryStoreBean() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(MemoryStore.class);
            assertThat(context).doesNotHaveBean(MemoryProvider.class);
        });
    }

    @Test
    void enabledMemoryRegistersMemoryStoreWithoutUserId() {
        contextRunner.withPropertyValues(
                        "openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=mem0",
                        "openjiuwen.service.middleware.memory.endpoint=https://mem0.example",
                        "openjiuwen.service.middleware.memory.encrypted-api-key=plainkey")
                .run(context -> {
                    assertThat(context).hasSingleBean(MemoryStore.class);
                    assertThat(context).hasSingleBean(MemoryProvider.class);
                    assertThat(context.getBean(MemoryStore.class).isAvailable()).isTrue();
                    assertThat(context.getBean(MemoryProvider.class).isAvailable()).isTrue();
                });
    }

    @Test
    void liteProviderCanBeEnabledWithoutARemoteCredential() {
        contextRunner.withPropertyValues(
                        "openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=lite")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(MemoryStore.class).getProvider()).isEqualTo("lite");
                    assertThat(context.getBean(MemoryStore.class).isAvailable()).isTrue();
                });
    }

    @Test
    void enabledMemoryDecryptsApiKeyWithMemoryScene() {
        AtomicInteger scene = new AtomicInteger(CredentialSceneType.UNKNOWN);
        contextRunner.withBean(CredentialDecryptor.class, () -> sceneAwareDecryptor(scene))
                .withPropertyValues(
                        "openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=mem0",
                        "openjiuwen.service.middleware.memory.endpoint=https://mem0.example",
                        "openjiuwen.service.middleware.memory.encrypted-api-key=ENC(memory-key)")
                .run(context -> {
                    assertThat(context).hasSingleBean(MemoryStore.class);
                    assertThat(context.getBean(MemoryStore.class).isAvailable()).isTrue();
                    assertThat(scene).hasValue(CredentialSceneType.MEMORY_API_KEY);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class StoreDependentExtension {
        final AtomicInteger creations = new AtomicInteger();
        final AtomicInteger starts = new AtomicInteger();

        @Bean
        @Lazy
        MemorySearchObserver observer(MemoryStore store) {
            creations.incrementAndGet();
            return (provider, query, depth) -> {
                assertThat(provider).isEqualTo(store.getProvider());
                starts.incrementAndGet();
                return null;
            };
        }
    }

    @Test
    void observerCanDependOnStoreAndIsNotResolvedWhileCreatingStore() {
        contextRunner.withUserConfiguration(StoreDependentExtension.class).withPropertyValues(
                "openjiuwen.service.middleware.memory.enabled=true",
                "openjiuwen.service.middleware.memory.provider=jiuwen2",
                "openjiuwen.service.middleware.memory.encrypted-api-key=test-key").run(context -> {
            assertThat(context).hasNotFailed();
            StoreDependentExtension extension = context.getBean(StoreDependentExtension.class);
            MemoryStore store = context.getBean(MemoryStore.class);
            assertThat(extension.creations).hasValue(0);
            assertThat(store.search(null)).isEmpty();
            assertThat(extension.creations).hasValue(1);
            assertThat(extension.starts).hasValue(1);
        });
    }

    @Test
    void optionalObserverIsDiscoveredWithoutAnAgentHandler() {
        AtomicInteger starts = new AtomicInteger();
        contextRunner.withBean(MemorySearchObserver.class, () -> (provider, query, requestedK) -> {
                    starts.incrementAndGet();
                    return null;
                }).withPropertyValues("openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=jiuwen2",
                        "openjiuwen.service.middleware.memory.encrypted-api-key=test-key")
                .run(context -> {
                    MemoryStore store = context.getBean(MemoryStore.class);
                    assertThat(store.search(new MemorySearchRequest(null, "", 2, null, null))).isEmpty();
                    assertThat(starts).hasValue(1);
                });
    }

    @Test
    void ambiguousObserversDoNotBreakEnabledOrDisabledMemory() {
        MemorySearchObserver observer = (provider, query, depth) -> {
            throw new AssertionError("ambiguous observer should not be selected");
        };
        ApplicationContextRunner two = contextRunner
                .withBean("one", MemorySearchObserver.class, () -> observer)
                .withBean("two", MemorySearchObserver.class, () -> observer);
        two.run(context -> assertThat(context).doesNotHaveBean(MemoryStore.class));
        two.withPropertyValues("openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=jiuwen2",
                        "openjiuwen.service.middleware.memory.encrypted-api-key=test-key")
                .run(context -> {
                    assertThat(context).hasSingleBean(MemoryStore.class);
                    assertThat(context.getBean(MemoryStore.class).search(null)).isEmpty();
                });
    }

    @Test
    void primaryObserverWinsWhenBothAgentAndExtensionProvideOne() {
        AtomicInteger starts = new AtomicInteger();
        contextRunner.withBean("extension", MemorySearchObserver.class, () -> (provider, query, depth) -> {
            throw new AssertionError("non-primary observer selected");
        }).withBean("application", MemorySearchObserver.class, () -> (provider, query, depth) -> {
            starts.incrementAndGet();
            return null;
        }, definition -> definition.setPrimary(true)).withPropertyValues(
                "openjiuwen.service.middleware.memory.enabled=true",
                "openjiuwen.service.middleware.memory.provider=jiuwen2",
                "openjiuwen.service.middleware.memory.encrypted-api-key=test-key").run(context -> {
            assertThat(context.getBean(MemoryStore.class).search(null)).isEmpty();
            assertThat(starts).hasValue(1);
        });
    }

    @Test
    void enabledMemoryFailsWhenApiKeyIsMissing() {
        contextRunner.withPropertyValues(
                        "openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=mem0")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("encrypted-api-key");
                });
    }

    @Test
    void enabledMemoryFailsWhenProviderIsUnsupported() {
        contextRunner.withPropertyValues(
                        "openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=openviking",
                        "openjiuwen.service.middleware.memory.encrypted-api-key=plainkey")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("Unsupported memory provider")
                            .hasMessageContaining("Available:");
                });
    }

    @Test
    void liteWorkspaceFollowsGatewayDataDirectoryPrecedence() {
        Path current = Path.of("/data/current").toAbsolutePath().normalize();
        assertThat(MemoryAdaptersAutoConfiguration.liteWorkspace(
                Map.of("AGENT_GATEWAY_DATA_DIR", "/data/current",
                        "JIUWENSWARM_DATA_DIR", "/data/legacy")::get, "/home/user"))
                .isEqualTo(current.resolve("workspace"));
    }

    @Test
    void liteProviderExposesBothScopedToolSchemasThroughTheRuntimePort() {
        contextRunner.withPropertyValues(
                        "openjiuwen.service.middleware.memory.enabled=true",
                        "openjiuwen.service.middleware.memory.provider=lite")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(MemoryProvider.class).getToolSchemas())
                            .extracting(schema -> schema.get("name"))
                            .containsExactly("memory_search", "memory_add");
                });
    }

    @Test
    void invalidMemoryGovernanceConfigurationFailsStartup() {
        contextRunner.withPropertyValues("openjiuwen.service.middleware.memory.timeout-ms=0")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "memory.timeout-ms must be greater than zero");
                });
    }

    private static CredentialDecryptor sceneAwareDecryptor(AtomicInteger scene) {
        return new CredentialDecryptor() {
            @Override
            public String decrypt(String ciphertext) {
                return "memory-key";
            }

            @Override
            public String decrypt(String ciphertext, int sceneType) {
                scene.set(sceneType);
                return "memory-key";
            }
        };
    }
}
