/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot entry point. Java port of the Python application of the same name.
 *
 * @since 2026-12-18
 */
@SpringBootApplication
public class AgentRuntimeApplication {
    /**
     * Starts the application. With command-line arguments the Python CLI contract applies
     * ({@code --mode local|server [--env-file F] [--host H] [--port P]}, see {@link Cli}); without arguments the
     * Spring application starts directly on the current environment (IDE / tests).
     *
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        if (args.length > 0) {
            Cli.main(java.util.List.of(args));
            return;
        }
        SpringApplication.run(AgentRuntimeApplication.class, args);
    }
}
