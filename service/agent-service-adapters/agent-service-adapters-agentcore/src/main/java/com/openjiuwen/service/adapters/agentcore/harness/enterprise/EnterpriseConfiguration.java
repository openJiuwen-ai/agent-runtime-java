/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.EffectiveConfigLoader;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.EnterpriseConfigResolver;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayConnectionPool;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayDbSettings;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayStore;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.JdbcGatewayStore;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.credential.CredentialSceneType;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.Locale;
import java.util.function.Function;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Assembles the enterprise capabilities of the AgentServer.
 *
 * <p>The configuration registers the edition switch only; the enterprise beans are added here as the migration
 * proceeds. A personal edition resolves to an {@link EnterpriseEdition} whose {@code isEnterprise()} answers
 * false, and nothing else is created: no enterprise implementation class is instantiated, and the behaviour of
 * the personal edition does not change (design D3).
 *
 * <p>An enterprise edition whose assembly fails must not fall back to the personal edition: a configuration
 * that cannot provide a required enterprise bean fails the startup, the way Python refuses to assemble a
 * broken enterprise plane.
 *
 * @since 2026-12-22
 */
@AutoConfiguration
public class EnterpriseConfiguration {
    /** Property that sizes the connection pool of the checkpoint store. */
    public static final String CHECKPOINT_POOL_SIZE_PROPERTY = "openjiuwen.agent-server.checkpoint-pool-size";

    /** Property that names the deployment mode; {@code active-standby} and {@code distributed} share state. */
    public static final String DEPLOYMENT_MODE_PROPERTY = "openjiuwen.agent-server.deployment-mode";

    private static final Logger log = LoggerFactory.getLogger(EnterpriseConfiguration.class);

    /**
     * Creates the configuration.
     */
    public EnterpriseConfiguration() {
    }

    /**
     * Resolves the edition from the Spring property and, when it is absent, from the deployment environment.
     *
     * @param environment the environment the property is read from
     * @return the edition
     */
    @Bean
    @ConditionalOnMissingBean(EnterpriseEdition.class)
    public EnterpriseEdition enterpriseEdition(Environment environment) {
        EnterpriseEdition edition = EnterpriseEdition.resolve(
                environment.getProperty(EnterpriseEdition.EDITION_PROPERTY),
                System::getenv);
        log.info("AgentServer edition resolved: {}", edition.isEnterprise() ? "enterprise" : "personal");
        return edition;
    }

    /**
     * Opens the gateway database for the capabilities that read more than templates: the workspace quota
     * policies, the logging configuration and the stored usage.
     *
     * <p>A personal edition gets {@link GatewayAccess#NONE}: nothing is read and nothing is written. An
     * enterprise edition reads the connection settings from the deployment environment and fails the startup
     * when they are unusable — an enterprise instance without its gateway database must not come up
     * half-configured (design D1, D3).
     *
     * @param edition the resolved edition
     * @return the access, which is also the store the configuration source reads through
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(GatewayAccess.class)
    public GatewayAccess gatewayAccess(EnterpriseEdition edition) {
        if (!edition.isEnterprise()) {
            log.info("AgentServer edition is personal: the gateway database stays closed");
            return GatewayAccess.NONE;
        }
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(System::getenv);
        if (!settings.isUsable()) {
            throw new IllegalStateException("enterprise edition requires a usable gateway database configuration, "
                    + "got: " + settings);
        }
        log.info("AgentServer gateway database opened: {}", settings);
        GatewayConnectionPool pool = new GatewayConnectionPool(settings);
        return settings.isSqlite() ? JdbcGatewayStore.sqlite(pool) : new JdbcGatewayStore(pool);
    }

    /**
     * Opens the session checkpoint store. A personal edition keeps its checkpoints in the process. An enterprise
     * edition shares them through the gateway main database.
     *
     * <p>An enterprise edition whose deployment names no database at all, for instance the Lite edition or a process
     * started without a gateway, keeps its checkpoints in the process and says so in a warning. A deployment that
     * names a database it cannot use fails the startup, and so does one that runs several pods that share state
     * ({@code active-standby}, {@code distributed}) without naming a database: neither may fall back to a local
     * store and silently lose the sessions of other pods.
     *
     * <p>The store opens a connection pool of its own, {@code maxConnections} wide, next to the one {@link
     * #gatewayAccess} opens for the configuration. A checkpoint write holds one connection per operation; kept
     * apart, neither the writes nor the configuration reads wait for the other, and the database must admit the
     * connections of both pools.
     *
     * @param edition the resolved edition
     * @param environment the environment the deployment mode and the pool size are read from
     * @return the store, disabled for a personal edition
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(EnterpriseCheckpointStore.class)
    public EnterpriseCheckpointStore enterpriseCheckpointStore(EnterpriseEdition edition, Environment environment) {
        return openCheckpointStore(edition, System::getenv,
                environment.getProperty(DEPLOYMENT_MODE_PROPERTY, "standalone"),
                environment.getProperty(CHECKPOINT_POOL_SIZE_PROPERTY, Integer.class,
                        EnterpriseCheckpointStore.DEFAULT_MAX_CONNECTIONS));
    }

    /**
     * Opens the session checkpoint store for an edition, by the rule of {@link #enterpriseCheckpointStore}.
     *
     * @param edition the resolved edition
     * @param environment the environment the database settings are read from
     * @param deploymentMode the deployment mode of the process
     * @param maxConnections connections the checkpoint pool holds
     * @return the store, disabled when the edition or the deployment keeps its checkpoints in the process
     * @throws IllegalStateException when an enterprise edition must share its checkpoints and cannot
     */
    static EnterpriseCheckpointStore openCheckpointStore(EnterpriseEdition edition,
            Function<String, String> environment, String deploymentMode, int maxConnections) {
        if (!edition.isEnterprise()) {
            log.info("AgentServer edition is personal: session checkpoints stay in the process");
            return EnterpriseCheckpointStore.disabled();
        }
        GatewayDbSettings settings = GatewayDbSettings.forCheckpoints(environment);
        if (!settings.isUsable()) {
            if (GatewayDbSettings.namesDatabase(environment) || isDistributedMode(deploymentMode)) {
                throw new IllegalStateException("enterprise edition requires a usable checkpoint database "
                        + "configuration (GATEWAY_DB_HOST and CHECKPOINT_DB_TYPE or GATEWAY_DB_TYPE), got: "
                        + settings);
            }
            log.warn("AgentServer edition is enterprise but the deployment names no checkpoint database: session "
                    + "checkpoints stay in this process. Name the gateway database to share them between pods.");
            return EnterpriseCheckpointStore.disabled();
        }
        log.info("AgentServer checkpoint store opened on the gateway database: {} (max connections {})",
                settings.jdbcUrl(), maxConnections);
        return EnterpriseCheckpointStore.open(settings, maxConnections);
    }

    /**
     * Reports whether a deployment mode runs several pods that share state.
     *
     * @param mode deployment mode as configured
     * @return whether the mode runs several pods that share state
     */
    private static boolean isDistributedMode(String mode) {
        String normalized = mode == null ? "" : mode.strip().toLowerCase(Locale.ROOT);
        return "active-standby".equals(normalized) || "distributed".equals(normalized);
    }

    /**
     * Assembles the enterprise configuration source over the gateway database the access opened.
     *
     * <p>A personal edition answers {@link EnterpriseAgentOptions#EMPTY}: the local configuration applies
     * unchanged.
     *
     * @param edition the resolved edition
     * @param access  the gateway database access
     * @param credentialDecryptor credential decryptor for task-memory credentials
     * @return the configuration source
     */
    @Bean
    @ConditionalOnMissingBean(EnterpriseAgentOptions.class)
    public EnterpriseAgentOptions enterpriseAgentOptions(EnterpriseEdition edition, GatewayAccess access,
                                                         CredentialDecryptor credentialDecryptor) {
        if (!edition.isEnterprise()) {
            return EnterpriseAgentOptions.EMPTY;
        }
        if (!(access instanceof GatewayStore store)) {
            throw new IllegalStateException("the enterprise configuration source needs a gateway store, "
                    + "got: " + access.getClass().getName());
        }
        Supplier<Optional<Map<String, Object>>> taskMemoryConfig = () ->
                access.findTaskMemoryConfig().map(config -> decryptTaskMemoryConfig(config, credentialDecryptor));
        return new EnterpriseConfigResolver(new EffectiveConfigLoader(store), taskMemoryConfig);
    }

    private static Map<String, Object> decryptTaskMemoryConfig(Map<String, Object> source,
                                                               CredentialDecryptor decryptor) {
        Map<String, Object> resolved = new LinkedHashMap<>(source);
        Object apiKey = resolved.get("api_key");
        if (apiKey != null) {
            resolved.put("api_key", decryptor.decrypt(String.valueOf(apiKey),
                    CredentialSceneType.TASK_MEMORY_API_KEY));
        }
        return resolved;
    }
}
