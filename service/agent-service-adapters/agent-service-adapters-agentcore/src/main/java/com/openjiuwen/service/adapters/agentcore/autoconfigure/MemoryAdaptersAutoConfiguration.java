/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.autoconfigure;

import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreFactory;
import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreMemoryProvider;
import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryLifecyclePort;
import com.openjiuwen.service.adapters.agentcore.memory.jiuwen.JiuwenMemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.memory.lite.LiteMemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.memory.lite.TenantLiteMemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.memory.TenantMemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.memory.mem0.Mem0MemoryStoreProvider;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.credential.CredentialSceneType;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;
import com.openjiuwen.service.adapters.common.memory.MemorySearchObserver;
import com.openjiuwen.service.adapters.common.memory.ObservedMemoryStore;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/**
 * Auto-configuration for the long-term memory adapter.
 *
 * <p>{@code memory.enabled=true} exposes a governed {@link MemoryStore} bean. Consumers
 * (Agents or business code) decide when to call search/add/get/delete.
 *
 * <p>Provider registration is pluggable: each {@link MemoryStoreProvider} bean is
 * automatically discovered and routed by {@link MemoryStoreFactory}.
 *
 * @since 0.1.0
 */
@AutoConfiguration(after = MiddlewareAdaptersAutoConfiguration.class)
@ConditionalOnClass(RunnerConfig.class)
@EnableConfigurationProperties(MiddlewareProperties.class)
public class MemoryAdaptersAutoConfiguration {
    private ListableBeanFactory beanFactory;

    @Autowired
    void setBeanFactory(ListableBeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    /**
     * Registers the mem0 memory store provider.
     *
     * @return the mem0 provider
     */
    @Bean
    @ConditionalOnMissingBean(Mem0MemoryStoreProvider.class)
    public MemoryStoreProvider mem0MemoryStoreProvider() {
        return new Mem0MemoryStoreProvider();
    }

    /**
     * Registers the Jiuwen memory store provider.
     *
     * @return the Jiuwen provider
     */
    @Bean
    @ConditionalOnMissingBean(JiuwenMemoryStoreProvider.class)
    public MemoryStoreProvider jiuwenMemoryStoreProvider() {
        return new JiuwenMemoryStoreProvider();
    }

    /**
     * Registers the agent-memory 2.0 store provider.
     *
     * @return the Jiuwen2 provider
     */
    @Bean
    @ConditionalOnMissingBean(Jiuwen2MemoryStoreProvider.class)
    public MemoryStoreProvider jiuwen2MemoryStoreProvider() {
        return new Jiuwen2MemoryStoreProvider();
    }

    /**
     * Registers the in-process lite track. Its storage root is the service
     * workspace supplied by the host, and it is selected only by configuration.
     *
     * @return lite provider
     */
    @Bean
    @ConditionalOnMissingBean(LiteMemoryStoreProvider.class)
    public MemoryStoreProvider liteMemoryStoreProvider() {
        return new LiteMemoryStoreProvider(liteWorkspace());
    }

    /**
     * Registers the tenant-scoped agent-memory store provider.
     *
     * @return tenant memory store provider
     */
    @Bean
    @ConditionalOnMissingBean(TenantMemoryStoreProvider.class)
    public TenantMemoryStoreProvider tenantMemoryStoreProvider() {
        return new TenantMemoryStoreProvider();
    }

    /**
     * Registers the tenant-scoped lite memory store provider.
     *
     * @return tenant lite memory store provider
     */
    @Bean
    @ConditionalOnMissingBean(TenantLiteMemoryStoreProvider.class)
    public TenantLiteMemoryStoreProvider tenantLiteMemoryStoreProvider() {
        return new TenantLiteMemoryStoreProvider(liteWorkspace());
    }

    /**
     * Exposes the runtime memory store when memory is enabled.
     *
     * @param providers            all registered memory store providers
     * @param middlewareProperties middleware properties
     * @param credentialDecryptor  credential decryptor
     * @return the configured memory store
     */
    @Bean
    @ConditionalOnMissingBean(MemoryStore.class)
    @ConditionalOnProperty(prefix = "openjiuwen.service.middleware.memory", name = "enabled", havingValue = "true")
    public MemoryStore memoryStore(List<MemoryStoreProvider> providers,
                                   MiddlewareProperties middlewareProperties, CredentialDecryptor credentialDecryptor) {
        MiddlewareProperties.Memory memory = middlewareProperties.getMemory();
        String apiKey = credentialDecryptor.decrypt(memory.getEncryptedApiKey(), CredentialSceneType.MEMORY_API_KEY);
        // The in-process lite track has no remote credential. Every remote
        // provider still fails fast when its credential is empty.
        if (!"lite".equalsIgnoreCase(memory.getProvider()) && (apiKey == null || apiKey.isBlank())) {
            throw new IllegalStateException(
                    "openjiuwen.service.middleware.memory.enabled=true but encrypted-api-key resolves to empty");
        }
        MemoryStore store = new MemoryStoreFactory(providers).create(apiKey, memory);
        if (beanFactory == null || BeanFactoryUtils.beanNamesForTypeIncludingAncestors(beanFactory,
                MemorySearchObserver.class, true, false).length == 0) {
            return store;
        }
        ObjectProvider<MemorySearchObserver> observers = beanFactory.getBeanProvider(MemorySearchObserver.class);
        return ObservedMemoryStore.wrap(store, (provider, query, topK) -> {
            MemorySearchObserver observer = observers.getIfUnique();
            return observer == null ? null : observer.start(provider, query, topK);
        });
    }

    /**
     * Exposes the core memory provider bridge when memory is enabled.
     *
     * @param memoryStore runtime memory store
     * @param middlewareProperties middleware properties
     * @param credentialDecryptor credential decryptor
     * @param enterpriseEdition enterprise edition provider
     * @return core memory provider bridge
     */
    @Bean
    @ConditionalOnMissingBean(MemoryProvider.class)
    @ConditionalOnProperty(prefix = "openjiuwen.service.middleware.memory", name = "enabled", havingValue = "true")
    public MemoryProvider runtimeMemoryProvider(
            MemoryStore memoryStore,
            MiddlewareProperties middlewareProperties,
            CredentialDecryptor credentialDecryptor,
            ObjectProvider<EnterpriseEdition> enterpriseEdition
    ) {
        MiddlewareProperties.Memory memory = middlewareProperties.getMemory();
        EnterpriseEdition edition = enterpriseEdition.getIfAvailable();
        boolean isEnterprise = edition != null && edition.isEnterprise();
        if ("lite".equalsIgnoreCase(memory.getProvider())) {
            ObjectProvider<TenantLiteMemoryStoreProvider> tenantLiteMemoryStore =
                    beanFactory.getBeanProvider(TenantLiteMemoryStoreProvider.class);
            TenantLiteMemoryStoreProvider liteTenant = tenantLiteMemoryStore.getIfAvailable(
                    () -> new TenantLiteMemoryStoreProvider(liteWorkspace()));
            return new MemoryStoreMemoryProvider(
                    memoryStore,
                    memory,
                    options -> liteTenant.create(options),
                    isEnterprise
            );
        }
        String apiKey = credentialDecryptor.decrypt(
                memory.getEncryptedApiKey(), CredentialSceneType.MEMORY_API_KEY);
        if (isEnterprise && !"jiuwen2".equalsIgnoreCase(memory.getProvider())) {
            throw new IllegalStateException(
                    "Enterprise memory requires provider=jiuwen2 or lite");
        }
        ObjectProvider<TenantMemoryStoreProvider> tenantMemoryStore =
                beanFactory.getBeanProvider(TenantMemoryStoreProvider.class);
        TenantMemoryStoreProvider tenantProvider = tenantMemoryStore.getIfAvailable(TenantMemoryStoreProvider::new);
        return new MemoryStoreMemoryProvider(
                memoryStore,
                memory,
                options -> tenantProvider.create(options, memory, apiKey),
                isEnterprise
        );
    }

    private static Path liteWorkspace() {
        return liteWorkspace(System::getenv, System.getProperty("user.home"));
    }

    static Path liteWorkspace(Function<String, String> environment, String userHome) {
        for (String name : List.of("AGENT_GATEWAY_DATA_DIR", "JIUWENSWARM_DATA_DIR")) {
            String configured = environment.apply(name);
            if (configured != null && !configured.isBlank()) {
                return Path.of(configured).toAbsolutePath().normalize().resolve("workspace");
            }
        }
        return Path.of(userHome, ".jiuwenswarm").toAbsolutePath().normalize().resolve("workspace");
    }

    /**
     * Exposes the lifecycle port backed by the configured memory provider.
     *
     * @param memoryProvider configured memory provider
     * @return memory lifecycle port
     */
    @Bean
    @ConditionalOnMissingBean(MemoryLifecyclePort.class)
    @ConditionalOnProperty(prefix = "openjiuwen.service.middleware.memory", name = "enabled", havingValue = "true")
    public MemoryLifecyclePort memoryLifecyclePort(MemoryProvider memoryProvider) {
        return new MemoryLifecyclePort() {
            @Override
            public boolean isAvailable() {
                return memoryProvider.isAvailable();
            }

            @Override
            public String prefetch(String query, java.util.Map<String, Object> scope) {
                String value = memoryProvider.prefetch(query, scope).join();
                return value == null ? "" : value;
            }

            @Override
            public void syncTurn(String user, String assistant, java.util.Map<String, Object> scope) {
                memoryProvider.syncTurn(user, assistant, scope).join();
            }

            @Override
            public java.util.Map<String, Object> executeTool(String toolName,
                                                             java.util.Map<String, Object> args,
                                                             java.util.Map<String, Object> scope) {
                if (memoryProvider instanceof MemoryStoreMemoryProvider storeProvider) {
                    return storeProvider.executeTool(toolName, args, scope);
                }
                return MemoryLifecyclePort.super.executeTool(toolName, args, scope);
            }

            @Override
            public java.util.List<java.util.Map<String, Object>> toolSchemas() {
                return memoryProvider.getToolSchemas();
            }
        };
    }
}
