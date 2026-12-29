/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/logging} (Python class
 * {@code LoggingConfigUpsertRequest}). A missing {@code level} defaults to {@code "INFO"}; the other
 * levels are optional (at most 16 characters each).
 *
 * <p>Jackson binds the body through the setters, not a creator: a missing key keeps the Python
 * default, while an explicit JSON {@code null} on a field whose Python type has no {@code None} is
 * rejected ({@link Nulls#FAIL}, rendered as 422 like pydantic). A record creator cannot express this
 * because Jackson applies the null policy of creator properties to absent keys as well.
 *
 * @since 2026-12-18
 */
public final class LoggingConfigUpsertRequest {
    @NotNull
    @Size(max = 16)
    private String level = "INFO";

    @Size(max = 16)
    private String consoleLevel;

    @Size(max = 16)
    private String gateway;

    @Size(max = 16)
    private String channel;

    @Size(max = 16)
    private String agentServer;

    @Size(max = 16)
    private String full;

    @Size(max = 16)
    private String harness;

    /**
     * Creates a request holding the Python defaults; Jackson fills it through the setters.
     */
    public LoggingConfigUpsertRequest() {
        // Fields keep their defaults until a key is present in the body.
    }

    /**
     * Returns level.
     *
     * @return the value
     */
    public String level() {
        return level;
    }

    /**
     * Sets level.
     *
     * @param level the value
     */
    @JsonProperty("level")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setLevel(String level) {
        this.level = level;
    }

    /**
     * Returns console_level.
     *
     * @return the value
     */
    public String consoleLevel() {
        return consoleLevel;
    }

    /**
     * Sets console_level.
     *
     * @param consoleLevel the value
     */
    @JsonProperty("console_level")
    public void setConsoleLevel(String consoleLevel) {
        this.consoleLevel = consoleLevel;
    }

    /**
     * Returns gateway.
     *
     * @return the value
     */
    public String gateway() {
        return gateway;
    }

    /**
     * Sets gateway.
     *
     * @param gateway the value
     */
    @JsonProperty("gateway")
    public void setGateway(String gateway) {
        this.gateway = gateway;
    }

    /**
     * Returns channel.
     *
     * @return the value
     */
    public String channel() {
        return channel;
    }

    /**
     * Sets channel.
     *
     * @param channel the value
     */
    @JsonProperty("channel")
    public void setChannel(String channel) {
        this.channel = channel;
    }

    /**
     * Returns agent_server.
     *
     * @return the value
     */
    public String agentServer() {
        return agentServer;
    }

    /**
     * Sets agent_server.
     *
     * @param agentServer the value
     */
    @JsonProperty("agent_server")
    public void setAgentServer(String agentServer) {
        this.agentServer = agentServer;
    }

    /**
     * Returns full.
     *
     * @return the value
     */
    public String full() {
        return full;
    }

    /**
     * Sets full.
     *
     * @param full the value
     */
    @JsonProperty("full")
    public void setFull(String full) {
        this.full = full;
    }

    /**
     * Returns harness.
     *
     * @return the value
     */
    public String harness() {
        return harness;
    }

    /**
     * Sets harness.
     *
     * @param harness the value
     */
    @JsonProperty("harness")
    public void setHarness(String harness) {
        this.harness = harness;
    }
}
