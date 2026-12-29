/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import org.slf4j.LoggerFactory;

/**
 * Port of manager_server/infrastructure/logger.py.
 *
 * <p>Structured logging, for correlation with gateway / Agent-Server logs. Python configures structlog (log
 * level, ISO UTC timestamp, console renderer on stderr); the Java port logs through SLF4J/Logback, whose
 * console pattern is configured by Spring Boot, so {@link #configureLogging()} has nothing left to do.
 *
 * @since 2026-12-18
 */
public final class Logger {
    private Logger() {
    }

    /**
     * Python {@code configure_logging}: kept for call-site parity. Logback is configured by Spring Boot
     * ({@code logging.*} properties), so this is intentionally a no-op.
     */
    public static void configureLogging() {
        // Logging backend configuration is owned by Spring Boot / Logback.
    }

    /**
     * Python {@code get_logger}.
     *
     * @param name logger name (Python passes {@code __name__})
     * @return SLF4J logger
     */
    public static org.slf4j.Logger getLogger(String name) {
        return LoggerFactory.getLogger(name);
    }

    /**
     * Convenience overload of {@link #getLogger(String)} for a class.
     *
     * @param type owning class
     * @return SLF4J logger
     */
    public static org.slf4j.Logger getLogger(Class<?> type) {
        return LoggerFactory.getLogger(type);
    }
}
