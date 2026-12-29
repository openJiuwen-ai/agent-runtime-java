/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import org.slf4j.LoggerFactory;

/**
 * Port of identity_center/infrastructure/logger.py.
 *
 * <p>Structured logging, in the same style as claw_manager and the gateway side so log lines can be correlated.
 * Python configures structlog (log level, ISO-8601 UTC timestamp, console renderer on stderr). In Java the logging
 * backend is Logback, configured by Spring Boot from {@code application.yml} (the console pattern there prints
 * an ISO-8601 UTC timestamp and the level) before any bean exists, so {@link #configureLogging()} only marks the
 * startup step; structured key/value pairs are rendered as {@code key=value} in the message.
 *
 * @since 2026-12-18
 */
public final class Logger {
    private static volatile boolean configured;

    private Logger() {
    }

    /**
     * Logging configuration step of the startup sequence. Idempotent: Spring Boot has already applied the
     * Logback configuration, so this only records that the step ran.
     */
    public static void configureLogging() {
        configured = true;
    }

    /**
     * Whether {@link #configureLogging()} ran.
     *
     * @return true after the startup step
     */
    public static boolean isConfigured() {
        return configured;
    }

    /**
     * Returns a named logger.
     *
     * @param name logger name (Python module name)
     * @return SLF4J logger
     */
    public static org.slf4j.Logger getLogger(String name) {
        return LoggerFactory.getLogger(name);
    }
}
