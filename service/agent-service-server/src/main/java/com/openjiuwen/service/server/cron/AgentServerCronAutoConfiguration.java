/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.CronJobMethodDispatcher;
import com.openjiuwen.runtime.cron.CronJobRepository;
import com.openjiuwen.runtime.cron.CronModelResolver;
import com.openjiuwen.runtime.cron.CronPolicyRepository;
import com.openjiuwen.runtime.cron.CronProjectGate;
import com.openjiuwen.runtime.cron.CronPushDispatcher;
import com.openjiuwen.runtime.cron.GatewayCronAutoConfiguration;
import com.openjiuwen.runtime.cron.GatewayCronProperties;
import com.openjiuwen.runtime.cron.InMemoryCronPolicyRepository;
import com.openjiuwen.runtime.cron.JsonFileCronJobRepository;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.e2a.dispatch.E2ADispatchConfiguration;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;
import com.openjiuwen.service.e2a.ingress.E2AWireConfiguration;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;
import com.openjiuwen.service.server.bootstrap.AgentServerProperties;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;

/**
 * Runs scheduled tasks inside the AgentServer of the personal edition.
 *
 * <p>The gateway that fronts this server stops scheduling on its own and
 * forwards {@code cron.job.*} here. This configuration supplies the three
 * pieces the cron module then lacks: a job store, an execution path and a way
 * to return results. The store is the gateway's {@code cron_jobs.json} in the
 * data directory the two processes share, so jobs created before the switch
 * and jobs of a gateway that schedules again later are the same file.
 *
 * @since 2026-12-23
 */
@AutoConfiguration(after = {E2ADispatchConfiguration.class, E2AWireConfiguration.class})
@AutoConfigureBefore(value = GatewayCronAutoConfiguration.class,
        name = "com.openjiuwen.service.app.autoconfigure.AgentServiceCronAutoConfiguration")
@ConditionalOnProperty(prefix = "openjiuwen.runtime.cron", name = "enabled", havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties(GatewayCronProperties.class)
public class AgentServerCronAutoConfiguration {
    /** Path of the gateway's cron file below the shared data directory. */
    static final String CRON_FILE_UNDER_DATA_DIRECTORY = "profile/gateway/cron/cron_jobs.json";

    private static final String FILE_STORE_PROPERTY = "file-store-enabled";

    /**
     * Provides the execution client that runs a task through the E2A dispatcher.
     *
     * <p>The dispatcher is looked up on first use. It is built from the request handler, and the
     * handler takes the cron dispatcher of this module, so resolving it here would close a circle
     * while the handler is still being created.
     *
     * @param dispatcher provider of the dispatcher every ingress uses
     * @param serverPush registry of gateway connections, absent when the WebSocket ingress is off
     * @return execution client
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnBean(E2ADispatcher.class)
    @ConditionalOnMissingBean(CronExecutionClient.class)
    public CronExecutionClient agentServerCronExecutionClient(
            org.springframework.beans.factory.ObjectProvider<E2ADispatcher> dispatcher,
            org.springframework.beans.factory.ObjectProvider<E2AServerPush> serverPush) {
        return new AgentServerCronExecutionClient(dispatcher::getIfAvailable, serverPush.getIfAvailable());
    }

    /**
     * Provides the push dispatcher that returns results to the gateway.
     *
     * @param serverPush registry of gateway connections
     * @return push dispatcher
     */
    @Bean
    @ConditionalOnBean(E2AServerPush.class)
    @ConditionalOnMissingBean(CronPushDispatcher.class)
    public CronPushDispatcher agentServerCronPushDispatcher(E2AServerPush serverPush) {
        return new AgentServerCronPushDispatcher(serverPush);
    }

    /**
     * Provides the backend behind the agent's cron tools. It forwards to the cron dispatcher once
     * available, the same entry the gateway calls.
     *
     * @param dispatcher provider of the cron method dispatcher
     * @return cron tool backend
     */
    @Bean
    @ConditionalOnMissingBean(HarnessCronBackend.class)
    public HarnessCronBackend agentServerCronToolBackend(
            org.springframework.beans.factory.ObjectProvider<CronJobMethodDispatcher> dispatcher) {
        return new AgentServerCronToolBackend(dispatcher::getIfAvailable);
    }

    /**
     * Provides a model resolver backed by the personal-edition {@code config.yaml}, so cron
     * {@code model_name} values are validated and aliases canonicalized like Python.
     *
     * @param models configuration reader for the user's model list
     * @return config-backed model resolver
     */
    @Bean
    @ConditionalOnMissingBean(CronModelResolver.class)
    public CronModelResolver agentServerCronModelResolver(YamlModelConfigReader models) {
        return new ConfigCronModelResolver(models);
    }

    /**
     * Provides the project gate that reads the shared project lifecycle files.
     *
     * @param serverProperties startup parameters that name the data directory
     * @return file based project gate
     */
    @Bean
    @ConditionalOnMissingBean(CronProjectGate.class)
    public CronProjectGate agentServerCronProjectGate(AgentServerProperties serverProperties) {
        return new FileCronProjectGate(serverProperties.resolveDataDirectory());
    }

    /**
     * Provides the job store shared with the gateway.
     *
     * @param properties cron properties
     * @param serverProperties startup parameters that name the data directory
     * @return file based job store
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(CronJobRepository.class)
    @ConditionalOnProperty(prefix = "openjiuwen.runtime.cron", name = FILE_STORE_PROPERTY, havingValue = "true")
    public CronJobRepository agentServerCronJobRepository(GatewayCronProperties properties,
            AgentServerProperties serverProperties) {
        Path file = cronFile(properties, serverProperties);
        return new JsonFileCronJobRepository(file);
    }

    /**
     * Provides the policy store; the personal edition has no {@code cron_policy} table.
     *
     * @return in-memory policy store
     */
    @Bean
    @ConditionalOnMissingBean(CronPolicyRepository.class)
    @ConditionalOnProperty(prefix = "openjiuwen.runtime.cron", name = FILE_STORE_PROPERTY, havingValue = "true")
    public CronPolicyRepository agentServerCronPolicyRepository() {
        return new InMemoryCronPolicyRepository();
    }

    /**
     * Resolves the cron file: the configured path, else the gateway's file in the shared data directory.
     *
     * @param properties cron properties
     * @param serverProperties startup parameters that name the data directory
     * @return absolute path of {@code cron_jobs.json}
     */
    static Path cronFile(GatewayCronProperties properties, AgentServerProperties serverProperties) {
        String configured = properties.getFilePath();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim()).toAbsolutePath().normalize();
        }
        return serverProperties.resolveDataDirectory().resolve(CRON_FILE_UNDER_DATA_DIRECTORY).toAbsolutePath()
                .normalize();
    }
}
