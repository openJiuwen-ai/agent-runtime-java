/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Entry point of the AgentServer instance.
 *
 * <p>The application is a Spring Boot application whose web server listens on port 8766 (design D18). The port is
 * the gateway's default port for the HTTP ingress of an AgentServer and matches the "sse" container port of the
 * enterprise deployment template, so the personal edition (WebSocket) and the enterprise edition (HTTP and SSE)
 * run the same process on the same port. The
 * E2A protocol layer registers its WebSocket endpoint and HTTP controller through its own auto-configuration
 * once the request handler bean of {@link AgentServerConfiguration} is present. The auto-configurations of the
 * runtime SDK are not excluded: the agent-core version the runtime declares matches the one on the class path,
 * so the exclusion the private repository needed no longer applies (design section 5.9).
 *
 * @since 2026-12-18
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.server")
@EnableConfigurationProperties(AgentServerProperties.class)
public class AgentServerApplication {

    private static final Logger log = LoggerFactory.getLogger(AgentServerApplication.class);

    /**
     * Starts the AgentServer.
     *
     * @param args the command line arguments of the process
     */
    public static void main(String[] args) {
        SpringApplication.run(AgentServerApplication.class, args);
        log.info("AgentServer started");
    }

    /**
     * Non-public so the application is only started through {@link #main}.
     */
    AgentServerApplication() {
    }

    /**
     * Starts the application with a caller-supplied configuration. Intended for tests.
     *
     * @param args command line arguments
     * @return the running context
     */
    public static ConfigurableApplicationContext start(String[] args) {
        return SpringApplication.run(AgentServerApplication.class, args);
    }
}
