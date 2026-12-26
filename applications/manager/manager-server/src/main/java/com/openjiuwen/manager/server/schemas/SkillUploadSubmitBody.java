/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * Port of manager_server/schemas/skill_upload_schemas.py (SkillUploadSubmitBody).
 *
 * <p>User-side submission of an enterprise per-package Skill upload approval: the descriptor
 * ({@code package_info}) must be forwarded unchanged from what AgentServer produced.
 *
 * <p>Jackson binds the body through the setters, not a creator: a missing {@code group_id} or {@code replace} keeps
 * the Python default, while an explicit JSON {@code null} on those fields is rejected ({@link Nulls#FAIL}, rendered as
 * 422 like pydantic, whose {@code str} / {@code bool} types do not accept {@code None}). A record creator cannot
 * express this because Jackson applies the null policy of creator properties to absent keys as well.
 *
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class SkillUploadSubmitBody {
    @NotNull
    @Size(min = 1, max = 64)
    private String clusterId;

    @NotNull
    @Size(max = 64)
    private String groupId = "";

    @NotNull
    @Size(min = 1, max = 64)
    private String botId;

    @NotNull
    @Size(min = 1, max = 1024)
    private String reason;

    @NotNull
    @Size(min = 1, max = 64)
    private String approverId;

    @NotNull
    private Boolean replace = Boolean.FALSE;

    @NotNull
    private Map<String, Object> packageInfo;

    /**
     * Creates a body holding the Python defaults; Jackson fills it through the setters.
     */
    public SkillUploadSubmitBody() {
        // Fields keep their defaults until a key is present in the body.
    }

    /**
     * Returns the cluster id.
     *
     * @return cluster id
     */
    public String clusterId() {
        return clusterId;
    }

    /**
     * Sets the cluster id.
     *
     * @param clusterId cluster id
     */
    @JsonProperty("cluster_id")
    public void setClusterId(String clusterId) {
        this.clusterId = clusterId;
    }

    /**
     * Returns the group id (default empty string).
     *
     * @return group id
     */
    public String groupId() {
        return groupId;
    }

    /**
     * Sets the group id; an explicit JSON null is rejected like pydantic.
     *
     * @param groupId group id
     */
    @JsonProperty("group_id")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    /**
     * Returns the bot id.
     *
     * @return bot id
     */
    public String botId() {
        return botId;
    }

    /**
     * Sets the bot id.
     *
     * @param botId bot id
     */
    @JsonProperty("bot_id")
    public void setBotId(String botId) {
        this.botId = botId;
    }

    /**
     * Returns the request reason.
     *
     * @return reason
     */
    public String reason() {
        return reason;
    }

    /**
     * Sets the request reason.
     *
     * @param reason reason
     */
    @JsonProperty("reason")
    public void setReason(String reason) {
        this.reason = reason;
    }

    /**
     * Returns the designated approver.
     *
     * @return approver id
     */
    public String approverId() {
        return approverId;
    }

    /**
     * Sets the designated approver.
     *
     * @param approverId approver id
     */
    @JsonProperty("approver_id")
    public void setApproverId(String approverId) {
        this.approverId = approverId;
    }

    /**
     * Returns whether an installed skill of the same name is replaced (default false).
     *
     * @return replace flag
     */
    public Boolean replace() {
        return replace;
    }

    /**
     * Sets the replace flag; an explicit JSON null is rejected like pydantic.
     *
     * @param replace replace flag
     */
    @JsonProperty("replace")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setReplace(Boolean replace) {
        this.replace = replace;
    }

    /**
     * Returns the package descriptor.
     *
     * @return package descriptor
     */
    public Map<String, Object> packageInfo() {
        return packageInfo;
    }

    /**
     * Sets the package descriptor.
     *
     * @param packageInfo package descriptor
     */
    @JsonProperty("package_info")
    public void setPackageInfo(Map<String, Object> packageInfo) {
        this.packageInfo = packageInfo;
    }
}
