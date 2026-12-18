/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.bridge.SLF4JBridgeHandler;

import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.filter.ThresholdFilter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Port of agent_runtime/logsetup.py.
 *
 * <p>agent-runtime logging assembly (the production observability entry). Two things:
 * <ol>
 * <li>{@link #configureLogging(String)}: makes {@code AGENT_RUNTIME_LOG_LEVEL} actually take effect. The framework
 * configuration ({@code setup_logging}, a YAML dictConfig that pins root and every handler at INFO) is replayed
 * first, then this method finishes the job: root level, handler levels (only relaxed, never tightened), noise
 * reduction of HTTP probe clients, request context injection.</li>
 * <li>Request correlation: a per-thread context plus a root-level filter/formatter. Log lines written while a
 * request is processed get the tail {@code | request_id=... session_id=... user_id=... endpoint=... instance_id=...}
 * (user_id omitted when absent); lines of background tasks (no request context) stay byte-for-byte as before. The
 * framework format string is not changed; each root appender's encoder is wrapped instead.</li>
 * </ol>
 *
 * <p>Python uses a {@code ContextVar}; the Java port uses a thread-local plus the SLF4J {@link MDC} key
 * {@link #REQUEST_TAIL_MDC_KEY} (Spring MVC handles one request per thread). Call site: only the process entry
 * ({@link Cli}) before the server starts. Do <b>not</b> call it in tests (it rewrites the root appenders).
 * Idempotent.
 *
 * @since 2026-12-18
 */
public final class Logsetup {
    /** MDC key carrying the rendered request tail ({@code k=v k=v}); absent outside a request. */
    public static final String REQUEST_TAIL_MDC_KEY = "request_tail";

    /** Valid values of AGENT_RUNTIME_LOG_LEVEL (Python level names). */
    public static final List<String> VALID_LEVELS = List.of("DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL");

    /** HTTP client loggers lowered to WARNING (the health probe writes one INFO line every 10s otherwise). */
    static final List<String> NOISY_HTTP_LOGGERS = List.of("httpx", "httpcore",
        "org.springframework.web.client", "jdk.httpclient.HttpClient", "org.apache.hc.client5.http");

    private static final ThreadLocal<Map<String, String>> CTX =
        ThreadLocal.withInitial(Collections::emptyMap);

    private Logsetup() {
    }

    // ---------------------------------------------------------------- request context

    /**
     * Binds the request context on entering a request (empty-valued fields are dropped).
     *
     * @param fields context fields in display order (for example request_id, session_id, user_id, endpoint,
     *     instance_id); {@code null} and {@code ""} values are dropped, others are rendered with Python
     *     {@code str()}
     * @return the token for {@link #resetRequestLogContext(Token)}
     */
    public static Token setRequestLogContext(Map<String, ?> fields) {
        Map<String, String> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : fields.entrySet()) {
            Object value = entry.getValue();
            if (value == null || "".equals(value)) {
                continue;
            }
            cleaned.put(entry.getKey(), PyCompat.str(value));
        }
        Token token = new Token(CTX.get(), MDC.get(REQUEST_TAIL_MDC_KEY));
        Map<String, String> frozen = Collections.unmodifiableMap(cleaned);
        CTX.set(frozen);
        String tail = renderTail(frozen);
        if (tail.isEmpty()) {
            MDC.remove(REQUEST_TAIL_MDC_KEY);
        } else {
            MDC.put(REQUEST_TAIL_MDC_KEY, tail);
        }
        return token;
    }

    /**
     * Restores the context on leaving a request (must run after the last log line of the request).
     *
     * @param token token returned by {@link #setRequestLogContext(Map)}
     */
    public static void resetRequestLogContext(Token token) {
        if (token.previous().isEmpty()) {
            CTX.remove();
        } else {
            CTX.set(token.previous());
        }
        if (token.previousMdc() == null) {
            MDC.remove(REQUEST_TAIL_MDC_KEY);
        } else {
            MDC.put(REQUEST_TAIL_MDC_KEY, token.previousMdc());
        }
    }

    /**
     * The {@code k=v} string of the current context.
     *
     * @return the tail, empty without context (background task lines get no tail)
     */
    public static String currentLogTail() {
        return renderTail(CTX.get());
    }

    private static String renderTail(Map<String, String> ctx) {
        if (ctx.isEmpty()) {
            return "";
        }
        return ctx.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining(" "));
    }

    /**
     * Idempotent: attaches the request-context filter and formatter to every root appender.
     */
    public static void installRequestContext() {
        loggerContext().ifPresent(ctx -> {
            Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders();
            while (it.hasNext()) {
                Appender<ILoggingEvent> appender = it.next();
                boolean hasFilter = appender.getCopyOfAttachedFiltersList().stream()
                    .anyMatch(f -> f instanceof RequestContextFilter);
                if (!hasFilter) {
                    RequestContextFilter filter = new RequestContextFilter();
                    filter.start();
                    appender.addFilter(filter);
                }
                if (appender instanceof OutputStreamAppender) {
                    OutputStreamAppender<ILoggingEvent> stream = (OutputStreamAppender<ILoggingEvent>) appender;
                    Encoder<ILoggingEvent> encoder = stream.getEncoder();
                    if (encoder != null && !(encoder instanceof ContextFormatter)) {
                        ContextFormatter wrapped = new ContextFormatter(encoder);
                        wrapped.setContext(ctx);
                        wrapped.start();
                        stream.setEncoder(wrapped);
                    }
                }
            }
        });
    }

    // ---------------------------------------------------------------- entry point

    /**
     * {@link #configureLogging(String)} with the level read from {@code AGENT_RUNTIME_LOG_LEVEL}.
     */
    public static void configureLogging() {
        configureLogging(null);
    }

    /**
     * {@link #configureLogging(String, UnaryOperator)} on the process environment (system properties first, then
     * OS environment variables, the way {@link Cli} publishes {@code .env} values).
     *
     * @param level explicit level name, {@code null} to read {@code AGENT_RUNTIME_LOG_LEVEL}
     */
    public static void configureLogging(String level) {
        configureLogging(level, Cli::lookupEnv);
    }

    /**
     * Unified finishing step of the process entry (idempotent; must run after the framework logging setup).
     * <ul>
     * <li>replays the framework {@code setupLogging()} once (reads switches such as
     * {@code OPENJIUWEN_RUNTIME_LOG_FILE=disabled});</li>
     * <li>{@code AGENT_RUNTIME_LOG_LEVEL} sets the root level; appender thresholds are only relaxed, never
     * tightened (deliberate YAML grading is kept, DEBUG requests pass appenders pinned at INFO);</li>
     * <li>HTTP client loggers are lowered to WARNING (one INFO line per health probe every 10s);</li>
     * <li>attaches the request-context filter/formatter.</li>
     * </ul>
     *
     * @param level explicit level name, {@code null} to read {@code AGENT_RUNTIME_LOG_LEVEL} (default INFO)
     * @param env variable lookup
     */
    public static void configureLogging(String level, UnaryOperator<String> env) {
        String source = level;
        if (source == null || source.isEmpty()) {
            String fromEnv = env.apply("AGENT_RUNTIME_LOG_LEVEL");
            source = fromEnv == null ? "INFO" : fromEnv;
        }
        String rawLevel = source.strip().toUpperCase(Locale.ROOT);
        if (!VALID_LEVELS.contains(rawLevel)) {
            LoggerFactory.getLogger("agent_runtime").warn(
                "invalid AGENT_RUNTIME_LOG_LEVEL={}, using INFO", PyCompat.repr(rawLevel));
            rawLevel = "INFO";
        }
        Level target = toLogbackLevel(rawLevel);

        // Replay the framework configuration (idempotent; resets the root appenders then applies the YAML).
        com.openjiuwen.runtime.foundation.log.Config.setupLogging();

        loggerContext().ifPresent(ctx -> {
            Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            root.setLevel(target);
            Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders();
            while (it.hasNext()) {
                relaxThresholds(it.next(), root, target);
            }
            for (String name : NOISY_HTTP_LOGGERS) {
                ctx.getLogger(name).setLevel(Level.WARN);
            }
        });

        installRequestContext();
        bridgeJavaUtilLogging();
    }

    /**
     * Routes {@code java.util.logging} (the embedded Tomcat's logger, the counterpart of uvicorn's loggers that
     * Python routes through the same root handlers) to SLF4J, so container lines share the service format.
     * Spring Boot's logging system normally installs this bridge; the CLI disables that system.
     */
    private static void bridgeJavaUtilLogging() {
        if (!SLF4JBridgeHandler.isInstalled()) {
            SLF4JBridgeHandler.removeHandlersForRootLogger();
            SLF4JBridgeHandler.install();
        }
    }

    /**
     * An appender pinned at a coarser level than requested (such as YAML INFO vs a DEBUG request) is relaxed.
     */
    private static void relaxThresholds(Appender<ILoggingEvent> appender, Logger root, Level target) {
        LoggingEvent probe = new LoggingEvent(Logsetup.class.getName(), root, target, "", null, null);
        for (Filter<ILoggingEvent> filter : appender.getCopyOfAttachedFiltersList()) {
            if (filter instanceof ThresholdFilter && filter.decide(probe) == FilterReply.DENY) {
                ((ThresholdFilter) filter).setLevel(target.levelStr);
            }
        }
    }

    /**
     * Python level name to Logback level (WARNING to WARN, CRITICAL to ERROR).
     *
     * @param pythonLevel upper-case Python level name
     * @return the Logback level
     */
    static Level toLogbackLevel(String pythonLevel) {
        switch (pythonLevel) {
            case "DEBUG":
                return Level.DEBUG;
            case "WARNING":
                return Level.WARN;
            case "ERROR":
            case "CRITICAL":
                return Level.ERROR;
            default:
                return Level.INFO;
        }
    }

    private static java.util.Optional<LoggerContext> loggerContext() {
        Object factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof LoggerContext) {
            return java.util.Optional.of((LoggerContext) factory);
        }
        return java.util.Optional.empty();
    }

    /**
     * Context token (Python {@code contextvars.Token}): the context that was active before
     * {@link #setRequestLogContext(Map)}.
     *
     * @param previous previous context fields
     * @param previousMdc previous MDC tail, {@code null} when none
     * @since 2026-12-18
     */
    public record Token(Map<String, String> previous, String previousMdc) {
    }
}
