/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot entry point; port of {@code main()} in manager_server/manager_web.py
 * (console script {@code manager-web}).
 *
 * @since 2026-12-18
 */
@SpringBootApplication
public class ManagerWebApplication {
    /**
     * Starts the application. The Python command-line options are accepted unchanged, see
     * {@link ManagerWebCli}.
     *
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        if (ManagerWebCli.isHelpRequested(args)) {
            System.out.println(ManagerWebCli.USAGE);
            return;
        }
        SpringApplication.run(ManagerWebApplication.class, ManagerWebCli.toSpringArgs(args));
    }
}
