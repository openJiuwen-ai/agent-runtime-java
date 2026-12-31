/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Heartbeat API service translated from Python {@code HeartbeatController}.
 *
 * @since 0.1.6
 */
public class HeartbeatJobService {
    private static final Set<String> FORBIDDEN_FIELDS = Set.of(
            "mode", "model", "model_name", "approval", "sandbox", "worktree", "work_mode");
    private static final Set<String> CREATE_FIELDS = Set.of(
            "name", "channel_id", "session_id", "prompt", "schedule", "timezone", "enabled",
            "concurrency_policy", "session_deleted_policy", "max_runs", "source");
    private static final Set<String> UPDATE_FIELDS = Set.of(
            "name", "prompt", "schedule", "timezone", "enabled", "concurrency_policy",
            "session_deleted_policy", "max_runs");

    private final HeartbeatJobStore store;
    private final HeartbeatScheduler scheduler;
    private final HeartbeatProperties properties;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param store heartbeat store
     * @param scheduler heartbeat scheduler
     * @param properties limits and defaults
     * @param clock clock
     */
    public HeartbeatJobService(HeartbeatJobStore store, HeartbeatScheduler scheduler,
            HeartbeatProperties properties, Clock clock) {
        this.store = store;
        this.scheduler = scheduler;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Lists jobs with filtering and active counts.
     *
     * @param params query params
     * @param accessSessionId authenticated session id
     * @param isAllowAllVisible whether all_visible scope is granted
     * @return result map
     */
    public Map<String, Object> listJobs(Map<String, Object> params, String accessSessionId,
            boolean isAllowAllVisible) {
        Map<String, Object> safe = params == null ? Map.of() : params;
        checkForbidden(safe, "list_jobs");
        String sessionId = resolveSessionFilter(safe, accessSessionId, isAllowAllVisible);
        List<HeartbeatJob> jobs = store.listJobs();
        int globalActiveCount = countActive(jobs, null);
        int activeCount = sessionId.isEmpty() ? globalActiveCount : countActive(jobs, sessionId);
        int activeLimit = sessionId.isEmpty()
                ? properties.getMaxActiveJobsGlobal() : properties.getMaxActiveJobsPerSession();
        List<HeartbeatJob> sorted = sortJobs(jobs);
        List<Map<String, Object>> out = filterJobs(sorted, sessionId,
                str(safe.get("channel_id")).trim(), str(safe.get("status")).trim());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobs", out);
        result.put("active_count", activeCount);
        result.put("active_limit", activeLimit);
        result.put("can_create", activeCount < activeLimit
                && globalActiveCount < properties.getMaxActiveJobsGlobal());
        return result;
    }

    private static String resolveSessionFilter(Map<String, Object> safe, String accessSessionId,
            boolean isAllowAllVisible) {
        String sessionId = str(safe.get("session_id")).trim();
        String scope = str(safe.get("scope")).trim();
        if (scope.isEmpty()) {
            scope = "current";
        }
        if (!"current".equals(scope) && !"all_visible".equals(scope)) {
            throw HeartbeatException.badRequest("scope must be current or all_visible");
        }
        if (accessSessionId == null || accessSessionId.isBlank()) {
            return sessionId;
        }
        if (!"all_visible".equals(scope)) {
            return accessSessionId;
        }
        if (!isAllowAllVisible) {
            throw HeartbeatException.forbidden("heartbeat.jobs.all permission required");
        }
        return sessionId;
    }

    private static int countActive(List<HeartbeatJob> jobs, String sessionId) {
        int count = 0;
        for (HeartbeatJob job : jobs) {
            if (sessionId != null && !sessionId.equals(job.getSessionId())) {
                continue;
            }
            if (isActive(job)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isActive(HeartbeatJob job) {
        return job.isEnabled() && (HeartbeatJob.STATUS_SCHEDULED.equals(job.getStatus())
                || HeartbeatJob.STATUS_RUNNING.equals(job.getStatus()));
    }

    private static List<HeartbeatJob> sortJobs(List<HeartbeatJob> jobs) {
        List<HeartbeatJob> sorted = new ArrayList<>(jobs);
        sorted.sort((left, right) -> {
            double lc = left.getCreatedAt() == null ? 0.0 : left.getCreatedAt();
            double rc = right.getCreatedAt() == null ? 0.0 : right.getCreatedAt();
            int compare = Double.compare(lc, rc);
            return compare != 0 ? compare : left.getId().compareTo(right.getId());
        });
        return sorted;
    }

    private static List<Map<String, Object>> filterJobs(List<HeartbeatJob> sorted,
            String sessionId, String channelId, String status) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (HeartbeatJob job : sorted) {
            if (!sessionId.isEmpty() && !sessionId.equals(job.getSessionId())) {
                continue;
            }
            if (!channelId.isEmpty() && !channelId.equals(job.getChannelId())) {
                continue;
            }
            if (!status.isEmpty() && !status.equals(job.getStatus())) {
                continue;
            }
            out.add(job.toMap());
        }
        return out;
    }

    /**
     * Gets one owned job.
     *
     * @param jobId job id
     * @param accessSessionId authenticated session id
     * @return job map or null
     */
    public Map<String, Object> getJob(String jobId, String accessSessionId) {
        HeartbeatJob job = ownedJob(jobId, accessSessionId);
        Map<String, Object> result = null;
        if (job != null) {
            result = job.toMap();
        }
        return result;
    }

    /**
     * Creates a heartbeat job.
     *
     * @param params create params
     * @param identityMetadata optional identity metadata merged into job metadata
     * @return created job map
     */
    public Map<String, Object> createJob(Map<String, Object> params,
            Map<String, Object> identityMetadata) {
        Map<String, Object> safe = params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params);
        checkForbidden(safe, "create_job");
        checkKnownFields(safe, CREATE_FIELDS, "create_job");
        CreateJobInput input = parseCreateJobInput(safe);
        HeartbeatJob job = buildJob(input, identityMetadata);
        validateAndStore(job);
        return job.toMap();
    }

    private CreateJobInput parseCreateJobInput(Map<String, Object> safe) {
        CreateFields fields = parseCreateFields(safe);
        CreateSchedule createSchedule = parseCreateSchedule(safe);
        String source = parseCreateSource(safe);
        Integer maxRuns = parseCreateMaxRuns(safe);
        CreatePolicies policies = parseCreatePolicies(safe);
        boolean isEnabled = parseCreateEnabled(safe);
        double now = scheduler.nowSeconds();
        checkScheduleLimits(createSchedule.schedule());
        checkOnceRunAt(createSchedule.schedule(), now);
        if (isEnabled) {
            checkActiveLimits(fields.sessionId(), null);
        }
        return new CreateJobInput(fields, createSchedule, source, maxRuns, policies, isEnabled, now);
    }

    private static CreateFields parseCreateFields(Map<String, Object> safe) {
        String name = str(safe.get("name")).trim();
        if (name.isEmpty()) {
            throw HeartbeatException.badRequest("name is required");
        }
        if (name.length() > HeartbeatJob.NAME_MAX_LENGTH) {
            throw HeartbeatException.badRequest(
                    "name must be at most " + HeartbeatJob.NAME_MAX_LENGTH + " characters");
        }
        String channelId = str(safe.get("channel_id")).trim();
        if (channelId.isEmpty()) {
            throw HeartbeatException.badRequest("channel_id is required");
        }
        String sessionId = str(safe.get("session_id")).trim();
        if (sessionId.isEmpty()) {
            throw HeartbeatException.badRequest("session_id is required");
        }
        String prompt = str(safe.get("prompt")).trim();
        if (prompt.isEmpty()) {
            throw HeartbeatException.badRequest("prompt is required");
        }
        if (prompt.length() > HeartbeatJob.PROMPT_MAX_LENGTH) {
            throw HeartbeatException.badRequest(
                    "prompt must be at most " + HeartbeatJob.PROMPT_MAX_LENGTH + " characters");
        }
        return new CreateFields(name, channelId, sessionId, prompt);
    }

    private static CreateSchedule parseCreateSchedule(Map<String, Object> safe) {
        String timezone = str(safe.get("timezone")).trim();
        if (timezone.isEmpty()) {
            timezone = HeartbeatSchedule.DEFAULT_TIMEZONE;
        }
        try {
            HeartbeatSchedule.validateTimezone(timezone);
        } catch (IllegalArgumentException exception) {
            throw HeartbeatException.badRequest(exception.getMessage());
        }
        Object scheduleRaw = safe.get("schedule");
        if (!(scheduleRaw instanceof Map<?, ?> scheduleMap)) {
            throw HeartbeatException.badRequest("schedule must be object");
        }
        HeartbeatSchedule schedule;
        try {
            schedule = HeartbeatSchedule.fromMap(toMap(scheduleMap), timezone);
        } catch (IllegalArgumentException exception) {
            throw HeartbeatException.badRequest(exception.getMessage());
        }
        return new CreateSchedule(timezone, schedule);
    }

    private static String parseCreateSource(Map<String, Object> safe) {
        String source = str(safe.get("source")).trim();
        if (source.isEmpty()) {
            source = "web_rpc";
        }
        validateSource(source);
        return source;
    }

    private Integer parseCreateMaxRuns(Map<String, Object> safe) {
        Object maxRunsRaw = safe.containsKey("max_runs")
                ? safe.get("max_runs") : properties.getDefaultMaxRuns();
        try {
            return HeartbeatJob.parseMaxRuns(maxRunsRaw, null);
        } catch (IllegalArgumentException exception) {
            throw HeartbeatException.badRequest(exception.getMessage());
        }
    }

    private CreatePolicies parseCreatePolicies(Map<String, Object> safe) {
        String concurrencyPolicy = str(safe.get("concurrency_policy")).trim();
        if (concurrencyPolicy.isEmpty()) {
            concurrencyPolicy = properties.getDefaultConcurrencyPolicy();
        }
        String sessionDeletedPolicy = str(safe.get("session_deleted_policy")).trim();
        if (sessionDeletedPolicy.isEmpty()) {
            sessionDeletedPolicy = properties.getDefaultSessionDeletedPolicy();
        }
        if (!HeartbeatJob.CONCURRENCY_POLICIES.contains(concurrencyPolicy)) {
            throw HeartbeatException.badRequest(
                    "invalid concurrency_policy '" + concurrencyPolicy + "'");
        }
        if (!HeartbeatJob.SESSION_DELETED_POLICIES.contains(sessionDeletedPolicy)) {
            throw HeartbeatException.badRequest(
                    "invalid session_deleted_policy '" + sessionDeletedPolicy + "'");
        }
        return new CreatePolicies(concurrencyPolicy, sessionDeletedPolicy);
    }

    private static boolean parseCreateEnabled(Map<String, Object> safe) {
        Object enabledRaw = safe.containsKey("enabled") ? safe.get("enabled") : Boolean.TRUE;
        if (enabledRaw instanceof Boolean isEnabled) {
            return isEnabled;
        }
        if (enabledRaw == null) {
            return true;
        }
        throw HeartbeatException.badRequest("enabled must be boolean");
    }

    private static void checkOnceRunAt(HeartbeatSchedule schedule, double now) {
        if (!HeartbeatSchedule.ONCE.equals(schedule.type())) {
            return;
        }
        double runAt = schedule.runAt();
        if (!Double.isFinite(runAt) || runAt > HeartbeatJob.MAX_UNIX_TIMESTAMP_SECONDS) {
            throw HeartbeatException.badRequest(
                    "schedule.run_at must be a finite Unix timestamp in seconds; milliseconds are not accepted");
        }
        if (runAt <= now) {
            throw HeartbeatException.badRequest("schedule.run_at must be in the future");
        }
    }

    private HeartbeatJob buildJob(CreateJobInput input, Map<String, Object> identityMetadata) {
        HeartbeatJob job = new HeartbeatJob();
        job.setId("hb_" + UUID.randomUUID().toString().replace("-", ""));
        job.setName(input.fields().name());
        job.setChannelId(input.fields().channelId());
        job.setSessionId(input.fields().sessionId());
        job.setPrompt(input.fields().prompt());
        job.setSchedule(input.createSchedule().schedule());
        job.setTimezone(input.createSchedule().timezone());
        job.setEnabled(input.isEnabled());
        job.setConcurrencyPolicy(input.policies().concurrencyPolicy());
        job.setSessionDeletedPolicy(input.policies().sessionDeletedPolicy());
        job.setMaxRuns(input.maxRuns());
        job.setCreatedAt(input.now());
        job.setUpdatedAt(input.now());
        job.setMetadata(createMetadata(identityMetadata, input.source()));
        applyInitialRunState(job, input.isEnabled(), input.now());
        return job;
    }

    private static Map<String, Object> createMetadata(Map<String, Object> identityMetadata,
            String source) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (identityMetadata != null) {
            metadata.putAll(identityMetadata);
        }
        metadata.put("source", source);
        return metadata;
    }

    private void applyInitialRunState(HeartbeatJob job, boolean isEnabled, double now) {
        if (isEnabled) {
            Double next = scheduler.computeNextRun(job, now);
            if (next == null) {
                throw HeartbeatException.badRequest(
                        "schedule has no future run; update run_at before enabling");
            }
            job.setStatus(HeartbeatJob.STATUS_SCHEDULED);
            job.setNextRunAt(next);
        } else {
            job.setStatus(HeartbeatJob.STATUS_DISABLED);
            job.setNextRunAt(null);
        }
    }

    private void validateAndStore(HeartbeatJob job) {
        try {
            job.checkInvariants();
        } catch (IllegalArgumentException exception) {
            throw HeartbeatException.badRequest(exception.getMessage());
        }
        synchronized (store) {
            if (store.getJob(job.getId()).isPresent()) {
                throw HeartbeatException.badRequest("job id already exists: " + job.getId());
            }
            store.putJob(job);
        }
    }

    /**
     * Applies a patch to an owned job.
     *
     * @param jobId job id
     * @param patch patch map
     * @param accessSessionId authenticated session id
     * @return updated job map
     */
    public Map<String, Object> updateJob(String jobId, Map<String, Object> patch,
            String accessSessionId) {
        Map<String, Object> safe = patch == null ? Map.of() : new LinkedHashMap<>(patch);
        checkForbidden(safe, "update_job");
        checkKnownFields(safe, UPDATE_FIELDS, "update_job");
        synchronized (store) {
            HeartbeatJob existing = ownedJob(jobId, accessSessionId);
            if (existing == null) {
                throw HeartbeatException.notFound("job not found");
            }
            Boolean isStrictEnabled = parseStrictEnabled(safe);
            validateEnableMaxRuns(safe, existing, isStrictEnabled);
            HeartbeatSchedule newSchedule = parseUpdatedSchedule(safe, existing);
            boolean isTargetEnabled = validateTargetActivation(existing, newSchedule, isStrictEnabled);
            double now = scheduler.nowSeconds();
            HeartbeatJob updated = existing.copy();
            applyPatch(updated, safe, newSchedule);
            boolean isReactivating = isStrictEnabled != null && existing.isTerminal();
            boolean shouldComputeNext = safe.containsKey("schedule")
                    || safe.containsKey("timezone") || isReactivating;
            applyNextRunForUpdate(updated, isTargetEnabled, shouldComputeNext, now);
            applyEnabledToggle(updated, existing, isStrictEnabled, now);
            updated.setUpdatedAt(scheduler.nowSeconds());
            HeartbeatJob validated = validateUpdatedJob(updated);
            store.putJob(validated);
            return validated.toMap();
        }
    }

    private static Boolean parseStrictEnabled(Map<String, Object> safe) {
        Boolean isParsedEnabled = null;
        if (safe.containsKey("enabled")) {
            Object rawEnabled = safe.get("enabled");
            if (!(rawEnabled instanceof Boolean isEnabled)) {
                throw HeartbeatException.badRequest("enabled must be boolean");
            }
            isParsedEnabled = isEnabled;
        }
        return isParsedEnabled;
    }

    private static void validateEnableMaxRuns(Map<String, Object> safe, HeartbeatJob existing,
            Boolean isStrictEnabled) {
        if (!Boolean.TRUE.equals(isStrictEnabled)) {
            return;
        }
        Integer targetMaxRuns = safe.containsKey("max_runs")
                ? HeartbeatJob.parseMaxRuns(safe.get("max_runs"), null) : existing.getMaxRuns();
        if (targetMaxRuns != null && existing.getRunCount() >= targetMaxRuns) {
            throw HeartbeatException.badRequest(
                    "max_runs already reached; increase or clear max_runs before enabling");
        }
    }

    private HeartbeatSchedule parseUpdatedSchedule(Map<String, Object> safe,
            HeartbeatJob existing) {
        HeartbeatSchedule result = null;
        if (safe.containsKey("schedule")) {
            Object raw = safe.get("schedule");
            if (!(raw instanceof Map<?, ?> map)) {
                throw HeartbeatException.badRequest("schedule must be object");
            }
            HeartbeatSchedule newSchedule;
            try {
                newSchedule = HeartbeatSchedule.fromMap(toMap(map), existing.getTimezone());
            } catch (IllegalArgumentException exception) {
                throw HeartbeatException.badRequest(exception.getMessage());
            }
            checkScheduleLimits(newSchedule);
            result = newSchedule;
        }
        return result;
    }

    private boolean validateTargetActivation(HeartbeatJob existing, HeartbeatSchedule newSchedule,
            Boolean isStrictEnabled) {
        boolean isTargetEnabled = isStrictEnabled != null ? isStrictEnabled : existing.isEnabled();
        if (isTargetEnabled && !existing.isEnabled()) {
            HeartbeatSchedule activation = newSchedule != null ? newSchedule : existing.getSchedule();
            checkActiveLimits(existing.getSessionId(), existing.getId());
            checkScheduleLimits(activation);
        }
        return isTargetEnabled;
    }

    private void applyPatch(HeartbeatJob updated, Map<String, Object> safe,
            HeartbeatSchedule newSchedule) {
        if (safe.containsKey("name")) {
            updated.setName(str(safe.get("name")).trim());
        }
        if (safe.containsKey("prompt")) {
            updated.setPrompt(str(safe.get("prompt")).trim());
        }
        if (safe.containsKey("timezone")) {
            applyTimezonePatch(updated, safe);
        }
        if (safe.containsKey("concurrency_policy")) {
            applyConcurrencyPolicyPatch(updated, safe);
        }
        if (safe.containsKey("session_deleted_policy")) {
            applySessionDeletedPolicyPatch(updated, safe);
        }
        if (safe.containsKey("max_runs")) {
            updated.setMaxRuns(HeartbeatJob.parseMaxRuns(safe.get("max_runs"), null));
        }
        if (newSchedule != null) {
            updated.setSchedule(newSchedule);
        }
    }

    private static void applyTimezonePatch(HeartbeatJob updated, Map<String, Object> safe) {
        String timezone = str(safe.get("timezone")).trim();
        if (timezone.isEmpty()) {
            timezone = HeartbeatSchedule.DEFAULT_TIMEZONE;
        }
        try {
            HeartbeatSchedule.validateTimezone(timezone);
        } catch (IllegalArgumentException exception) {
            throw HeartbeatException.badRequest(exception.getMessage());
        }
        updated.setTimezone(timezone);
        if (HeartbeatSchedule.CRON.equals(updated.getSchedule().type())) {
            updated.setSchedule(updated.getSchedule().withTimezone(timezone));
        }
    }

    private static void applyConcurrencyPolicyPatch(HeartbeatJob updated,
            Map<String, Object> safe) {
        String policy = str(safe.get("concurrency_policy")).trim();
        if (!HeartbeatJob.CONCURRENCY_POLICIES.contains(policy)) {
            throw HeartbeatException.badRequest("invalid concurrency_policy '" + policy + "'");
        }
        updated.setConcurrencyPolicy(policy);
    }

    private static void applySessionDeletedPolicyPatch(HeartbeatJob updated,
            Map<String, Object> safe) {
        String policy = str(safe.get("session_deleted_policy")).trim();
        if (!HeartbeatJob.SESSION_DELETED_POLICIES.contains(policy)) {
            throw HeartbeatException.badRequest(
                    "invalid session_deleted_policy '" + policy + "'");
        }
        updated.setSessionDeletedPolicy(policy);
    }

    private void applyNextRunForUpdate(HeartbeatJob updated, boolean isTargetEnabled,
            boolean shouldComputeNext, double now) {
        if (!isTargetEnabled || !shouldComputeNext) {
            return;
        }
        Double next = scheduler.computeNextRun(updated, now);
        if (next == null) {
            throw HeartbeatException.badRequest(
                    "schedule has no future run; update run_at before enabling");
        }
        updated.setNextRunAt(next);
    }

    private void applyEnabledToggle(HeartbeatJob updated, HeartbeatJob existing,
            Boolean isStrictEnabled, double now) {
        if (isStrictEnabled == null) {
            return;
        }
        updated.setEnabled(isStrictEnabled);
        if (!isStrictEnabled) {
            disableIfNotTerminal(updated, existing);
            return;
        }
        if (existing.isTerminal()) {
            reactivateTerminalJob(updated, now);
        }
    }

    private static void disableIfNotTerminal(HeartbeatJob updated, HeartbeatJob existing) {
        if (existing.isTerminal()) {
            return;
        }
        updated.setStatus(HeartbeatJob.STATUS_DISABLED);
        updated.setNextRunAt(null);
    }

    private void reactivateTerminalJob(HeartbeatJob updated, double now) {
        Double next = updated.getNextRunAt();
        if (next == null) {
            next = scheduler.computeNextRun(updated, now);
        }
        if (next == null) {
            throw HeartbeatException.badRequest(
                    "schedule has no future run; update run_at before enabling");
        }
        updated.setStatus(HeartbeatJob.STATUS_SCHEDULED);
        updated.setNextRunAt(next);
    }

    private static HeartbeatJob validateUpdatedJob(HeartbeatJob updated) {
        try {
            HeartbeatJob validated = HeartbeatJob.fromMap(updated.toMap());
            validated.checkInvariants();
            return validated;
        } catch (IllegalArgumentException exception) {
            throw HeartbeatException.badRequest(exception.getMessage());
        }
    }

    /**
     * Deletes a job, cancelling an active run first when needed.
     *
     * @param jobId job id
     * @param accessSessionId authenticated session id
     * @return {@code {"deleted": true}}
     */
    public Map<String, Object> deleteJob(String jobId, String accessSessionId) {
        HeartbeatJob existing = ownedJob(jobId, accessSessionId);
        if (existing == null) {
            throw HeartbeatException.notFound("job not found");
        }
        if (existing.getRunState().getCurrentRunId() != null) {
            Map<String, Object> cancel = scheduler.cancelRun(jobId, true);
            if ("failed".equals(cancel.get("cancel_status"))) {
                throw new HeartbeatException("CONFLICT",
                        "cannot delete heartbeat job while its active run could not be cancelled");
            }
        }
        boolean isDeleted = store.deleteJob(jobId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", isDeleted);
        return result;
    }

    /**
     * Toggles enabled state.
     *
     * @param jobId job id
     * @param isEnabled strict boolean
     * @param accessSessionId authenticated session id
     * @return updated job map
     */
    public Map<String, Object> toggleJob(String jobId, Boolean isEnabled, String accessSessionId) {
        if (isEnabled == null) {
            throw HeartbeatException.badRequest("enabled must be boolean");
        }
        return updateJob(jobId, Map.of("enabled", isEnabled), accessSessionId);
    }

    /**
     * Previews next runs for a job.
     *
     * @param jobId job id
     * @param count requested count
     * @param accessSessionId authenticated session id
     * @return {@code {"next": [...]}}
     */
    public Map<String, Object> previewJob(String jobId, int count, String accessSessionId) {
        HeartbeatJob job = ownedJob(jobId, accessSessionId);
        if (job == null) {
            throw HeartbeatException.notFound("job not found");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("next", scheduler.previewNextRuns(job, count));
        return result;
    }

    /**
     * Runs a job immediately.
     *
     * @param jobId job id
     * @param shouldReschedule whether to reschedule next run
     * @param accessSessionId authenticated session id
     * @return run result
     */
    public Map<String, Object> runNow(String jobId, boolean shouldReschedule,
            String accessSessionId) {
        HeartbeatJob job = ownedJob(jobId, accessSessionId);
        if (job == null) {
            throw HeartbeatException.notFound("job not found");
        }
        return scheduler.triggerRunNow(jobId, shouldReschedule);
    }

    /**
     * Cancels the active run.
     *
     * @param jobId job id
     * @param shouldPauseSchedule whether to pause scheduling
     * @param accessSessionId authenticated session id
     * @return cancel result
     */
    public Map<String, Object> cancelRun(String jobId, boolean shouldPauseSchedule,
            String accessSessionId) {
        HeartbeatJob job = ownedJob(jobId, accessSessionId);
        if (job == null) {
            throw HeartbeatException.notFound("job not found");
        }
        return scheduler.cancelRun(jobId, shouldPauseSchedule);
    }

    /**
     * Returns heartbeat metadata and limits.
     *
     * @return meta map
     */
    public Map<String, Object> getMeta() {
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("min_interval_seconds", properties.getMinIntervalSeconds());
        limits.put("max_active_jobs_per_session", properties.getMaxActiveJobsPerSession());
        limits.put("max_active_jobs_global", properties.getMaxActiveJobsGlobal());
        limits.put("default_max_runs", properties.getDefaultMaxRuns());
        limits.put("default_concurrency_policy", properties.getDefaultConcurrencyPolicy());
        limits.put("default_session_deleted_policy", properties.getDefaultSessionDeletedPolicy());
        limits.put("execution_timeout_seconds", properties.getExecutionTimeoutSeconds());
        limits.put("user_preemption_timeout_seconds", properties.getUserPreemptionTimeoutSeconds());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("limits", limits);
        meta.put("schedule_types", List.of("interval", "cron", "once"));
        meta.put("concurrency_policies", List.of("skip", "queue", "replace"));
        meta.put("session_deleted_policies", List.of("disable", "completed"));
        meta.put("statuses", List.of("scheduled", "running", "completed", "expired", "disabled"));
        meta.put("sources", List.of("agent_tool", "web_rpc", "tui_rpc", "schedule_recovery"));
        meta.put("run_count_semantics", "increments for succeeded and failed attempts only");
        meta.put("deprecated_fields", Map.of());
        return meta;
    }

    private HeartbeatJob ownedJob(String jobId, String accessSessionId) {
        HeartbeatJob job = store.getJob(str(jobId).trim()).orElse(null);
        if (job != null && accessSessionId != null && !accessSessionId.isBlank()
                && !job.getSessionId().equals(accessSessionId.trim())) {
            throw HeartbeatException.forbidden("job belongs to another session");
        }
        return job;
    }

    private void checkScheduleLimits(HeartbeatSchedule schedule) {
        if (HeartbeatSchedule.INTERVAL.equals(schedule.type())) {
            int interval = schedule.intervalSeconds() == null ? 0 : schedule.intervalSeconds();
            if (interval < properties.getMinIntervalSeconds()) {
                throw HeartbeatException.badRequest(
                        "interval_seconds must be at least " + properties.getMinIntervalSeconds());
            }
        }
    }

    private void checkActiveLimits(String sessionId, String excludeJobId) {
        int sessionActive = 0;
        int globalActive = 0;
        for (HeartbeatJob job : store.listJobs()) {
            if (!isActive(job)) {
                continue;
            }
            if (excludeJobId != null && excludeJobId.equals(job.getId())) {
                continue;
            }
            globalActive++;
            if (sessionId.equals(job.getSessionId())) {
                sessionActive++;
            }
        }
        if (sessionActive >= properties.getMaxActiveJobsPerSession()) {
            throw HeartbeatException.badRequest("max_active_jobs_per_session ("
                    + properties.getMaxActiveJobsPerSession() + ") exceeded");
        }
        if (globalActive >= properties.getMaxActiveJobsGlobal()) {
            throw HeartbeatException.badRequest("max_active_jobs_global ("
                    + properties.getMaxActiveJobsGlobal() + ") exceeded");
        }
    }

    private static void checkForbidden(Map<String, Object> params, String where) {
        List<String> bad = new ArrayList<>();
        for (String key : params.keySet()) {
            if (FORBIDDEN_FIELDS.contains(key)) {
                bad.add(key);
            }
        }
        if (!bad.isEmpty()) {
            throw HeartbeatException.badRequest(where + ": forbidden runtime config fields " + bad
                    + "; heartbeat jobs must not change agent mode/model/approval/sandbox/worktree");
        }
    }

    private static void checkKnownFields(Map<String, Object> params, Set<String> allowed,
            String where) {
        List<String> unknown = new ArrayList<>();
        for (String key : params.keySet()) {
            if (!allowed.contains(key)) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            unknown.sort(String::compareTo);
            throw HeartbeatException.badRequest(where + ": unknown fields " + unknown);
        }
    }

    private static void validateSource(String source) {
        if (!HeartbeatJob.SOURCES.contains(source)) {
            throw HeartbeatException.badRequest(
                    "invalid metadata.source '" + source
                    + "'. Valid: agent_tool, web_rpc, tui_rpc, schedule_recovery");
        }
    }

    private static Map<String, Object> toMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Parsed and validated create fields.
     *
     * @param name job name
     * @param channelId target channel id
     * @param sessionId target session id
     * @param prompt follow-up prompt
     */
    private record CreateFields(String name, String channelId, String sessionId, String prompt) {
    }

    /**
     * Parsed schedule and timezone pair.
     *
     * @param timezone validated timezone
     * @param schedule validated schedule
     */
    private record CreateSchedule(String timezone, HeartbeatSchedule schedule) {
    }

    /**
     * Parsed concurrency and session-deleted policies.
     *
     * @param concurrencyPolicy concurrency policy
     * @param sessionDeletedPolicy session deleted policy
     */
    private record CreatePolicies(String concurrencyPolicy, String sessionDeletedPolicy) {
    }

    /**
     * Validated create-job input.
     *
     * @param fields required fields
     * @param createSchedule schedule and timezone
     * @param source metadata source
     * @param maxRuns max runs limit
     * @param policies concurrency policies
     * @param isEnabled initial enabled state
     * @param now creation timestamp
     */
    private record CreateJobInput(CreateFields fields, CreateSchedule createSchedule,
            String source, Integer maxRuns, CreatePolicies policies, boolean isEnabled,
            double now) {
    }
}
