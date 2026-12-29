/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.Objects;

/**
 * Port of manager_server/core/import_export/registry.py.
 *
 * <p>Per-request import/export context (Python dataclass {@code ImportExportContext}). It is mutable
 * because the router overwrites {@code operator_id} with the authenticated admin. Both record-style
 * ({@code handler()}) and JavaBean-style ({@code getHandler()}) accessors are provided.
 */
public final class ImportExportContext {

    /** Python default of {@code operator_id}. */
    public static final String DEFAULT_OPERATOR_ID = "xlsx-import";

    private final DbHandler handler;
    private final String authorization;
    private String operatorId;

    /**
     * Creates a context.
     *
     * @param handler database handler
     * @param authorization raw {@code Authorization} header forwarded to the identity center, may be null
     * @param operatorId operator recorded on created rows; null means {@value #DEFAULT_OPERATOR_ID}
     */
    public ImportExportContext(DbHandler handler, String authorization, String operatorId) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.authorization = authorization;
        this.operatorId = operatorId == null ? DEFAULT_OPERATOR_ID : operatorId;
    }

    /**
     * Creates a context with the default operator.
     *
     * @param handler database handler
     * @param authorization authorization header, may be null
     */
    public ImportExportContext(DbHandler handler, String authorization) {
        this(handler, authorization, DEFAULT_OPERATOR_ID);
    }

    /**
     * Creates a context without authorization and with the default operator.
     *
     * @param handler database handler
     */
    public ImportExportContext(DbHandler handler) {
        this(handler, null, DEFAULT_OPERATOR_ID);
    }

    /**
     * Returns the database handler.
     *
     * @return handler
     */
    public DbHandler handler() {
        return handler;
    }

    /**
     * Returns the raw authorization header.
     *
     * @return authorization header or null
     */
    public String authorization() {
        return authorization;
    }

    /**
     * Returns the operator id.
     *
     * @return operator id
     */
    public String operatorId() {
        return operatorId;
    }

    /**
     * Returns the database handler.
     *
     * @return handler
     */
    public DbHandler getHandler() {
        return handler;
    }

    /**
     * Returns the raw authorization header.
     *
     * @return authorization header or null
     */
    public String getAuthorization() {
        return authorization;
    }

    /**
     * Returns the operator id.
     *
     * @return operator id
     */
    public String getOperatorId() {
        return operatorId;
    }

    /**
     * Overwrites the operator id (Python {@code context.operator_id = ...}).
     *
     * @param operatorId new operator id
     */
    public void setOperatorId(String operatorId) {
        this.operatorId = operatorId;
    }
}
