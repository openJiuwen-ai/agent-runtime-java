/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of the module-level functions of foundation/audit/facade.py: the unified logging facade
 * over the process-wide {@link AuditManager} singleton.
 *
 * @since 2026-12-18
 */
public final class Facade {
    private static final ReentrantLock MANAGER_LOCK = new ReentrantLock();

    private static AuditManager defaultManager;

    private Facade() {
    }

    /**
     * Returns the process singleton, creating it on first use.
     *
     * @return the manager
     */
    public static AuditManager getAuditManager() {
        MANAGER_LOCK.lock();
        try {
            if (defaultManager == null) {
                defaultManager = new AuditManager();
            }
            return defaultManager;
        } finally {
            MANAGER_LOCK.unlock();
        }
    }

    /**
     * Test helper: replaces the singleton, or rebuilds it (shutting the old one down) when
     * {@code manager} is {@code null}.
     *
     * @param manager replacement, may be {@code null}
     * @return the new singleton
     */
    public static AuditManager resetAuditManager(AuditManager manager) {
        MANAGER_LOCK.lock();
        try {
            if (defaultManager != null && manager == null) {
                defaultManager.shutdown();
            }
            defaultManager = manager != null ? manager : new AuditManager();
            return defaultManager;
        } finally {
            MANAGER_LOCK.unlock();
        }
    }

    /**
     * Same as {@code resetAuditManager(null)}.
     *
     * @return the new singleton
     */
    public static AuditManager resetAuditManager() {
        return resetAuditManager(null);
    }

    /**
     * Logs through the singleton.
     *
     * @param eventType UA or EVT
     * @param level level
     * @param fields explicit fields
     */
    public static void logAudit(String eventType, String level, Map<String, ?> fields) {
        getAuditManager().logAudit(eventType, level, fields);
    }

    /**
     * Logs a semantic event through the singleton.
     *
     * @param args event arguments
     */
    public static void logEvent(LogEventArgs args) {
        getAuditManager().logEvent(args);
    }

    /**
     * {@link #logAudit} with level INFO.
     *
     * @param eventType UA or EVT
     * @param fields explicit fields
     */
    public static void auditInfo(String eventType, Map<String, ?> fields) {
        logAudit(eventType, "INFO", fields);
    }

    /**
     * {@link #logAudit} with level WARN.
     *
     * @param eventType UA or EVT
     * @param fields explicit fields
     */
    public static void auditWarn(String eventType, Map<String, ?> fields) {
        logAudit(eventType, "WARN", fields);
    }

    /**
     * {@link #logAudit} with level ERROR.
     *
     * @param eventType UA or EVT
     * @param fields explicit fields
     */
    public static void auditError(String eventType, Map<String, ?> fields) {
        logAudit(eventType, "ERROR", fields);
    }
}
