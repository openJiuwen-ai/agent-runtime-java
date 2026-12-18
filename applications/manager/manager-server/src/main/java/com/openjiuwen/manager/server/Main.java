/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import org.springframework.boot.SpringApplication;

/**
 * Port of manager_server/main.py.
 *
 * <p>Process entry point, equivalent to {@code uvicorn manager_server.app:app}: starts the Spring application;
 * the bind host and port come from {@code MANAGER_REST_HOST} / {@code MANAGER_REST_PORT} (applied by
 * {@link App}).
 *
 * @since 2026-12-18
 */
public final class Main {
    private Main() {
    }

    /**
     * Starts the manager API.
     *
     * @param args command-line arguments (passed to Spring)
     */
    public static void main(String[] args) {
        SpringApplication.run(ManagerServerApplication.class, args);
    }
}
