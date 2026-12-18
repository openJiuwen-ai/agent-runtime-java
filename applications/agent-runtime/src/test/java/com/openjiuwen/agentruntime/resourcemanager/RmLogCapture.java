/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Test helper: Python {@code caplog.at_level(logging.INFO, logger="agent_runtime.resource_manager")} for the RM
 * loggers (the sweeper logs under the Python logger name, the orchestrator under its class name).
 */
final class RmLogCapture implements AutoCloseable {

    private final List<Logger> loggers = new ArrayList<>();

    private final List<Level> previousLevels = new ArrayList<>();

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    private RmLogCapture() {
        appender.start();
        for (String name : List.of("agent_runtime.resource_manager", ResourceOrchestrator.class.getName())) {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            loggers.add(logger);
            previousLevels.add(logger.getLevel());
            logger.setLevel(Level.INFO);
            logger.addAppender(appender);
        }
    }

    /** Starts capturing at INFO. */
    static RmLogCapture atInfo() {
        return new RmLogCapture();
    }

    /** Formatted messages captured so far (Python {@code record.getMessage()}). */
    List<String> messages() {
        List<String> out = new ArrayList<>();
        for (ILoggingEvent event : new ArrayList<>(appender.list)) {
            out.add(event.getFormattedMessage());
        }
        return out;
    }

    @Override
    public void close() {
        for (int i = 0; i < loggers.size(); i++) {
            loggers.get(i).detachAppender(appender);
            loggers.get(i).setLevel(previousLevels.get(i));
        }
        appender.stop();
    }
}
