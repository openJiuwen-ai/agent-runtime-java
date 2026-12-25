/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.CronModelResolver;
import com.openjiuwen.runtime.cron.CronProjectGate;
import com.openjiuwen.runtime.cron.CronPushDispatcher;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * Minimal runnable verification application for the Java enterprise cron and
 * heartbeat modules.
 *
 * <p>Uses H2 by default for local verification; override
 * {@code spring.datasource.*} to point at the enterprise Gateway database in
 * a pod. The {@code sqlite} profile connects to a local Python-compatible
 * Gateway SQLite database. Cron execution calls the configured AgentServer
 * Runtime HTTP protocol and pushes final results to the configured Gateway
 * live bridge.</p>
 *
 * @since 0.1.6
 */
@SpringBootApplication
public class CronVerifyApplication {
    /**
     * Starts the verification service.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(CronVerifyApplication.class, args);
    }

    /**
     * Provides the AgentServer HTTP execution client.
     *
     * @param runtimeUrl Runtime Manager base URL
     * @param gatewayUrl local Gateway base URL
     * @param isLiveBridgeEnabled whether to mirror stream frames to Gateway live
     * @return execution client
     */
    @Bean
    public CronExecutionClient cronVerifyExecutionClient(
            @Value("${openjiuwen.cron.verify.runtime-url:http://127.0.0.1:8091}") String runtimeUrl,
            @Value("${openjiuwen.cron.verify.gateway-url:http://127.0.0.1:19000}") String gatewayUrl,
            @Value("${openjiuwen.cron.verify.live-bridge-enabled:true}") boolean isLiveBridgeEnabled) {
        return new AgentServerHttpCronExecutionClient(runtimeUrl, gatewayUrl, isLiveBridgeEnabled);
    }

    /**
     * Provides the Gateway live push dispatcher.
     *
     * @param gatewayUrl local Gateway base URL
     * @return push dispatcher
     */
    @Bean
    public CronPushDispatcher cronVerifyPushDispatcher(
            @Value("${openjiuwen.cron.verify.gateway-url:http://127.0.0.1:19000}") String gatewayUrl) {
        return new GatewayCronPushDispatcher(gatewayUrl);
    }

    /**
     * Provides the enterprise model resolver bridge.
     *
     * @param gatewayUrl local Gateway base URL
     * @return model resolver
     */
    @Bean
    public CronModelResolver cronVerifyModelResolver(
            @Value("${openjiuwen.cron.verify.gateway-url:http://127.0.0.1:19000}") String gatewayUrl) {
        return new HttpGatewayCronModelResolver(gatewayUrl);
    }

    /**
     * Provides the project execution gate bridge.
     *
     * @param gatewayUrl local Gateway base URL
     * @return project gate
     */
    @Bean
    public CronProjectGate cronVerifyProjectGate(
            @Value("${openjiuwen.cron.verify.gateway-url:http://127.0.0.1:19000}") String gatewayUrl) {
        return new HttpGatewayCronProjectGate(gatewayUrl);
    }
}
