/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.heartbeat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Creates the agent's heartbeat tools for one request from a {@link HarnessHeartbeatBackend}.
 *
 * <p>The tool cards mirror Python's {@code HeartbeatRuntimeBridge.build_tools} in
 * {@code jiuwenswarm/agents/harness/code/rails/heartbeat/tools.py}: same names, same
 * descriptions, same input schemas. The tool functions mirror the Python closures: every
 * call requires a session in the request context, and the optional booleans of preview,
 * run-now and cancel-run fall back to the Python defaults when omitted.</p>
 *
 * <p>{@code max_runs} is the one deliberate difference. Python spells its type as
 * {@code ["integer", "null"]}; {@code SchemaUtils} of agent-core-java casts the type to a
 * String and fails on an array, so the Java card omits the type. The behaviour is the
 * same: omitted means the default, an explicit null means unlimited, and anything that is
 * not a positive integer is rejected by the job service with the Python messages.</p>
 *
 * @since 2026-12-31
 */
public final class HarnessHeartbeatTools {
    /** Name of the job listing tool. */
    public static final String LIST_JOBS = "heartbeat_list_jobs";

    /** Description of the job listing tool, kept identical to the Python tool card. */
    public static final String LIST_JOBS_DESCRIPTION = "List all heartbeat jobs; use active_count, not len(jobs), "
            + "for the active-job count.";

    /** Name of the job lookup tool. */
    public static final String GET_JOB = "heartbeat_get_job";

    /** Description of the job lookup tool, kept identical to the Python tool card. */
    public static final String GET_JOB_DESCRIPTION = "Get a heartbeat job in the current session.";

    /** Name of the job creation tool. */
    public static final String CREATE_JOB = "heartbeat_create_job";

    /** Description of the job creation tool, kept identical to the Python tool card. */
    public static final String CREATE_JOB_DESCRIPTION = "Create a heartbeat follow-up job bound to the current "
            + "conversation/session. The backend performs the authoritative active-job limit check. "
            + "Use it only to return later to continue the existing task with the original "
            + "conversation and runtime configuration. For standalone daily reports, "
            + "periodic notifications, or independent saved-prompt tasks, use "
            + "cron_create_job instead. A finite max_runs is enforced by the scheduler; do "
            + "not add run-count bookkeeping or self-disable instructions solely for that "
            + "limit. For an open-ended task with semantic completion, actually stop the "
            + "schedule with heartbeat_update_job(enabled=false) or "
            + "heartbeat_cancel_run(pause_schedule=true).";

    /** Name of the job update tool. */
    public static final String UPDATE_JOB = "heartbeat_update_job";

    /** Description of the job update tool, kept identical to the Python tool card. */
    public static final String UPDATE_JOB_DESCRIPTION = "Update a heartbeat job in the current session.";

    /** Name of the job deletion tool. */
    public static final String DELETE_JOB = "heartbeat_delete_job";

    /** Description of the job deletion tool, kept identical to the Python tool card. */
    public static final String DELETE_JOB_DESCRIPTION = "Delete a heartbeat job in the current session.";

    /** Name of the job toggle tool. */
    public static final String TOGGLE_JOB = "heartbeat_toggle_job";

    /** Description of the job toggle tool, kept identical to the Python tool card. */
    public static final String TOGGLE_JOB_DESCRIPTION = "Enable or disable a heartbeat job.";

    /** Name of the job preview tool. */
    public static final String PREVIEW_JOB = "heartbeat_preview_job";

    /** Description of the job preview tool, kept identical to the Python tool card. */
    public static final String PREVIEW_JOB_DESCRIPTION = "Preview future heartbeat trigger times.";

    /** Name of the run-now tool. */
    public static final String RUN_NOW = "heartbeat_run_now";

    /** Description of the run-now tool, kept identical to the Python tool card. */
    public static final String RUN_NOW_DESCRIPTION = "Run a heartbeat job now; reschedule=false preserves its "
            + "schedule.";

    /** Name of the cancel-run tool. */
    public static final String CANCEL_RUN = "heartbeat_cancel_run";

    /** Description of the cancel-run tool, kept identical to the Python tool card. */
    public static final String CANCEL_RUN_DESCRIPTION = "Cancel only the current heartbeat run; optionally pause "
            + "future scheduling.";

    /** Value of {@code scope} that lists only the jobs of the current session. */
    static final String SCOPE_CURRENT = "current";

    /** Value of {@code scope} that lists the jobs of every session; rejected on the tool path. */
    static final String SCOPE_ALL_VISIBLE = "all_visible";

    /** Python's {@code DEFAULT_MAX_RUNS}, the fallback when {@code max_runs} is omitted. */
    static final int DEFAULT_MAX_RUNS = 12;

    /** Python's {@code MAX_UNIX_TIMESTAMP_SECONDS}, the largest {@code run_at} the card accepts. */
    static final double MAX_UNIX_TIMESTAMP_SECONDS = 253_402_300_799.0;

    /** Python's default preview count. */
    static final int DEFAULT_PREVIEW_COUNT = 5;

    /** Message Python's {@code _send} raises when the request carries no session. */
    static final String NO_SESSION_MESSAGE = "heartbeat tools require an active session context";

    private HarnessHeartbeatTools() {
    }

    /**
     * Creates the heartbeat tools of one request.
     *
     * @param backend backend reaching the heartbeat job service
     * @param context current request context
     * @return tools to add to the agent's tool list
     * @throws IllegalArgumentException when the backend is null
     */
    public static List<Tool> create(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        Objects.requireNonNull(backend, "backend");
        HarnessHeartbeatContext resolved = context == null
                ? new HarnessHeartbeatContext("web", "", Map.of(), "") : context;
        List<Tool> tools = new ArrayList<>();
        tools.add(listJobsTool(backend, resolved));
        tools.add(getJobTool(backend, resolved));
        tools.add(createJobTool(backend, resolved));
        tools.add(updateJobTool(backend, resolved));
        tools.add(deleteJobTool(backend, resolved));
        tools.add(toggleJobTool(backend, resolved));
        tools.add(previewJobTool(backend, resolved));
        tools.add(runNowTool(backend, resolved));
        tools.add(cancelRunTool(backend, resolved));
        return tools;
    }

    private static Tool listJobsTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("type", "string");
        scope.put("enum", List.of(SCOPE_CURRENT, SCOPE_ALL_VISIBLE));
        scope.put("default", SCOPE_CURRENT);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("scope", scope);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        ToolCard card = new ToolCard(LIST_JOBS, LIST_JOBS, LIST_JOBS_DESCRIPTION, schema);
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) ->
                listJobs(backend, context, inputs));
    }

    private static Map<String, Object> listJobs(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context,
            Map<String, Object> inputs) {
        // Python reads the channel and the session from the turn context and refuses to run without a session.
        requireSession(context);
        Object raw = inputs == null ? null : inputs.get("scope");
        String scope = raw == null ? SCOPE_CURRENT : String.valueOf(raw);
        return backend.listJobs(scope, context);
    }

    private static Map<String, Object> jobIdSchema() {
        return objectSchema(Map.of("job_id", Map.of("type", "string")), List.of("job_id"));
    }

    private static Tool getJobTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        ToolCard card = new ToolCard(GET_JOB, GET_JOB, GET_JOB_DESCRIPTION, jobIdSchema());
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.getJob(requireJobId(inputs), context);
        });
    }

    private static Tool createJobTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        Map<String, Object> prompt = new LinkedHashMap<>();
        prompt.put("type", "string");
        prompt.put("description", "Concise follow-up prompt for the current session. When "
                + "max_runs is finite, do not duplicate its limit or add self-stop bookkeeping. For an open-ended "
                + "task with semantic completion, require the future run to stop the schedule.");
        Map<String, Object> maxRuns = new LinkedHashMap<>();
        maxRuns.put("minimum", 1);
        maxRuns.put("default", DEFAULT_MAX_RUNS);
        maxRuns.put("description", "Maximum completed runs. Use null for unlimited runs; "
                + "omit it to use the default (" + DEFAULT_MAX_RUNS + ").");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", Map.of("type", "string"));
        properties.put("prompt", prompt);
        properties.put("schedule", scheduleSchema());
        properties.put("max_runs", maxRuns);
        properties.put("concurrency_policy", Map.of("type", "string", "enum", List.of("skip", "queue", "replace")));
        properties.put("enabled", Map.of("type", "boolean", "default", true));
        Map<String, Object> schema = objectSchema(properties, List.of("name", "prompt", "schedule"));
        ToolCard card = new ToolCard(CREATE_JOB, CREATE_JOB, CREATE_JOB_DESCRIPTION, schema);
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.createJob(withoutOmittedOptionalValues(inputs), context);
        });
    }

    private static Tool updateJobTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("job_id", Map.of("type", "string"));
        properties.put("patch", Map.of("type", "object"));
        Map<String, Object> schema = objectSchema(properties, List.of("job_id", "patch"));
        ToolCard card = new ToolCard(UPDATE_JOB, UPDATE_JOB, UPDATE_JOB_DESCRIPTION, schema);
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            // Copy the patch so the backend cannot mutate the inputs.
            Map<String, Object> patch = requirePatch(inputs);
            return backend.updateJob(requireJobId(inputs), patch, context);
        });
    }

    private static Tool deleteJobTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        ToolCard card = new ToolCard(DELETE_JOB, DELETE_JOB, DELETE_JOB_DESCRIPTION, jobIdSchema());
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.deleteJob(requireJobId(inputs), context);
        });
    }

    private static Tool toggleJobTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("job_id", Map.of("type", "string"));
        properties.put("enabled", Map.of("type", "boolean"));
        ToolCard card = new ToolCard(TOGGLE_JOB, TOGGLE_JOB, TOGGLE_JOB_DESCRIPTION,
                objectSchema(properties, List.of("job_id", "enabled")));
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.toggleJob(requireJobId(inputs), requireEnabled(inputs), context);
        });
    }

    private static Tool previewJobTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("job_id", Map.of("type", "string"));
        properties.put("count", Map.of("type", "integer", "default", DEFAULT_PREVIEW_COUNT));
        ToolCard card = new ToolCard(PREVIEW_JOB, PREVIEW_JOB, PREVIEW_JOB_DESCRIPTION,
                objectSchema(properties, List.of("job_id")));
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.previewJob(requireJobId(inputs), countOr(inputs), context);
        });
    }

    private static Tool runNowTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        ToolCard card = new ToolCard(RUN_NOW, RUN_NOW, RUN_NOW_DESCRIPTION, booleanOptionSchema("reschedule"));
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.runNow(requireJobId(inputs), boolOr(inputs, "reschedule", false), context);
        });
    }

    private static Tool cancelRunTool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context) {
        ToolCard card = new ToolCard(CANCEL_RUN, CANCEL_RUN, CANCEL_RUN_DESCRIPTION,
                booleanOptionSchema("pause_schedule"));
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            requireSession(context);
            return backend.cancelRun(requireJobId(inputs), boolOr(inputs, "pause_schedule", false), context);
        });
    }

    private static Map<String, Object> booleanOptionSchema(String option) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("job_id", Map.of("type", "string"));
        properties.put(option, Map.of("type", "boolean", "default", false));
        return objectSchema(properties, List.of("job_id"));
    }

    private static int countOr(Map<String, Object> inputs) {
        Object raw = inputs == null ? null : inputs.get("count");
        return raw instanceof Number number ? number.intValue() : DEFAULT_PREVIEW_COUNT;
    }

    private static Map<String, Object> withoutOmittedOptionalValues(Map<String, Object> inputs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (inputs == null) {
            return payload;
        }
        for (Map.Entry<String, Object> entry : inputs.entrySet()) {
            boolean hasValue = entry.getValue() != null;
            // Python keeps max_runs even when it is None: an explicit null means unlimited runs.
            if (hasValue || "max_runs".equals(entry.getKey())) {
                payload.put(entry.getKey(), entry.getValue());
            }
        }
        return payload;
    }

    private static Map<String, Object> scheduleSchema() {
        Map<String, Object> cronExpr = new LinkedHashMap<>();
        cronExpr.put("type", "string");
        cronExpr.put("description", "5-field crontab (minute hour day month weekday) or the same 7-field format used "
                + "by Cron tasks (second minute hour day month weekday year).");
        Map<String, Object> runAt = new LinkedHashMap<>();
        runAt.put("type", "number");
        runAt.put("maximum", MAX_UNIX_TIMESTAMP_SECONDS);
        runAt.put("description", "Execution time for a once schedule as a Unix timestamp in seconds. Milliseconds are "
                + "not accepted.");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("type", Map.of("type", "string", "enum", List.of("interval", "cron", "once")));
        properties.put("interval_seconds", Map.of("type", "integer"));
        properties.put("cron_expr", cronExpr);
        properties.put("timezone", Map.of("type", "string"));
        properties.put("run_at", runAt);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("type"));
        return schema;
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", new LinkedHashMap<>(properties));
        if (required != null && !required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    private static void requireSession(HarnessHeartbeatContext context) {
        String sessionId = context.sessionId();
        if (sessionId.isEmpty()) {
            throw new IllegalArgumentException(NO_SESSION_MESSAGE);
        }
    }

    private static String requireJobId(Map<String, Object> inputs) {
        Object raw = inputs == null ? null : inputs.get("job_id");
        String jobId = raw == null ? "" : String.valueOf(raw).trim();
        if (jobId.isEmpty()) {
            throw new IllegalArgumentException("job_id is required");
        }
        return jobId;
    }

    private static Map<String, Object> requirePatch(Map<String, Object> inputs) {
        Object raw = inputs == null ? null : inputs.get("patch");
        if (!(raw instanceof Map<?, ?> rawPatch)) {
            throw new IllegalArgumentException("patch is required");
        }
        Map<String, Object> patch = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawPatch.entrySet()) {
            patch.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return patch;
    }

    private static boolean requireEnabled(Map<String, Object> inputs) {
        Object raw = inputs == null ? null : inputs.get("enabled");
        if (!(raw instanceof Boolean isEnabled)) {
            throw new IllegalArgumentException("enabled must be boolean");
        }
        return isEnabled;
    }

    private static boolean boolOr(Map<String, Object> inputs, String key, boolean isDefaultTrue) {
        Object raw = inputs == null ? null : inputs.get(key);
        return raw == null ? isDefaultTrue : Boolean.TRUE.equals(raw);
    }
}
