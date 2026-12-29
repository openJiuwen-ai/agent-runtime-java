/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/audit/facade.py (AuditManager): the in-process audit facade
 * ({@code log_audit} / {@code log_event} -> attributes -> OTEL Logs emit). The process singleton is
 * managed by {@link Facade#getAuditManager()}.
 *
 * <p>The write-out end comes from the in-process provider (telemetry); {@link #applyConfig} only
 * updates format / identity and no longer rebuilds an exporter from {@code body.otel}.
 *
 * @since 2026-12-18
 */
public class AuditManager {
    private static final Logger LOG = LoggerFactory.getLogger(AuditManager.class);

    /** Text appended to the default body on success (same bytes as Python, means "succeeded"). */
    private static final String SUCCESS_TEXT = "\u6210\u529f";

    /** Text appended to the default body on failure (same bytes as Python, means "failed"). */
    private static final String FAILURE_TEXT = "\u5931\u8d25";

    private final ReentrantLock lock = new ReentrantLock();

    private final UnaryOperator<String> env;

    private AuditLogConfig config;

    private AuditEmitter emitter;

    /**
     * Creates a manager with the default configuration and the shared-provider emitter.
     */
    public AuditManager() {
        this(null, null);
    }

    /**
     * Creates a manager.
     *
     * @param config configuration, {@code null} for the default
     * @param emitter emitter override, {@code null} for the shared-provider emitter
     * @throws SchemaValidationError when the configuration is invalid
     */
    public AuditManager(AuditLogConfig config, AuditEmitter emitter) {
        this(config, emitter, System::getenv);
    }

    /**
     * Creates a manager with an explicit environment lookup (used for {@code HOSTNAME}).
     *
     * @param config configuration, {@code null} for the default
     * @param emitter emitter override, {@code null} for the shared-provider emitter
     * @param env environment lookup
     * @throws SchemaValidationError when the configuration is invalid
     */
    public AuditManager(AuditLogConfig config, AuditEmitter emitter, UnaryOperator<String> env) {
        AuditLogConfig cfg = config != null ? config : Config.defaultConfig();
        cfg.validate();
        this.config = cfg;
        this.emitter = Emitter.buildEmitter(cfg.otel(), cfg.service(), emitter);
        this.env = env;
    }

    /**
     * Current configuration.
     *
     * @return the configuration
     */
    public AuditLogConfig config() {
        lock.lock();
        try {
            return config;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Captures a configuration snapshot.
     *
     * @return the snapshot
     */
    public AuditSnapshot snapshot() {
        lock.lock();
        try {
            return AuditSnapshot.fromConfig(config);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Current emitter (test visibility, Python {@code _emitter}).
     *
     * @return the emitter
     */
    AuditEmitter emitter() {
        lock.lock();
        try {
            return emitter;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Replaces format / identity / ... after validation; the emitter is not rebuilt (otel is
     * managed by the deployment / telemetry).
     *
     * @param payload validated configuration
     * @throws SchemaValidationError when invalid; the previous configuration stays in effect
     */
    public void applyConfig(AuditLogConfig payload) {
        payload.validate();
        lock.lock();
        try {
            this.config = payload;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Parses, validates and applies a flat payload. A missing {@code service} keeps the local
     * service; a missing {@code otel} block keeps the current one so {@code from_dict} does not
     * fail (it does not drive the emitter).
     *
     * @param payload flat payload
     * @throws SchemaValidationError when invalid; the previous configuration stays in effect
     */
    public void applyConfig(Map<String, ?> payload) {
        Map<String, Object> data = new LinkedHashMap<>(payload);
        lock.lock();
        try {
            if (!data.containsKey("service") && config.service() != null) {
                data.put("service", config.service());
            }
            if (!data.containsKey("otel")) {
                Map<String, Object> otel = new LinkedHashMap<>();
                otel.put("enabled", config.otel().enabled());
                otel.put("endpoint", config.otel().endpoint());
                otel.put("protocol", config.otel().protocol());
                otel.put("headers", new LinkedHashMap<>(config.otel().headers()));
                data.put("otel", otel);
            }
        } finally {
            lock.unlock();
        }
        AuditLogConfig cfg = AuditLogConfig.fromDict(data, true);
        lock.lock();
        try {
            // Emitter: a test override stays; otherwise the shared-provider emitter is kept.
            this.config = cfg;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Injects the emitter (tests or process wiring); the previous one is shut down.
     *
     * @param newEmitter the emitter
     */
    public void setEmitter(AuditEmitter newEmitter) {
        lock.lock();
        try {
            AuditEmitter old = this.emitter;
            this.emitter = newEmitter;
            if (old != newEmitter) {
                try {
                    old.shutdown();
                } catch (RuntimeException ex) {
                    // Mirrors the Python "except Exception: pass" around the old emitter shutdown.
                    LOG.debug("audit emitter shutdown failed: {}", ex.toString());
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Shuts down the current emitter (called when the singleton is reset in tests).
     */
    public void shutdown() {
        AuditEmitter current = emitter();
        try {
            current.shutdown();
        } catch (RuntimeException ex) {
            // Mirrors the Python "except Exception: pass".
            LOG.debug("audit emitter shutdown failed: {}", ex.toString());
        }
    }

    /**
     * Assembles the attributes and emits. Caller errors (missing level / illegal event_type) raise
     * {@link FormatError}; emit failures are logged and swallowed.
     *
     * @param eventType {@code UA} or {@code EVT} (case-insensitive)
     * @param level level; {@code WARNING} is normalized to {@code WARN}
     * @param fields explicit fields (Python {@code **fields}), may be {@code null}
     * @throws FormatError for an illegal event type or level
     */
    public void logAudit(String eventType, String level, Map<String, ?> fields) {
        String keyword = (eventType == null ? "" : eventType).strip().toUpperCase(Locale.ROOT);
        if (!Constants.KEYWORDS.contains(keyword)) {
            throw new FormatError("event_type must be one of ('UA', 'EVT'), got " + Validator.pyRepr(eventType));
        }
        if (level == null || level.strip().isEmpty()) {
            throw new FormatError("level is required");
        }
        String levelNorm = level.strip().toUpperCase(Locale.ROOT);
        if ("WARNING".equals(levelNorm)) {
            levelNorm = "WARN";
        }
        if (!Constants.LEVELS.contains(levelNorm)) {
            throw new FormatError("level must be one of ('DEBUG', 'INFO', 'WARN', 'ERROR', 'FATAL'), got "
                + Validator.pyRepr(level));
        }

        AuditSnapshot snap = snapshot();
        AuditEmitter current = emitter();

        Map<String, String> attributes = Attributes.buildAuditAttributes(snap, keyword, levelNorm, fields);
        String body = selectBody(attributes, keyword, snap.format().placeholder());
        try {
            current.emit(levelNorm, body, attributes);
        } catch (RuntimeException ex) {
            // Mirrors the Python "except Exception": auditing must not break the business call.
            LOG.warn("audit emit failed: {}", ex.toString());
        }
    }

    /**
     * High-level semantic event: success maps to {@code UA}, failure to {@code EVT}, then
     * {@link #logAudit(String, String, Map)}.
     *
     * @param args event arguments
     */
    public void logEvent(LogEventArgs args) {
        boolean success = args.isSuccess();
        String eventType = success ? Constants.KEYWORD_UA : Constants.KEYWORD_EVT;
        String lvl = (truthy(args.level()) ? args.level() : (success ? "INFO" : "WARN")).toUpperCase(Locale.ROOT);
        String text;
        if (truthy(args.desc())) {
            text = args.desc();
        } else if (truthy(args.message())) {
            text = args.message();
        } else {
            text = args.submdl() + "." + args.proc() + " " + (success ? SUCCESS_TEXT : FAILURE_TEXT);
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("SUBMDL", args.submdl());
        fields.put("PROC", args.proc());
        fields.put("RESULT", success ? "success" : "fail");
        fields.put("MSG", firstTruthy(args.error(), args.message(), ""));
        fields.put(eventType, text);
        fields.put("UID", firstTruthy(args.uid(), args.userId(), ""));
        fields.put("RSPCD", args.rspcd() != null ? args.rspcd() : (success ? Constants.RSPCD_SUCCESS : ""));
        fields.put("session_id", firstTruthy(args.sessionId(), "", ""));
        fields.put("request_id", firstTruthy(args.requestId(), "", ""));
        fields.put("user_id", firstTruthy(args.userId(), args.uid(), ""));
        fields.put("bot_id", firstTruthy(args.botId(), "", ""));
        fields.put("group_id", firstTruthy(args.groupId(), "", ""));
        Map<String, Object> extra = new LinkedHashMap<>();
        String hostname = env.apply("HOSTNAME");
        extra.put("agent_pod", hostname == null ? "" : hostname);
        if (args.extra() != null) {
            extra.putAll(args.extra());
        }
        extra.putAll(args.details());
        fields.put("extra", extra);
        logAudit(eventType, lvl, fields);
    }

    private static boolean truthy(String value) {
        return value != null && !value.isEmpty();
    }

    private static String firstTruthy(String first, String second, String fallback) {
        if (truthy(first)) {
            return first;
        }
        if (truthy(second)) {
            return second;
        }
        return fallback;
    }

    /**
     * Picks UA/EVT first by event type, then MSG; placeholders count as no body.
     */
    private static String selectBody(Map<String, String> attributes, String eventType, String placeholder) {
        List<String> ordered = "UA".equals(eventType) ? List.of("UA", "MSG", "EVT") : List.of("EVT", "MSG", "UA");
        for (String key : ordered) {
            String value = attributes.get(key);
            if (value == null) {
                continue;
            }
            String text = value.strip();
            if (!text.isEmpty() && !text.equals(placeholder)) {
                return text;
            }
        }
        return eventType;
    }
}
