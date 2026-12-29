/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import java.util.Map;

/**
 * Port of manager_server/core/template/agent_template.py {@code _TemplateMutation}.
 *
 * <p>A reservation of one agent template row: the row as read under the lock, the template data without the
 * marker, the operation id written into the marker, and whether the reservation was already released.
 *
 * @since 2026-12-18
 */
final class TemplateMutation {
    private final Map<String, Object> row;
    private final Object data;
    private final String operationId;
    private volatile boolean completed;

    TemplateMutation(Map<String, Object> row, Object data, String operationId) {
        this.row = row;
        this.data = data;
        this.operationId = operationId;
    }

    Map<String, Object> row() {
        return row;
    }

    Object data() {
        return data;
    }

    String operationId() {
        return operationId;
    }

    boolean completed() {
        return completed;
    }

    void markCompleted() {
        this.completed = true;
    }
}
