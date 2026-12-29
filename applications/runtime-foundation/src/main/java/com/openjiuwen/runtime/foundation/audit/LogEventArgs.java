/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keyword arguments of Python {@code log_event} (foundation/audit/facade.py) as a fluent argument
 * object, since Java has no keyword arguments. Defaults are the Python defaults.
 *
 * @since 2026-12-18
 */
public final class LogEventArgs {
    private final String submdl;

    private final String proc;

    private boolean success = true;

    private String uid;

    private String rspcd;

    private String desc;

    private String error = "";

    private String message = "";

    private String level;

    private String sessionId = "";

    private String requestId = "";

    private String userId = "";

    private String botId = "";

    private String groupId = "";

    private Map<String, Object> extra;

    private final Map<String, Object> details = new LinkedHashMap<>();

    /**
     * Creates the arguments with the two required values.
     *
     * @param submdl sub-module (SUBMDL)
     * @param proc procedure (PROC)
     */
    public LogEventArgs(String submdl, String proc) {
        this.submdl = submdl;
        this.proc = proc;
    }

    /**
     * Sets {@code success}.
     *
     * @param value success flag
     * @return this
     */
    public LogEventArgs success(boolean value) {
        this.success = value;
        return this;
    }

    /**
     * Sets {@code uid}.
     *
     * @param value user id
     * @return this
     */
    public LogEventArgs uid(String value) {
        this.uid = value;
        return this;
    }

    /**
     * Sets {@code rspcd}.
     *
     * @param value response code
     * @return this
     */
    public LogEventArgs rspcd(String value) {
        this.rspcd = value;
        return this;
    }

    /**
     * Sets {@code desc}.
     *
     * @param value description
     * @return this
     */
    public LogEventArgs desc(String value) {
        this.desc = value;
        return this;
    }

    /**
     * Sets {@code error}.
     *
     * @param value error text
     * @return this
     */
    public LogEventArgs error(String value) {
        this.error = value;
        return this;
    }

    /**
     * Sets {@code message}.
     *
     * @param value message
     * @return this
     */
    public LogEventArgs message(String value) {
        this.message = value;
        return this;
    }

    /**
     * Sets {@code level}.
     *
     * @param value level
     * @return this
     */
    public LogEventArgs level(String value) {
        this.level = value;
        return this;
    }

    /**
     * Sets {@code session_id}.
     *
     * @param value session id
     * @return this
     */
    public LogEventArgs sessionId(String value) {
        this.sessionId = value;
        return this;
    }

    /**
     * Sets {@code request_id}.
     *
     * @param value request id
     * @return this
     */
    public LogEventArgs requestId(String value) {
        this.requestId = value;
        return this;
    }

    /**
     * Sets {@code user_id}.
     *
     * @param value user id
     * @return this
     */
    public LogEventArgs userId(String value) {
        this.userId = value;
        return this;
    }

    /**
     * Sets {@code bot_id}.
     *
     * @param value bot id
     * @return this
     */
    public LogEventArgs botId(String value) {
        this.botId = value;
        return this;
    }

    /**
     * Sets {@code group_id}.
     *
     * @param value group id
     * @return this
     */
    public LogEventArgs groupId(String value) {
        this.groupId = value;
        return this;
    }

    /**
     * Sets {@code extra}.
     *
     * @param value extra attributes
     * @return this
     */
    public LogEventArgs extra(Map<String, ?> value) {
        this.extra = value == null ? null : new LinkedHashMap<>(value);
        return this;
    }

    /**
     * Adds one {@code **details} entry (merged into extra after it).
     *
     * @param key detail key
     * @param value detail value
     * @return this
     */
    public LogEventArgs detail(String key, Object value) {
        this.details.put(key, value);
        return this;
    }

    String submdl() {
        return submdl;
    }

    String proc() {
        return proc;
    }

    boolean isSuccess() {
        return success;
    }

    String uid() {
        return uid;
    }

    String rspcd() {
        return rspcd;
    }

    String desc() {
        return desc;
    }

    String error() {
        return error;
    }

    String message() {
        return message;
    }

    String level() {
        return level;
    }

    String sessionId() {
        return sessionId;
    }

    String requestId() {
        return requestId;
    }

    String userId() {
        return userId;
    }

    String botId() {
        return botId;
    }

    String groupId() {
        return groupId;
    }

    Map<String, Object> extra() {
        return extra;
    }

    Map<String, Object> details() {
        return details;
    }
}
