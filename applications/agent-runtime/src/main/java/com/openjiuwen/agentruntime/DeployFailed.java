/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (DeployFailed).
 *
 * <p>RM facade exception: deploy failed (in-process; SM maps it to NO_POD_AVAILABLE).
 *
 * <p>Pod clients attach {@code pod_id}/{@code namespace} when the pod was created but never became Ready (Python
 * sets these attributes dynamically: {@code exc.pod_id, exc.namespace = ...}); the RM orchestrator reads them
 * ({@code getattr(exc, "pod_id", "")}) to delete the orphan pod. Both default to {@code ""}.
 *
 * @since 2026-12-18
 */
public class DeployFailed extends AgentRuntimeError {
    private static final long serialVersionUID = 1L;

    private volatile String podId = "";

    private volatile String namespace = "";

    /**
     * Creates the error without a retry interval.
     *
     * @param message error message
     */
    public DeployFailed(String message) {
        this(message, null, null);
    }

    /**
     * Creates the error.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public DeployFailed(String message, Integer retryAfter) {
        this(message, retryAfter, null);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    public DeployFailed(String message, Integer retryAfter, Throwable cause) {
        super(message, ErrorCode.DEPLOY_FAILED, retryAfter, cause);
    }

    /**
     * Pod id of the created-but-not-ready pod (Python attribute {@code pod_id}).
     *
     * @return the pod id, {@code ""} when not attached
     */
    public String podId() {
        return podId;
    }

    /**
     * Attaches the pod id.
     *
     * @param podId pod id, {@code null} is stored as {@code ""}
     */
    public void setPodId(String podId) {
        this.podId = podId == null ? "" : podId;
    }

    /**
     * Namespace of the created-but-not-ready pod (Python attribute {@code namespace}).
     *
     * @return the namespace, {@code ""} when not attached
     */
    public String namespace() {
        return namespace;
    }

    /**
     * Attaches the namespace.
     *
     * @param namespace namespace, {@code null} is stored as {@code ""}
     */
    public void setNamespace(String namespace) {
        this.namespace = namespace == null ? "" : namespace;
    }
}
