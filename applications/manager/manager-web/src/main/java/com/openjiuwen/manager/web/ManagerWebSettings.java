/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.springframework.core.env.PropertyResolver;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Settings of the Manager Web server: the {@code manager_web_*} and
 * {@code workspace_quota_enabled} fields of manager_server/infrastructure/config.py plus the
 * command-line options of {@code manager_web.main()}.
 *
 * <p>Resolution order per value (mirrors argparse defaults taken from pydantic settings):
 * the command-line option (translated by {@link ManagerWebCli} into a {@code manager-web.*}
 * property), then the environment variable (OS environment, Java system property or the
 * imported {@code .env} file), then the Python default. Empty values are ignored like pydantic's
 * {@code env_ignore_empty=True}.
 *
 * @param host bind host ({@code MANAGER_WEB_HOST}, default {@code localhost})
 * @param port bind port ({@code MANAGER_WEB_PORT}, default 5273)
 * @param dist explicitly configured dist directory ({@code --dist}); empty means "use the
 *     packaged UI or the default {@link ManagerWeb#managerWebDist()}"
 * @param proxyTarget Manager Server REST base URL ({@code MANAGER_WEB_PROXY_TARGET})
 * @param logLevel log level ({@code MANAGER_WEB_LOG_LEVEL}, default {@code info})
 * @param isWorkspaceQuotaEnabled {@code WORKSPACE_QUOTA_ENABLED}, default false
 * @param idpTarget legacy {@code --idp-target} option, only used to log a warning
 * @since 2026-12-18
 */
public record ManagerWebSettings(String host, int port, Optional<String> dist, String proxyTarget, String logLevel,
        boolean isWorkspaceQuotaEnabled, Optional<String> idpTarget) {
    /** Property prefix used for translated command-line options. */
    public static final String PREFIX = "manager-web.";

    /** Python default of {@code manager_web_host}. */
    public static final String DEFAULT_HOST = "localhost";

    /** Python default of {@code manager_web_port}. */
    public static final int DEFAULT_PORT = 5273;

    /** Python default of {@code manager_web_proxy_target}. */
    public static final String DEFAULT_PROXY_TARGET = "http://127.0.0.1:8765";

    /** Python default of {@code manager_web_log_level}. */
    public static final String DEFAULT_LOG_LEVEL = "info";

    private static final Set<String> TRUE_VALUES = Set.of("1", "on", "t", "true", "y", "yes");

    private static final Set<String> FALSE_VALUES = Set.of("0", "off", "f", "false", "n", "no");

    /**
     * Resolves the settings from Spring's environment.
     *
     * @param env property resolver (OS environment, system properties, .env, command line)
     * @return resolved settings
     * @throws IllegalStateException when a value cannot be parsed (pydantic validation error)
     */
    public static ManagerWebSettings from(PropertyResolver env) {
        String host = value(env, "host", "MANAGER_WEB_HOST").orElse(DEFAULT_HOST);
        String portText = value(env, "port", "MANAGER_WEB_PORT").orElse(Integer.toString(DEFAULT_PORT));
        int port;
        try {
            port = Integer.parseInt(portText.strip());
        } catch (NumberFormatException exc) {
            throw new IllegalStateException("argument --port: invalid int value: '" + portText + "'", exc);
        }
        Optional<String> dist = nonEmpty(env.getProperty(PREFIX + "dist"));
        String proxyTarget = value(env, "proxy-target", "MANAGER_WEB_PROXY_TARGET").orElse(DEFAULT_PROXY_TARGET);
        String logLevel = value(env, "log-level", "MANAGER_WEB_LOG_LEVEL").orElse(DEFAULT_LOG_LEVEL);
        boolean isQuotaEnabled = nonEmpty(env.getProperty("WORKSPACE_QUOTA_ENABLED"))
                .map(raw -> parseBool("WORKSPACE_QUOTA_ENABLED", raw)).orElse(false);
        Optional<String> idpTarget = nonEmpty(env.getProperty(PREFIX + "idp-target"));
        return new ManagerWebSettings(host, port, dist, proxyTarget, logLevel, isQuotaEnabled, idpTarget);
    }

    /**
     * Parses a boolean the way pydantic does for {@code bool} fields read from strings.
     *
     * @param name setting name used in the error message
     * @param raw raw value
     * @return the parsed boolean
     * @throws IllegalStateException when the value is not a recognised boolean
     */
    public static boolean parseBool(String name, String raw) {
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if (TRUE_VALUES.contains(normalized)) {
            return true;
        }
        if (FALSE_VALUES.contains(normalized)) {
            return false;
        }
        throw new IllegalStateException(name + ": Input should be a valid boolean, unable to interpret input");
    }

    /**
     * Maps the Python/uvicorn log level name to a Spring Boot {@code logging.level} value.
     *
     * @return Logback level name
     * @throws IllegalStateException for an unknown level
     */
    public String springLogLevel() {
        String normalized = logLevel.strip().toLowerCase(Locale.ROOT);
        switch (normalized) {
            case "critical":
            case "error":
                return "ERROR";
            case "warning":
            case "warn":
                return "WARN";
            case "info":
                return "INFO";
            case "debug":
                return "DEBUG";
            case "trace":
                return "TRACE";
            default:
                throw new IllegalStateException("invalid log level: " + logLevel);
        }
    }

    private static Optional<String> value(PropertyResolver env, String option, String envName) {
        Optional<String> cli = nonEmpty(env.getProperty(PREFIX + option));
        if (cli.isPresent()) {
            return cli;
        }
        return nonEmpty(env.getProperty(envName));
    }

    private static Optional<String> nonEmpty(String raw) {
        return Optional.ofNullable(raw).filter(text -> !text.isEmpty());
    }
}
