/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;

/**
 * Default {@link AuditLogProvider}: writes each audit record to the SLF4J logger
 * {@code openjiuwen.audit} with the attributes as SLF4J key-value pairs.
 *
 * <p>The Python implementation exports through the OpenTelemetry Python SDK. In the JVM the
 * equivalent export is done by the OpenTelemetry Java agent (or the opentelemetry-logback-appender)
 * bridging this logger; with key-value capture enabled the pairs become LogRecord attributes. The
 * endpoint, headers and service name are those resolved by {@link Provider} from the same OTEL_*
 * environment variables, which the agent reads as well.
 *
 * @since 2026-12-18
 */
public class Slf4jAuditLogProvider implements AuditLogProvider {
    private static final Logger AUDIT_LOG = LoggerFactory.getLogger(Constants.OTEL_LOGGER_NAME);

    private final String serviceName;

    /**
     * Creates the provider.
     *
     * @param serviceName resolved service name (added as {@code service.name} key-value)
     */
    public Slf4jAuditLogProvider(String serviceName) {
        this.serviceName = serviceName;
    }

    @Override
    public void emit(String severityText, int severityNumber, String body, Map<String, String> attributes) {
        LoggingEventBuilder builder = AUDIT_LOG.atLevel(toLevel(severityText));
        builder = builder.addKeyValue("service.name", serviceName);
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            builder = builder.addKeyValue(entry.getKey(), entry.getValue());
        }
        builder.log(body);
    }

    private static Level toLevel(String severityText) {
        switch (severityText) {
            case "DEBUG":
                return Level.DEBUG;
            case "WARN":
            case "WARNING":
                return Level.WARN;
            case "ERROR":
            case "FATAL":
                return Level.ERROR;
            default:
                return Level.INFO;
        }
    }

    @Override
    public void shutdown() {
        // The logging backend owns flushing; nothing to release here.
    }
}
