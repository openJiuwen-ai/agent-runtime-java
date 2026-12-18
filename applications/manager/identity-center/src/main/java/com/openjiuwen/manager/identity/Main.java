/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import org.springframework.boot.SpringApplication;

/**
 * Port of identity_center/main.py.
 *
 * <p>Process entry point, equivalent to {@code uvicorn identity_center.app:app}: listens on
 * {@code IDENTITY_REST_HOST}:{@code IDENTITY_REST_PORT} (bound through {@code server.address} / {@code server.port}
 * in {@code application.yml}, defaults {@code 0.0.0.0:8770}) with INFO logging.
 *
 * @since 2026-12-18
 */
public final class Main {
    private Main() {
    }

    /**
     * Starts the identity service.
     *
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(IdentityCenterApplication.class, args);
    }
}
