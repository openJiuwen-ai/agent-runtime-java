/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Type of an output event.
 *
 * <p>Key events are retained in the task's event record so that a client can catch up after a
 * disconnect and the operations plane can read them. Transient events are delivered only.
 *
 * @since 0.1.6
 */
public enum EventType {
    /** Incremental text addressed to the user. Transient. */
    MESSAGE,
    /** Progress information. Transient. */
    PROGRESS,
    /** The agent needs the user to answer. Retained. */
    INTERACTION_REQUIRED,
    /** An artifact produced by the task. Retained. */
    ARTIFACT,
    /** Public answer text (String) for this turn. Retained. A goal may remain open. */
    RESULT,
    /** A run started or ended. Retained. */
    RUN_STATE,
    /** An error. Retained. */
    ERROR,
    /** The agent asks the runtime engine to call a remote capability. Retained. */
    REMOTE_CALL,
    /** The state of a goal changed: created, waiting, suspended, resumed or closed. Retained. */
    GOAL_STATE,
    /** The agent could not tell which goal an input belongs to and asks the user. Retained. */
    CLARIFICATION_REQUIRED,
    /** An event defined by the agent, such as a task list or a narration. Transient. */
    CUSTOM;

    /**
     * Whether events of this type are retained in the task's event record.
     *
     * @return {@code true} when the type is a key event
     */
    public boolean isRetained() {
        return this != MESSAGE && this != PROGRESS && this != CUSTOM;
    }
}
