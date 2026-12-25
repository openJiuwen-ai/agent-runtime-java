/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.runtime.cron.CronJobMethodDispatcher;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Serves the agent's cron tools from the in-process cron service.
 *
 * <p>The agent talks to the schedule through {@link HarnessCronBackend}; this
 * implementation forwards each action to {@link CronJobMethodDispatcher},
 * the same dispatcher the gateway calls, so tools and UI share validation,
 * storage and scheduling. It mirrors Python {@code cron_runtime.py}'s backend:
 * results are normalized to the schedule/payload/delivery view, {@code status}
 * reports the job count and {@code getRuns} is empty.</p>
 *
 * @since 2026-12-24
 */
public class AgentServerCronToolBackend implements HarnessCronBackend {
    private static final Logger LOG = LoggerFactory.getLogger(AgentServerCronToolBackend.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String DEFAULT_TARGET = "web";

    private static final HarnessCronContext EMPTY_CONTEXT = new HarnessCronContext(DEFAULT_TARGET, "", Map.of(), "");

    private final Supplier<CronJobMethodDispatcher> dispatcher;

    /**
     * Creates the backend.
     *
     * @param dispatcher supplies the cron dispatcher; looked up per call because the dispatcher is built after
     *                   the request handler that registers this backend
     */
    public AgentServerCronToolBackend(Supplier<CronJobMethodDispatcher> dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Override
    public List<Map<String, Object>> listJobs(boolean isIncludeDisabled) throws Exception {
        return listJobs(isIncludeDisabled, EMPTY_CONTEXT);
    }

    @Override
    public List<Map<String, Object>> listJobs(boolean isIncludeDisabled, HarnessCronContext context)
            throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        applyIdentity(params, context);
        Map<String, Object> payload = call("cron.job.list", params, context.sessionId(), userId(context));
        List<Map<String, Object>> jobs = new ArrayList<>();
        if (payload.get("jobs") instanceof List<?> rows) {
            for (Object row : rows) {
                Optional<Map<String, Object>> job = asMap(row);
                if (job.isPresent() && (isIncludeDisabled || !Boolean.FALSE.equals(job.get().get("enabled")))) {
                    jobs.add(toBackendJob(job.get()));
                }
            }
        }
        return jobs;
    }

    @Override
    public Map<String, Object> getJob(String jobId) throws Exception {
        return getJob(jobId, EMPTY_CONTEXT);
    }

    @Override
    public Map<String, Object> getJob(String jobId, HarnessCronContext context) throws Exception {
        try {
            Map<String, Object> body = withId(jobId);
            applyIdentity(body, context);
            Map<String, Object> payload = call("cron.job.get", body, context.sessionId(), userId(context));
            Optional<Map<String, Object>> job = asMap(payload.get("job"));
            Map<String, Object> result = null;
            if (job.isPresent()) {
                result = toBackendJob(job.get());
            }
            return result;
        } catch (BackendFailure failure) {
            if ("NOT_FOUND".equals(failure.code)) {
                return null;
            }
            throw failure;
        }
    }

    @Override
    public Map<String, Object> createJob(Map<String, Object> params, HarnessCronContext context)
            throws Exception {
        Map<String, Object> body = publicParams(params);
        String targets = text(body.get("targets"));
        if (targets.isEmpty()) {
            targets = text(context.channelId());
        }
        if (targets.isEmpty()) {
            targets = DEFAULT_TARGET;
        }
        body.put("targets", targets);
        if (text(body.get("work_mode")).isEmpty()) {
            String metadataMode = text(context.metadata().get("work_mode"));
            body.put("work_mode", metadataMode.isEmpty() ? "work" : metadataMode);
        }
        if (text(body.get("mode")).isEmpty() && !context.mode().isEmpty()) {
            body.put("mode", context.mode());
        }
        if (text(body.get("app_id")).isEmpty() && DEFAULT_TARGET.equalsIgnoreCase(targets)) {
            body.put("app_id", "default");
        }
        applyIdentity(body, context);
        Map<String, Object> payload = call("cron.job.create", body, context.sessionId(),
                userId(context));
        return jobOf(payload);
    }

    @Override
    public Map<String, Object> updateJob(String jobId, Map<String, Object> patch, HarnessCronContext context)
            throws Exception {
        Map<String, Object> body = withId(jobId);
        body.put("patch", publicParams(patch));
        applyIdentity(body, context);
        Map<String, Object> payload = call("cron.job.update", body, context.sessionId(), userId(context));
        return jobOf(payload);
    }

    @Override
    public boolean deleteJob(String jobId) throws Exception {
        return deleteJob(jobId, EMPTY_CONTEXT);
    }

    @Override
    public boolean deleteJob(String jobId, HarnessCronContext context) throws Exception {
        Map<String, Object> body = withId(jobId);
        applyIdentity(body, context);
        Map<String, Object> payload = call("cron.job.delete", body, context.sessionId(), userId(context));
        return Boolean.TRUE.equals(payload.get("deleted"));
    }

    @Override
    public Map<String, Object> toggleJob(String jobId, boolean isEnabled) throws Exception {
        return toggleJob(jobId, isEnabled, EMPTY_CONTEXT);
    }

    @Override
    public Map<String, Object> toggleJob(String jobId, boolean isEnabled, HarnessCronContext context)
            throws Exception {
        Map<String, Object> body = withId(jobId);
        body.put("enabled", isEnabled);
        applyIdentity(body, context);
        Map<String, Object> payload = call("cron.job.toggle", body, context.sessionId(), userId(context));
        return jobOf(payload);
    }

    @Override
    public List<Map<String, Object>> previewJob(String jobId, int count) throws Exception {
        return previewJob(jobId, count, EMPTY_CONTEXT);
    }

    @Override
    public List<Map<String, Object>> previewJob(String jobId, int count, HarnessCronContext context)
            throws Exception {
        Map<String, Object> body = withId(jobId);
        body.put("count", count);
        applyIdentity(body, context);
        Map<String, Object> payload = call("cron.job.preview", body, context.sessionId(), userId(context));
        List<Map<String, Object>> next = new ArrayList<>();
        if (payload.get("next") instanceof List<?> rows) {
            for (Object row : rows) {
                asMap(row).ifPresent(next::add);
            }
        }
        return next;
    }

    @Override
    public String runNow(String jobId) throws Exception {
        return runNow(jobId, EMPTY_CONTEXT);
    }

    @Override
    public String runNow(String jobId, HarnessCronContext context) throws Exception {
        Map<String, Object> body = withId(jobId);
        applyIdentity(body, context);
        Map<String, Object> payload = call("cron.job.run_now", body, context.sessionId(), userId(context));
        return text(payload.get("run_id"));
    }

    @Override
    public Map<String, Object> status() throws Exception {
        return status(EMPTY_CONTEXT);
    }

    @Override
    public Map<String, Object> status(HarnessCronContext context) throws Exception {
        List<Map<String, Object>> jobs = listJobs(true, context);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("running", false);
        status.put("job_count", jobs.size());
        status.put("run_count", 0);
        return status;
    }

    @Override
    public List<Map<String, Object>> getRuns(String jobId, int limit) {
        return List.of();
    }

    @Override
    public Map<String, Object> wake(String text, HarnessCronContext context, String mode) {
        throw new IllegalStateException("cron wake is not supported by the Java AgentServer");
    }

    private Map<String, Object> call(String method, Map<String, Object> params, String sessionId, String userId) {
        CronJobMethodDispatcher target = dispatcher.get();
        if (target == null) {
            throw new BackendFailure("SERVICE_UNAVAILABLE", "cron service is not available");
        }
        Map<String, Object> body = target.handle(method, params, sessionId == null ? "" : sessionId,
                userId == null ? "" : userId);
        if (!Boolean.TRUE.equals(body.get("ok"))) {
            String code = body.get("code") == null ? "INTERNAL_ERROR" : String.valueOf(body.get("code"));
            String message = body.get("error") == null ? "cron request failed" : String.valueOf(body.get("error"));
            throw new BackendFailure(code, message);
        }
        return body.get("payload") instanceof Map<?, ?> payload ? copy(payload) : new LinkedHashMap<>();
    }

    private static Map<String, Object> jobOf(Map<String, Object> payload) {
        Map<String, Object> job = asMap(payload.get("job"))
                .orElseThrow(() -> new IllegalStateException("cron request returned no job"));
        return toBackendJob(job);
    }

    /**
     * Converts a dispatcher payload value to a map: payloads are either plain maps or the DTO records the
     * cron module returns ({@code CronJobView} and friends).
     *
     * @param raw payload value
     * @return converted map, or empty when the value is null
     */
    private static Optional<Map<String, Object>> asMap(Object raw) {
        Optional<Map<String, Object>> result = Optional.empty();
        if (raw instanceof Map<?, ?> map) {
            result = Optional.of(copy(map));
        } else if (raw != null) {
            try {
                result = Optional.of(MAPPER.convertValue(raw, MAP_TYPE));
            } catch (IllegalArgumentException conversion) {
                LOG.warn("cron payload cannot be converted to a map: {}", conversion.getMessage());
                throw new IllegalStateException("cron payload is not an object", conversion);
            }
        } else {
            result = Optional.empty();
        }
        return result;
    }

    private static Map<String, Object> toBackendJob(Map<String, Object> row) {
        Map<String, Object> job = new LinkedHashMap<>(row);
        String targets = text(job.get("targets"));
        if (targets.isEmpty()) {
            targets = DEFAULT_TARGET;
        }
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("kind", "cron");
        schedule.put("expr", text(job.get("cron_expr")).trim());
        String timezone = text(job.get("timezone")).trim();
        schedule.put("tz", timezone.isEmpty() ? "Asia/Shanghai" : timezone);
        job.putIfAbsent("schedule", schedule);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "agentTurn");
        payload.put("message", text(job.get("description")).trim());
        job.putIfAbsent("payload", payload);
        Map<String, Object> delivery = new LinkedHashMap<>();
        delivery.put("mode", "announce");
        delivery.put("channel", targets);
        job.putIfAbsent("delivery", delivery);
        job.putIfAbsent("session_target", "isolated");
        job.putIfAbsent("compat_mode", "legacy");
        job.putIfAbsent("protected", "proactive.tick".equalsIgnoreCase(text(job.get("mode"))));
        return job;
    }

    private static void applyIdentity(Map<String, Object> body, HarnessCronContext context) {
        Map<String, Object> metadata = context.metadata();
        putIfBlank(body, "user_id", metadata.get("user_id"));
        putIfBlank(body, "group_id", metadata.get("group_id"));
        putIfBlank(body, "bot_id", metadata.get("bot_id"));
    }

    private static String userId(HarnessCronContext context) {
        return text(context.metadata().get("user_id"));
    }

    private static void putIfBlank(Map<String, Object> body, String key, Object value) {
        if (text(body.get(key)).isEmpty() && value != null && !text(value).isEmpty()) {
            body.put(key, value);
        }
    }

    private static Map<String, Object> withId(String jobId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", text(jobId).trim());
        return body;
    }

    private static Map<String, Object> publicParams(Map<String, Object> params) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (params == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().startsWith("_")) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    private static Map<String, Object> copy(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** Failure carrying the protocol code of a rejected cron call. */
    private static final class BackendFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;

        BackendFailure(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
