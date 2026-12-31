/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One rebuild of one skill.
 *
 * @param id identifier the client asks for
 * @param name name of the skill in the request
 * @param directory directory of the skill
 * @param status {@link #RUNNING}, {@link #DONE} or {@link #FAILED}
 * @param code business code of a failure, else empty
 * @param detail text of a failure for the user, else empty
 * @param heartbeat last sign of life of the process that runs it, empty when there was none
 * @since 2026-12-28
 */
record RebuildJob(String id, String name, Path directory, String status, String code, String detail,
        String heartbeat) {
    /** Status of a job some process works on. */
    static final String RUNNING = "running";

    /** Status of a job whose result is installed. */
    static final String DONE = "done";

    /** Status of a job that left the skill as it was. */
    static final String FAILED = "failed";

    /** Business code of every failure without a code of its own. */
    static final String CODE_FAILED = "SKILL_REBUILD_FAILED";

    private static final String SUCCESS = "success";
    private static final String STATUS = "status";
    private static final String REBUILD_ID = "rebuild_id";
    private static final String PENDING = "pending";
    private static final String CODE = "code";
    private static final String DETAIL = "detail";

    /** The form of Python's {@code datetime.isoformat()}, which that kernel also reads. */
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx")
            .withZone(ZoneOffset.UTC);

    /**
     * Creates the failure of a rebuild.
     *
     * @param message text for the user
     * @return the failure
     */
    static SkillPackageException failure(String message) {
        return new SkillPackageException(CODE_FAILED, message, null, null);
    }

    /**
     * Writes a time as both kernels store it.
     *
     * @param time the time
     * @return its text
     */
    static String timestamp(Instant time) {
        return ISO.format(time);
    }

    static RebuildJob fromJson(Path directory, JsonNode json) {
        return new RebuildJob(json.path(REBUILD_ID).asText(""), json.path("name").asText(""), directory,
                json.path(STATUS).asText(FAILED), json.path(CODE).asText(""), json.path(DETAIL).asText(""),
                json.path("heartbeat_at").asText(""));
    }

    Map<String, Object> toJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put(REBUILD_ID, id);
        json.put(STATUS, status);
        json.put("name", name);
        json.put(CODE, code);
        json.put(DETAIL, detail);
        if (!isRunning()) {
            json.put(SUCCESS, DONE.equals(status));
        }
        json.put("heartbeat_at", heartbeat);
        json.put("skill_dir", directory.toString());
        return json;
    }

    boolean isRunning() {
        return RUNNING.equals(status);
    }

    RebuildJob alive(String now) {
        return new RebuildJob(id, name, directory, status, code, detail, now);
    }

    RebuildJob done() {
        return new RebuildJob(id, name, directory, DONE, "", "", heartbeat);
    }

    RebuildJob failed(String failureCode, String failureDetail) {
        return new RebuildJob(id, name, directory, FAILED, failureCode, failureDetail, heartbeat);
    }

    /**
     * Describes the job to the client that asked for the rebuild, also when the job was running before.
     *
     * @return the answer of {@code skills.rebuild}
     */
    Map<String, Object> accepted() {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put(SUCCESS, true);
        answer.put(PENDING, true);
        answer.put(REBUILD_ID, id);
        answer.put("name", name);
        answer.put(STATUS, RUNNING);
        return answer;
    }

    /**
     * Describes the present state of the job, with the reason when it failed.
     *
     * @return the answer of {@code skills.rebuild_status}
     */
    Map<String, Object> describe() {
        boolean isDone = DONE.equals(status);
        boolean isFailed = !isDone && !isRunning();
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put(SUCCESS, !isFailed);
        answer.put(STATUS, isFailed ? FAILED : status);
        answer.put(PENDING, isRunning());
        answer.put(REBUILD_ID, id);
        if (isDone) {
            answer.put("result", Map.of(SUCCESS, true));
        }
        if (isFailed) {
            answer.put(CODE, code.isEmpty() ? CODE_FAILED : code);
            answer.put(DETAIL, detail.isEmpty() ? "技能重建失败。" : detail);
        }
        return answer;
    }

    /**
     * Builds the answer for a job nobody knows.
     *
     * @param id requested identifier, empty when the request has none
     * @return the answer
     */
    static Map<String, Object> unknown(String id) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put(SUCCESS, false);
        answer.put(STATUS, FAILED);
        answer.put(CODE, CODE_FAILED);
        if (id.isEmpty()) {
            answer.put(DETAIL, "缺少参数: rebuild_id");
        } else {
            answer.put(DETAIL, "重建任务不存在或已过期。");
            answer.put(REBUILD_ID, id);
        }
        return answer;
    }
}
