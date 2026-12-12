/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One step of a plan.
 *
 * <p>The structure follows the todo of the existing staged plan. Fields that only the agent
 * understands go into {@code details}.
 *
 * @param todoId identifier of the todo, unique within its plan version
 * @param capability capability the todo uses
 * @param status status of the todo; the agent chooses the values, following the existing staged
 *     plan
 * @param result result of the todo; {@code null} while there is none
 * @param checkpoint opaque content the agent needs to resume an interrupted execution, for
 *     example the state of a child agent that runs a skill. {@code null} once the todo ended
 * @param details further fields the agent keeps with the todo
 * @since 0.1.6
 */
public record GoalTodo(String todoId, String capability, String status, Object result, Object checkpoint,
        Map<String, Object> details) {

    public GoalTodo {
        if (todoId == null || todoId.isBlank()) {
            throw new IllegalArgumentException("todoId is required");
        }
        if (status == null || status.isBlank()) {
            throw new IllegalArgumentException("todo status is required");
        }
        details = details == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(details));
    }

    /**
     * Whether the todo still carries a checkpoint.
     *
     * @return {@code true} when a checkpoint is present
     */
    public boolean hasCheckpoint() {
        return checkpoint != null;
    }

    @Override
    public String toString() {
        return "GoalTodo[todoId=" + todoId + ", capability=" + capability + ", status=" + status + ", hasCheckpoint="
                + hasCheckpoint() + "]";
    }
}
