/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.time.Clock;

/**
 * Auto-configuration for the AgentServer heartbeat.job.* module.
 *
 * @since 0.1.6
 */
@AutoConfiguration
@EnableConfigurationProperties(HeartbeatProperties.class)
@ConditionalOnProperty(prefix = "openjiuwen.service.heartbeat", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class HeartbeatAutoConfiguration {
    /**
     * Provides the UTC clock when none is registered.
     *
     * @return clock
     */
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock heartbeatClock() {
        return Clock.systemUTC();
    }

    /**
     * Provides the in-memory or JSON-file heartbeat store.
     *
     * @param properties heartbeat properties
     * @return store
     */
    @Bean
    @ConditionalOnMissingBean
    public HeartbeatJobStore heartbeatJobStore(HeartbeatProperties properties) {
        String path = properties.getStorePath();
        if (path != null && !path.isBlank()) {
            return new JsonFileHeartbeatJobStore(Path.of(path.trim()));
        }
        return new InMemoryHeartbeatJobStore();
    }

    /**
     * Provides the fallback heartbeat execution client.
     *
     * @return execution client
     */
    @Bean
    @ConditionalOnMissingBean
    public HeartbeatExecutionClient heartbeatExecutionClient() {
        return new LocalHeartbeatExecutionClient();
    }

    /**
     * Provides the heartbeat scheduler.
     *
     * @param store heartbeat store
     * @param executionClient execution client
     * @param properties heartbeat properties
     * @param clock clock
     * @return scheduler
     */
    @Bean
    @ConditionalOnMissingBean
    public HeartbeatScheduler heartbeatScheduler(HeartbeatJobStore store,
            HeartbeatExecutionClient executionClient, HeartbeatProperties properties, Clock clock) {
        return new HeartbeatScheduler(store, executionClient, properties, clock);
    }

    /**
     * Provides the heartbeat job service.
     *
     * @param store heartbeat store
     * @param scheduler heartbeat scheduler
     * @param properties heartbeat properties
     * @param clock clock
     * @return service
     */
    @Bean
    @ConditionalOnMissingBean
    public HeartbeatJobService heartbeatJobService(HeartbeatJobStore store, HeartbeatScheduler scheduler,
            HeartbeatProperties properties, Clock clock) {
        return new HeartbeatJobService(store, scheduler, properties, clock);
    }

    /**
     * Provides the Gateway-facing heartbeat.job.* method dispatcher.
     *
     * @param service heartbeat job service
     * @return method handler
     */
    @Bean
    @ConditionalOnMissingBean
    public HeartbeatJobMethodHandler heartbeatJobMethodHandler(HeartbeatJobService service) {
        return new HeartbeatJobMethodHandler(service);
    }
}
