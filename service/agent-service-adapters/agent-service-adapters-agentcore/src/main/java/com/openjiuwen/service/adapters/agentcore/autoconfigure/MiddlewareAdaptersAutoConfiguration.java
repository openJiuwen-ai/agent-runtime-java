/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.autoconfigure;

import com.openjiuwen.core.foundation.store.BaseKVStore;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.session.checkpointer.CheckpointerConfig;
import com.openjiuwen.service.adapters.agentcore.middleware.CheckpointKVStoreProvider;
import com.openjiuwen.service.adapters.agentcore.middleware.DefaultMiddlewareAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.adapters.common.middleware.redis.RedisMiddlewareAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseCheckpointStore;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.Map;

/**
 * Auto-configuration for middleware adapters: binds
 * {@link MiddlewareProperties},
 * registers {@link MiddlewareAdapterRegistrar}, and applies checkpointer
 * settings to {@link RunnerConfig}. The environment of the application tells whether its configuration names
 * the checkpointer type.
 *
 * @since 0.1.0
 */
@AutoConfiguration(before = AgentCoreAdaptersAutoConfiguration.class, after = RedisMiddlewareAutoConfiguration.class)
@ConditionalOnClass(RunnerConfig.class)
@EnableConfigurationProperties(MiddlewareProperties.class)
public class MiddlewareAdaptersAutoConfiguration implements EnvironmentAware {
    /** Property that names the type of the checkpointer; the default of {@link MiddlewareProperties} is not it. */
    private static final String CHECKPOINTER_TYPE_PROPERTY = "openjiuwen.service.middleware.checkpointer.type";

    private static final Logger log = LoggerFactory.getLogger(MiddlewareAdaptersAutoConfiguration.class);

    /** Handed in by the container before any bean method runs. */
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    /**
     * Registers the middleware adapter registrar bean and applies checkpointer config.
     *
     * @param middlewareProperties the middleware properties
     * @param credentialDecryptor the credential decryptor
     * @param redisClientProvider the runtime Redis client provider
     * @param storeProviders application-provided asynchronous checkpoint stores
     * @param checkpointStores the checkpoint store of the edition
     * @return the middleware adapter registrar
     */
    @Bean
    public MiddlewareAdapterRegistrar middlewareAdapterRegistrar(MiddlewareProperties middlewareProperties,
            CredentialDecryptor credentialDecryptor, ObjectProvider<RuntimeRedisClient> redisClientProvider,
            ObjectProvider<CheckpointKVStoreProvider> storeProviders,
            ObjectProvider<EnterpriseCheckpointStore> checkpointStores) {
        String configuredType = middlewareProperties.getCheckpointer().getType();
        // Only the configuration names the type; the default of the properties does not.
        boolean isTypeNamed = environment.containsProperty(CHECKPOINTER_TYPE_PROPERTY)
                && configuredType != null && !configuredType.isBlank();
        String type = isTypeNamed ? configuredType.trim() : "in_memory";
        MiddlewareAdapterRegistrar registrar;
        EnterpriseCheckpointStore checkpointStore = checkpointStores.getIfAvailable();
        boolean isGatewayStoreOpen = checkpointStore != null && checkpointStore.isEnabled();
        // A type the configuration does not name lets the edition decide: the enterprise edition shares its
        // checkpoints through the gateway database, as Python's does, and the personal edition keeps them in
        // the process. A named type is the choice of the installation and stays, "in_memory" included.
        boolean isSharedThroughGateway = isGatewayStoreOpen
                && (!isTypeNamed || EnterpriseCheckpointStore.TYPE.equals(type));
        if (isSharedThroughGateway) {
            CheckpointerConfig config = CheckpointerConfig.fromMap(checkpointStore.toCheckpointerConfig());
            registrar = runnerConfig -> runnerConfig.setCheckpointerConfig(config);
        } else if ("in_memory".equals(type) || "redis".equals(type)) {
            if (isGatewayStoreOpen && "in_memory".equals(type)) {
                log.warn("{} is in_memory: the session checkpoints of this process stay in it, other pods do not "
                        + "see them", CHECKPOINTER_TYPE_PROPERTY);
            }
            registrar = new DefaultMiddlewareAdapterRegistrar(middlewareProperties, credentialDecryptor,
                    redisClientProvider.getIfAvailable());
        } else {
            var matches = storeProviders.stream().filter(provider -> type.equals(provider.type())).toList();
            if (matches.size() != 1) {
                throw new IllegalStateException(
                        "Expected one CheckpointKVStoreProvider for type " + type + ", found " + matches.size());
            }
            String ref = middlewareProperties.getCheckpointer().getConnectionRef();
            if (ref == null || ref.isBlank()) {
                throw new IllegalArgumentException("checkpointer.connection-ref must not be blank for type " + type);
            }
            BaseKVStore store = matches.get(0).getStore(ref);
            if (store == null) {
                throw new IllegalStateException("CheckpointKVStoreProvider returned null for type " + type);
            }
            CheckpointerConfig config = CheckpointerConfig
                    .fromMap(Map.of("type", "persistence", "conf", Map.of("kv_store", store)));
            registrar = runnerConfig -> runnerConfig.setCheckpointerConfig(config);
        }
        registrar.applyToRunnerConfig(RunnerConfig.getRunnerConfig());
        return registrar;
    }
}
