/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;

import java.util.Locale;

/** Reads task snapshots from Redis and callbacks across the SDK 1.0 to 1.5 transition. */
final class A2aTaskJson {
    private A2aTaskJson() {
    }

    static Task read(JsonElement value) {
        if (!(value instanceof JsonObject task) || !(task.get("status") instanceof JsonObject status)
                || !(status.get("state") instanceof JsonPrimitive state) || !state.isString()) {
            throw new JsonParseException("Expected an A2A task with a status.state string");
        }
        // Normalize before the SDK constructs TaskStatus, which rejects a null enum.
        String raw = state.getAsString();
        String normalized = normalizeState(raw);
        if (!raw.equals(normalized)) {
            // Callback deduplication hashes the original payload.
            task = task.deepCopy();
            task.getAsJsonObject("status").addProperty("state", normalized);
        }
        return JsonUtil.OBJECT_MAPPER.fromJson(task, Task.class);
    }

    private static String normalizeState(String value) {
        if ("UNRECOGNIZED".equals(value)) {
            return TaskState.TASK_STATE_UNSPECIFIED.name();
        }
        String name = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return TaskState.valueOf(name.startsWith("TASK_STATE_") ? name : "TASK_STATE_" + name).name();
        } catch (IllegalArgumentException e) {
            throw new JsonParseException("Invalid A2A task state", e);
        }
    }
}
