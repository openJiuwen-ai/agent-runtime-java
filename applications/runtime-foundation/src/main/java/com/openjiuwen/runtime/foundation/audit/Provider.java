/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/audit/provider.py: installs the process-wide audit Logs provider from the
 * deployment environment variables.
 *
 * <p>Each process (gateway, agent server, worker) calls it once at startup. Only logs are
 * installed (no traces/metrics). When disabled or on failure it stays a no-op and never blocks
 * startup. The provider itself comes from an {@link AuditLogProviderFactory}; the default factory
 * builds a {@link Slf4jAuditLogProvider} (see its Javadoc for how records reach OTLP in the JVM).
 *
 * @since 2026-12-18
 */
public final class Provider {
    private static final Logger LOG = LoggerFactory.getLogger(Provider.class);

    private static final Set<String> HTTP_PROTOCOLS = Set.of("http", "http/protobuf", "otlphttp");

    private static final Set<String> TRUE_VALUES = Set.of("1", "true", "yes", "on");

    private static final Object LOCK = new Object();

    private static final AuditLogProviderFactory DEFAULT_FACTORY =
        (endpoint, headers, serviceName) -> new Slf4jAuditLogProvider(serviceName);

    private static volatile AuditLogProvider globalProvider;

    private static AuditLogProvider installedProvider;

    private static boolean shutdownHookRegistered;

    private static volatile AuditLogProviderFactory factory = DEFAULT_FACTORY;

    private Provider() {
    }

    /**
     * Installs the process-level Logs provider from {@code System.getenv}.
     *
     * @param service local service name (prefixed with {@code jiuwenclaw-})
     * @return true on success (or when a provider already exists); false when disabled or failed
     */
    public static boolean installLogProviderFromEnv(String service) {
        return installLogProviderFromEnv(service, System::getenv);
    }

    /**
     * Installs the process-level Logs provider using the given environment lookup (Spring apps can
     * pass {@code environment::getProperty} so {@code .env} files apply).
     *
     * @param service local service name
     * @param env environment lookup returning {@code null} for unset variables
     * @return true on success (or when a provider already exists); false when disabled or failed
     */
    public static boolean installLogProviderFromEnv(String service, UnaryOperator<String> env) {
        try {
            return install(service, env);
        } catch (RuntimeException ex) {
            // Mirrors the Python "except Exception": installation must never block startup.
            LOG.warn("audit log provider install failed: {}", ex.toString());
            return false;
        }
    }

    /**
     * Flushes and shuts down the provider installed by this class before process exit so the tail
     * of the audit stream is not lost; also used by tests.
     */
    public static void shutdownInstalledProvider() {
        AuditLogProvider provider;
        synchronized (LOCK) {
            provider = installedProvider;
            if (provider == null) {
                return;
            }
            installedProvider = null;
            if (globalProvider == provider) {
                globalProvider = null;
            }
        }
        try {
            provider.shutdown();
        } catch (RuntimeException ex) {
            // Mirrors the Python "except Exception" around provider.shutdown().
            LOG.warn("audit log provider shutdown failed: {}", ex.toString());
        }
    }

    /**
     * Returns the installed process-wide provider (Python {@code _sdk_logger_provider}).
     *
     * @return the provider, empty when none is installed
     */
    public static Optional<AuditLogProvider> sdkLoggerProvider() {
        return Optional.ofNullable(globalProvider);
    }

    /**
     * Registers a provider installed by another component (Python
     * {@code opentelemetry._logs.set_logger_provider} called by telemetry).
     *
     * @param provider the provider, {@code null} to clear
     */
    public static void setGlobalLoggerProvider(AuditLogProvider provider) {
        globalProvider = provider;
    }

    /**
     * Replaces the provider factory (tests or a real OTEL SDK integration).
     *
     * @param newFactory factory, {@code null} restores the default
     */
    public static void setProviderFactory(AuditLogProviderFactory newFactory) {
        factory = newFactory == null ? DEFAULT_FACTORY : newFactory;
    }

    private static boolean install(String service, UnaryOperator<String> env) {
        if (!TRUE_VALUES.contains(get(env, "OTEL_ENABLED").strip().toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (sdkLoggerProvider().isPresent()) {
            return true;
        }
        if (!httpProtocol(env)) {
            String protocol = firstNonEmpty(get(env, "OTEL_EXPORTER_OTLP_LOGS_PROTOCOL"),
                get(env, "OTEL_EXPORTER_OTLP_PROTOCOL"), "");
            LOG.warn("audit log provider skipped: protocol {} is not OTLP/HTTP",
                protocol.isEmpty() ? "(empty)" : protocol);
            return false;
        }
        String endpoint = logsEndpoint(env);
        if (endpoint.isEmpty()) {
            LOG.warn("audit log provider skipped: OTEL endpoint is empty");
            return false;
        }
        String serviceName = Emitter.resolveServiceName(service).orElse("");
        if (serviceName.isEmpty() || !serviceName.startsWith(Constants.SERVICE_NAME_PREFIX)) {
            LOG.warn("audit log provider skipped: service name is empty");
            return false;
        }

        Map<String, String> headers = otlpHeaders(env).orElse(Map.of());
        AuditLogProvider provider = factory.create(endpoint, headers, serviceName);
        synchronized (LOCK) {
            globalProvider = provider;
            installedProvider = provider;
            if (!shutdownHookRegistered) {
                Thread hook = new Thread(Provider::shutdownInstalledProvider, "audit-log-provider-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHookRegistered = true;
            }
        }
        LOG.info("audit log provider installed service={} endpoint={}", serviceName, endpoint);
        return true;
    }

    private static String get(UnaryOperator<String> env, String name) {
        String value = env.apply(name);
        return value == null ? "" : value;
    }

    private static String firstNonEmpty(String first, String second, String fallback) {
        if (!first.isEmpty()) {
            return first;
        }
        if (!second.isEmpty()) {
            return second;
        }
        return fallback;
    }

    /**
     * Whether the configured OTLP protocol is HTTP (default {@code http/protobuf}).
     *
     * @param env environment lookup
     * @return true for an HTTP protocol
     */
    static boolean httpProtocol(UnaryOperator<String> env) {
        String protocol = firstNonEmpty(get(env, "OTEL_EXPORTER_OTLP_LOGS_PROTOCOL"),
            get(env, "OTEL_EXPORTER_OTLP_PROTOCOL"), "http/protobuf").strip().toLowerCase(Locale.ROOT);
        return HTTP_PROTOCOLS.contains(protocol);
    }

    /**
     * The logs-specific endpoint is used as is; a generic endpoint gets {@code /v1/logs}
     * appended.
     *
     * @param env environment lookup
     * @return the endpoint, empty when unset
     */
    static String logsEndpoint(UnaryOperator<String> env) {
        String specific = stripTrailingSlashes(get(env, "OTEL_EXPORTER_OTLP_LOGS_ENDPOINT").strip());
        if (!specific.isEmpty()) {
            return specific;
        }
        String base = stripTrailingSlashes(get(env, "OTEL_EXPORTER_OTLP_ENDPOINT").strip());
        if (base.isEmpty()) {
            return "";
        }
        if (base.endsWith("/v1/logs")) {
            return base;
        }
        return base + "/v1/logs";
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Parses {@code key=value,key2=value2} OTLP headers.
     *
     * @param env environment lookup
     * @return the headers, empty when none parse
     */
    static Optional<Map<String, String>> otlpHeaders(UnaryOperator<String> env) {
        String raw = firstNonEmpty(get(env, "OTEL_EXPORTER_OTLP_LOGS_HEADERS"),
            get(env, "OTEL_EXPORTER_OTLP_HEADERS"), "").strip();
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> parsed = new LinkedHashMap<>();
        for (String part : raw.split(",", -1)) {
            int idx = part.indexOf('=');
            if (idx < 0) {
                continue;
            }
            String key = part.substring(0, idx).strip();
            if (!key.isEmpty()) {
                parsed.put(key, part.substring(idx + 1).strip());
            }
        }
        return parsed.isEmpty() ? Optional.empty() : Optional.of(parsed);
    }
}
