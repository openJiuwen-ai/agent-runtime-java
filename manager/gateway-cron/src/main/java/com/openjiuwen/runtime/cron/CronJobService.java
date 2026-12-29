/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.openjiuwen.runtime.scheduler.cron.CronExpressionException;
import com.openjiuwen.runtime.scheduler.cron.StandardCronExpression;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Business service for enterprise {@code cron.job.*}; mirrors Python
 * {@code CronController} validation, ownership, normalization and response
 * semantics.
 *
 * @since 0.1.5
 */
public class CronJobService {
    /** Maximum job name length. */
    public static final int NAME_MAX_LENGTH = 64;

    /** Maximum description length. */
    public static final int DESCRIPTION_MAX_LENGTH = 500;

    /** Default execution timeout seconds. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 3600;

    /** Minimum execution timeout seconds. */
    public static final int MIN_TIMEOUT_SECONDS = 60;

    /** Maximum execution timeout seconds. */
    public static final int MAX_TIMEOUT_SECONDS = 259200;

    /** Default timezone. */
    public static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    /** Default execution mode. */
    public static final String DEFAULT_MODE = "agent";

    /** Default delivery target. */
    public static final String DEFAULT_TARGET = "web";

    /** Reserved id for the internal proactive tick job. */
    public static final String RESERVED_PROACTIVE_ID = "proactive-tick-auto";

    /** Default work project id. */
    public static final String DEFAULT_PROJECT_ID_WORK = "default";

    /** Default code project id. */
    public static final String DEFAULT_PROJECT_ID_CODE = "default_code";

    private static final Set<String> SUPPORTED_MODES = Set.of(
            "agent", "plan", "team", "agent.plan", "agent.fast", "team.plan", "team.plan.normal",
            "team.plan.code", "code.team", "code", "code.normal", "code.plan", "team.code",
            "proactive.tick", "agent.work.normal", "agent.work.plan", "agent.code.normal",
            "agent.code.plan", "team.work.normal", "team.work.plan", "team.code.normal",
            "team.code.plan");
    private static final Map<String, String> MODE_ALIASES = Map.of(
            "plan", "agent",
            "agent.fast", "agent",
            "team.plan", "team.plan.normal");
    private static final Map<String, String> MODE_DEPRECATIONS = Map.ofEntries(
            Map.entry("agent", "agent.work.normal"),
            Map.entry("agent.plan", "agent.work.plan"),
            Map.entry("agent.fast", "agent.work.normal"),
            Map.entry("code", "agent.code.normal"),
            Map.entry("code.normal", "agent.code.normal"),
            Map.entry("code.plan", "agent.code.plan"),
            Map.entry("code.team", "team.code.normal"),
            Map.entry("team.code", "team.code.normal"),
            Map.entry("team", "team.work.normal"),
            Map.entry("team.plan.normal", "team.work.plan"),
            Map.entry("team.plan.code", "team.code.plan"));
    private static final Set<String> SUPPORTED_TARGETS = Set.of(
            "web", "tui", "feishu", "whatsapp", "wecom", "xiaoyi", "wechat", "dingtalk");
    private static final Set<String> ALLOWED_PATCH_FIELDS = Set.of(
            "name", "description", "cron_expr", "timezone", "enabled", "expired", "wake_offset_seconds",
            "targets", "mode", "model_name", "model_selection", "mcp", "session_id", "chat_type",
            "project_id", "project_dir", "work_mode", "delete_after_run", "timeout_seconds",
            "app_id", "credential_ref");
    private static final Set<String> STICKY_IDENTITY_FIELDS = Set.of(
            "group_id", "bot_id", "user_id", "job_id", "created_at", "service_id", "agent_id");
    private static final Set<String> PROACTIVE_PATCH_FIELDS = Set.of("cron_expr", "timezone");
    private static final List<String> DESCRIPTION_TIME_KEYWORDS = List.of(
            "每天", "每周", "每月", "上午", "下午", "早上", "晚上", "凌晨");
    private static final String TARGET_INVALID_MESSAGE =
            "targets must be one of tui/web/feishu/dingtalk/whatsapp/wecom/wechat or feishu_enterprise:<app_id>";
    private static final String PROJECT_BLOCKED_MESSAGE = "OPERATION_IN_PROGRESS: project execution is blocked";
    private static final DateTimeFormatter OFFSET_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final CronJobRepository repository;

    /**
     * Kept for constructor compatibility. Python enforces no active-job quota
     * in its controller: the enterprise WebUI reads {@code cron_policy} and
     * applies the quota itself, so this service does not reject a job.
     */
    private final CronPolicyService policyService;
    private final CronScheduler scheduler;
    private final Clock clock;
    private final CronModelResolver modelResolver;
    private final CronProjectGate projectGate;
    private final boolean isEnterprise;

    /**
     * Creates the cron job service with default pass-through resolvers.
     *
     * @param repository cron job repository
     * @param policyService per-user policy service
     * @param scheduler scheduler used by run_now and active session lookup
     * @param clock clock used for validation and timestamps
     */
    public CronJobService(CronJobRepository repository, CronPolicyService policyService, CronScheduler scheduler,
            Clock clock) {
        this(repository, policyService, scheduler, clock, new PassThroughCronModelResolver(),
                new AllowAllCronProjectGate());
    }

    /**
     * Creates the cron job service for one edition.
     *
     * @param repository cron job repository
     * @param policyService per-user policy service
     * @param scheduler scheduler used by run_now and active session lookup
     * @param clock clock used for validation and timestamps
     * @param modelResolver model validation/resolution adapter
     * @param projectGate project execution gate adapter
     * @param isEnterprise true for the enterprise rules, false for the personal edition
     */
    public CronJobService(CronJobRepository repository, CronPolicyService policyService, CronScheduler scheduler,
            Clock clock, CronModelResolver modelResolver, CronProjectGate projectGate, boolean isEnterprise) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.policyService = Objects.requireNonNull(policyService, "policyService");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.modelResolver = Objects.requireNonNull(modelResolver, "modelResolver");
        this.projectGate = Objects.requireNonNull(projectGate, "projectGate");
        this.isEnterprise = isEnterprise;
    }

    /**
     * Creates the cron job service.
     *
     * @param repository cron job repository
     * @param policyService per-user policy service
     * @param scheduler scheduler used by run_now and active session lookup
     * @param clock clock used for validation and timestamps
     * @param modelResolver model validation/resolution adapter
     * @param projectGate project execution gate adapter
     */
    public CronJobService(CronJobRepository repository, CronPolicyService policyService, CronScheduler scheduler,
            Clock clock, CronModelResolver modelResolver, CronProjectGate projectGate) {
        this(repository, policyService, scheduler, clock, modelResolver, projectGate, true);
    }

    /**
     * Lists jobs for a tenant, optionally filtered by project (empty string
     * means default project; null means all projects).
     *
     * @param identity tenant identity
     * @param projectId optional project filter
     * @return job views
     */
    public List<CronJobView> list(CronTenantIdentity identity, String projectId) {
        return list(identity, projectId, List.of());
    }

    /**
     * Lists jobs for a tenant. In the personal edition a non-empty
     * {@code personalAppIds} also covers jobs created from one of the user's
     * personal IM applications, the way Python {@code _matches_list_filter}
     * does; the enterprise edition ignores the argument.
     *
     * @param identity tenant identity
     * @param projectId optional project filter
     * @param personalAppIds personal IM application ids, empty when unknown
     * @return job views
     */
    public List<CronJobView> list(CronTenantIdentity identity, String projectId,
            Collection<String> personalAppIds) {
        List<CronJob> jobs;
        if (!isEnterprise && personalAppIds != null && !personalAppIds.isEmpty()) {
            jobs = new ArrayList<>();
            for (CronJob job : repository.listAll()) {
                if (matchesPersonalAppFilter(job, identity, personalAppIds)) {
                    jobs.add(job);
                }
            }
        } else {
            jobs = repository.listByTenant(identity);
        }
        List<CronJobView> result = new ArrayList<>(jobs.size());
        for (CronJob job : jobs) {
            if (projectId != null
                    && !normalizeProjectFilter(projectId).equals(normalizeProjectFilter(job.projectId()))) {
                continue;
            }
            if (!projectGate.isAllowed(job.projectId(), identity)) {
                continue;
            }
            result.add(CronJobView.from(job, scheduler.activeSessionId(job.getId())));
        }
        return result;
    }

    private static boolean matchesPersonalAppFilter(CronJob job, CronTenantIdentity identity,
            Collection<String> personalAppIds) {
        String user = identity.userId();
        if ((user.isEmpty() || user.equals(nullToEmpty(job.getUserId())))) {
            String botId = nullToEmpty(job.getBotId());
            String sourceId = botId.isEmpty() ? nullToEmpty(job.dataString(CronJob.DATA_APP_ID)) : botId;
            if (!sourceId.isEmpty() && personalAppIds.contains(sourceId)) {
                return true;
            }
        }
        return identity.owns(job);
    }

    /**
     * Returns job metadata for the UI drawer matching Python {@code cron_job_metadata}.
     *
     * @return meta payload
     */
    public Map<String, Object> meta() {
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> modes = new ArrayList<>(SUPPORTED_MODES);
        modes.sort(String::compareTo);
        result.put("modes", modes);
        result.put("default_mode", DEFAULT_MODE);
        result.put("default_timeout_seconds", DEFAULT_TIMEOUT_SECONDS);
        result.put("default_team_timeout_seconds", DEFAULT_TIMEOUT_SECONDS);
        result.put("max_timeout_seconds", MAX_TIMEOUT_SECONDS);
        if (isEnterprise) {
            // Python resolves the advisory limit from cron_policy for the enterprise Web CronPanel;
            // the personal edition omits the key (no limit).
            result.put("max_jobs_per_user", policyService.currentMaxJobsPerUser());
        }
        return result;
    }

    /**
     * Releases a permission hold after the Gateway confirms an approval resume
     * completed, mirroring Python {@code mark_permission_resume_succeeded}.
     *
     * @param sessionId execution session id
     */
    public void markPermissionResumed(String sessionId) {
        scheduler.markPermissionResumed(sessionId);
    }

    /**
     * Gets one owned job.
     *
     * @param identity tenant identity
     * @param jobId job id
     * @return job view
     */
    public CronJobView get(CronTenantIdentity identity, String jobId) {
        return CronJobView.from(findOwned(identity, jobId), scheduler.activeSessionId(jobId));
    }

    /**
     * Creates a job.
     *
     * @param identity tenant identity
     * @param request create request
     * @return created or idempotently existing job view
     */
    public CronJobView create(CronTenantIdentity identity, CronJobCreateRequest request) {
        if (request == null) {
            throw CronApiException.badRequest("request body is required");
        }
        CreateValues values = normalizeCreate(identity, request);
        CronJob job = buildCreateJob(identity, request, values);
        saveCreated(identity, job);
        boolean isOmittedMode = request.mode() == null || request.mode().isBlank();
        return isOmittedMode ? CronJobView.from(job, null, DEFAULT_MODE) : CronJobView.from(job, null);
    }

    private CreateValues normalizeCreate(CronTenantIdentity identity, CronJobCreateRequest request) {
        // Python normalizes the cron field count before validating the other fields.
        CreateValues values = new CreateValues();
        StandardCronExpression expression = parseCron(request.cronExpr());
        values.name = requireName(request.name());
        values.timezone = normalizeTimezone(request.timezone());
        values.now = clock.instant();
        ZoneId zone = ZoneId.of(values.timezone);
        values.nextRunAt = requireNextRun(expression, values.now, zone);
        values.normalizedCronExpr = expression.normalized();
        values.mode = normalizeMode(request.mode());
        if ("proactive.tick".equals(values.mode)) {
            throw CronApiException.badRequest(
                    "proactive.tick 是系统内部模式，由设置→主动推荐开关自动维护，不能手动创建");
        }
        String requestedId = request.id() == null ? "" : request.id().trim();
        if (RESERVED_PROACTIVE_ID.equals(requestedId)) {
            throw CronApiException.badRequest(
                    RESERVED_PROACTIVE_ID + " 是系统内置主动推荐任务的保留 id，不能手动创建");
        }
        values.targets = normalizeTargets(request.targets());
        values.description = normalizeDescription(requireDescription(request.description()), values.name);
        values.modeName = resolveModelName(request.modelName(), identity);
        values.timeoutSeconds = normalizeTimeout(request.timeoutSeconds());
        values.workMode = normalizeWorkModeOrDefault(request.workMode(), values.targets);
        values.projectId = resolveProjectId(request.projectId(), values.workMode);
        requireProjectAllowed(values.projectId, identity);
        int rawOffset = request.wakeOffsetSeconds() == null ? 0 : request.wakeOffsetSeconds();
        values.wakeOffsetSeconds = clampWakeOffset(Math.max(0, rawOffset), values.now, values.nextRunAt);
        values.isEnabled = request.isEnabled() == null || request.isEnabled();
        values.jobId = requestedId.isEmpty() ? UUID.randomUUID().toString().replace("-", "") : requestedId;
        values.sessionId = routingSessionId(values.targets, request.sessionId());
        return values;
    }

    private CronJob buildCreateJob(CronTenantIdentity identity, CronJobCreateRequest request,
            CreateValues values) {
        CronJob.Builder builder = CronJob.builder()
                .id(values.jobId)
                .groupId(identity.groupId())
                .botId(identity.botId())
                .userId(identity.userId())
                .name(values.name)
                .description(values.description)
                .cronExpr(values.normalizedCronExpr)
                .timezone(values.timezone)
                .wakeOffsetSeconds(values.wakeOffsetSeconds)
                .enabled(values.isEnabled)
                .expired(false)
                .deleteAfterRun(Boolean.TRUE.equals(request.isDeleteAfterRun()))
                .mode(values.mode)
                .targets(values.targets)
                .sessionId(values.sessionId)
                .chatType(blankToNull(request.chatType()))
                .nextRunAt(values.nextRunAt)
                .createdAt(values.now)
                .updatedAt(values.now)
                .putData(CronJob.DATA_PROJECT_ID, values.projectId)
                .putData(CronJob.DATA_WORK_MODE, values.workMode)
                .putData(CronJob.DATA_MODEL_NAME, values.modeName)
                .putData(CronJob.DATA_MODEL_SELECTION,
                        isEnterprise ? null : personalModelSelection(request.modelSelection()))
                .putData(CronJob.DATA_MCP, normalizeMcp(request.mcp()))
                .putData(CronJob.DATA_APP_ID, blankToNull(request.appId()))
                .putData(CronJob.DATA_TIMEOUT_SECONDS, values.timeoutSeconds);
        return builder.build();
    }

    private void saveCreated(CronTenantIdentity identity, CronJob job) {
        if (repository.insert(job)) {
            return;
        }
        CronJob existing = repository.findById(job.getId())
                .orElseThrow(() -> CronApiException.internalError("job insert conflicted but row missing"));
        if (!identity.owns(existing)) {
            throw CronApiException.badRequest("job id already exists");
        }
        // Python CronStore.create_job upserts by id: re-creating an existing job (for example an
        // expired one-shot job) replaces it with the submitted fields.
        if (!repository.update(job)) {
            throw CronApiException.internalError("failed to replace cron job");
        }
    }

    /**
     * Applies a partial update to an owned job.
     *
     * @param identity tenant identity
     * @param jobId job id
     * @param patch snake_case patch map
     * @return updated job view
     */
    public CronJobView update(CronTenantIdentity identity, String jobId, Map<String, Object> patch) {
        if (patch == null) {
            throw CronApiException.badRequest("patch is required");
        }
        CronJob existing = findOwned(identity, jobId);
        validatePatchBinding(patch);
        Map<String, Object> filtered = filterPatch(existing, patch);
        UpdateContext context = new UpdateContext(existing, filtered, existing.toBuilder(), clock.instant());
        applyNameAndSchedule(context);
        applyRoutingAndMode(context);
        applyDataFields(context, identity);
        applyProjectAndEnabled(context, identity);
        return finalizeUpdate(context, jobId);
    }

    private static void validatePatchBinding(Map<String, Object> patch) {
        boolean isAllowUnresolvedProject = Boolean.TRUE.equals(patch.get("_agentos_project_binding_verified"));
        boolean hasProjectFields = patch.containsKey("project_id") || patch.containsKey("project_dir");
        boolean isTouchesBinding = hasProjectFields || patch.containsKey("work_mode");
        if (!isTouchesBinding || isAllowUnresolvedProject) {
            return;
        }
        if (hasProjectFields) {
            throw CronApiException.badRequest(
                    "cron project binding must be resolved by the target AgentServer");
        }
        throw CronApiException.badRequest(
                "work_mode patch requires project re-resolution via target AgentServer");
    }

    private Map<String, Object> filterPatch(CronJob existing, Map<String, Object> patch) {
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.startsWith("_") || STICKY_IDENTITY_FIELDS.contains(key)) {
                continue;
            }
            if (!ALLOWED_PATCH_FIELDS.contains(key)) {
                continue;
            }
            if (isEnterprise && ("model_selection".equals(key) || "credential_ref".equals(key))) {
                // The enterprise edition drops client model selection and credential binding, as Python
                // CronController.update_job does. The MCP selection is stored in both editions.
                continue;
            }
            filtered.put(key, entry.getValue());
        }
        if (!existing.isProactiveTick()) {
            return filtered;
        }
        if (filtered.containsKey("enabled")
                && asBoolean(filtered.get("enabled"), "enabled") != existing.isEnabled()) {
            throw CronApiException.badRequest(
                    "主动推荐定时任务由设置→主动推荐开关控制，不能手动启停；请到设置→主动推荐操作。");
        }
        Map<String, Object> allowed = new LinkedHashMap<>();
        for (String key : PROACTIVE_PATCH_FIELDS) {
            if (filtered.containsKey(key)) {
                allowed.put(key, filtered.get(key));
            }
        }
        return allowed;
    }

    private static void applyNameAndSchedule(UpdateContext context) {
        if (context.filtered.containsKey("name")) {
            context.builder.name(requireName(asString(context.filtered.get("name"))));
        }
        if (context.filtered.containsKey("description")) {
            String finalName = asString(context.filtered.getOrDefault("name", context.builder.build().getName()));
            context.builder.description(
                    normalizeDescription(asString(context.filtered.get("description")), finalName));
        }
        if (context.filtered.containsKey("cron_expr")) {
            String newExpr = parseCron(asString(context.filtered.get("cron_expr"))).normalized();
            context.isCronChanged = !newExpr.equals(context.existing.getCronExpr());
            context.cronExpr = newExpr;
            context.builder.cronExpr(context.cronExpr);
            if (!context.filtered.containsKey("expired")) {
                context.builder.expired(false);
            }
            if (context.isCronChanged && !context.filtered.containsKey("delete_after_run")) {
                context.builder.deleteAfterRun(false);
            }
        }
        if (context.filtered.containsKey("timezone")) {
            try {
                context.timezone = normalizeTimezone(asString(context.filtered.get("timezone")));
            } catch (CronApiException invalidTimezone) {
                // Python raises KeyError (ZoneInfoNotFoundError) on an unknown zone, which the web handler
                // turns into NOT_FOUND "job not found"; keep that observable contract for updates.
                throw CronApiException.notFound("job not found");
            }
            context.builder.timezone(context.timezone);
            context.isCronChanged = true;
        }
    }

    private static void applyRoutingAndMode(UpdateContext context) {
        if (context.filtered.containsKey("mode")) {
            String mode = normalizeMode(asString(context.filtered.get("mode")));
            if ("proactive.tick".equals(mode)) {
                throw CronApiException.badRequest(
                        "proactive.tick 是系统内部模式，由设置→主动推荐开关自动维护，不能手动修改");
            }
            context.builder.mode(mode);
        }
        if (context.filtered.containsKey("targets")) {
            context.builder.targets(normalizeTargets(asString(context.filtered.get("targets"))));
        }
        if (context.filtered.containsKey("delete_after_run")) {
            context.builder.deleteAfterRun(
                    asBoolean(context.filtered.get("delete_after_run"), "delete_after_run"));
        }
        if (context.filtered.containsKey("expired")) {
            context.builder.expired(asBoolean(context.filtered.get("expired"), "expired"));
        }
        if (context.filtered.containsKey("timeout_seconds")) {
            Object rawTimeout = context.filtered.get("timeout_seconds");
            if (rawTimeout == null) {
                context.builder.putData(CronJob.DATA_TIMEOUT_SECONDS, null);
            } else {
                context.builder.putData(CronJob.DATA_TIMEOUT_SECONDS,
                        normalizeTimeout(asInteger(rawTimeout, "timeout_seconds")));
            }
        }
        if (context.filtered.containsKey("session_id")) {
            String finalTargets = context.filtered.containsKey("targets")
                    ? normalizeTargets(asString(context.filtered.get("targets"))) : context.existing.getTargets();
            context.builder.sessionId(routingSessionId(finalTargets, context.filtered.get("session_id")));
        }
        if (!context.filtered.containsKey("session_id") && context.filtered.containsKey("targets")) {
            context.builder.sessionId(routingSessionId(
                    normalizeTargets(asString(context.filtered.get("targets"))), context.existing.getSessionId()));
        }
        if (context.filtered.containsKey("chat_type")) {
            context.builder.chatType(blankToNull(asString(context.filtered.get("chat_type"))));
        }
    }

    private void applyDataFields(UpdateContext context, CronTenantIdentity identity) {
        if (context.filtered.containsKey("model_name")) {
            String resolved = modelNameResolver(context.filtered.get("model_name"), identity);
            context.builder.putData(CronJob.DATA_MODEL_NAME, resolved);
            if (!context.filtered.containsKey("model_selection")) {
                context.builder.putData(CronJob.DATA_MODEL_SELECTION, null);
            }
        }
        if (context.filtered.containsKey("mcp")) {
            context.builder.putData(CronJob.DATA_MCP, normalizeMcp(context.filtered.get("mcp")));
        }
        if (context.filtered.containsKey("model_selection")) {
            context.builder.putData(CronJob.DATA_MODEL_SELECTION,
                    personalModelSelection(context.filtered.get("model_selection")));
        }
        if (context.filtered.containsKey("credential_ref")) {
            context.builder.putData(CronJob.DATA_CREDENTIAL_REF,
                    blankToNull(asString(context.filtered.get("credential_ref"))));
        }
        if (context.filtered.containsKey("app_id")) {
            context.builder.putData(CronJob.DATA_APP_ID, blankToNull(asString(context.filtered.get("app_id"))));
        }
    }

    private void applyProjectAndEnabled(UpdateContext context, CronTenantIdentity identity) {
        String workMode = context.existing.workMode();
        if (context.filtered.containsKey("work_mode")) {
            workMode = normalizeWorkModeOrDefault(
                    asString(context.filtered.get("work_mode")), context.existing.getTargets());
        }
        if (context.filtered.containsKey("project_id")) {
            String projectId = resolveProjectId(asString(context.filtered.get("project_id")), workMode);
            context.builder.putData(CronJob.DATA_PROJECT_ID, projectId);
            context.builder.putData(CronJob.DATA_WORK_MODE, workMode);
        }
        if (!context.filtered.containsKey("project_id") && context.filtered.containsKey("work_mode")) {
            context.builder.putData(CronJob.DATA_WORK_MODE, workMode);
        }
        if (context.filtered.containsKey("enabled")) {
            context.isEnabled = asBoolean(context.filtered.get("enabled"), "enabled");
            context.builder.enabled(context.isEnabled);
            if (context.isEnabled && !context.filtered.containsKey("expired")) {
                context.builder.expired(false);
            }
        }
        String finalProject = context.filtered.containsKey("project_id")
                ? normalizeProjectFilter(asString(context.filtered.get("project_id")))
                : context.existing.projectId();
        if (context.isEnabled || context.filtered.containsKey("project_id")
                || context.filtered.containsKey("work_mode")) {
            requireProjectAllowed(finalProject, identity);
        }
    }

    private CronJobView finalizeUpdate(UpdateContext context, String jobId) {
        ZoneId zone = ZoneId.of(context.timezone);
        StandardCronExpression expression = parseCron(context.cronExpr);
        Instant nextRunAt = context.existing.getNextRunAt();
        if (context.isCronChanged || nextRunAt == null || (!context.isPreviouslyEnabled && context.isEnabled)) {
            Optional<Instant> next = expression.nextFireTimeWithinHorizon(context.now, zone);
            if (next.isPresent()) {
                nextRunAt = next.get();
            } else if (context.filtered.containsKey("cron_expr")
                    || context.filtered.containsKey("timezone")) {
                throw CronApiException.badRequest("failed to find next date");
            } else {
                // Toggling an expired one-shot job succeeds and resets expired; the scheduler
                // reload marks it expired again when no future fire time exists.
                nextRunAt = null;
            }
        }
        context.builder.nextRunAt(nextRunAt);
        int currentOffset = context.existing.getWakeOffsetSeconds();
        if (context.filtered.containsKey("wake_offset_seconds")) {
            currentOffset = permissiveWakeOffset(context.filtered.get("wake_offset_seconds"));
        }
        if (context.existing.isProactiveTick()) {
            currentOffset = 0;
        }
        if (!context.existing.isProactiveTick() && nextRunAt != null
                && (context.isCronChanged || context.filtered.containsKey("wake_offset_seconds"))) {
            currentOffset = clampWakeOffset(currentOffset, context.now, nextRunAt);
        }
        context.builder.wakeOffsetSeconds(currentOffset);
        context.builder.updatedAt(context.now);
        CronJob updated = context.builder.build();
        if (!repository.update(updated)) {
            throw CronApiException.notFound("job not found");
        }
        return CronJobView.from(updated, scheduler.activeSessionId(jobId));
    }

    /**
     * Toggles a job's enabled flag.
     *
     * @param identity tenant identity
     * @param jobId job id
     * @param isEnabled strict boolean target state
     * @return updated job view
     */
    public CronJobView toggle(CronTenantIdentity identity, String jobId, Boolean isEnabled) {
        if (isEnabled == null) {
            throw CronApiException.badRequest("enabled must be boolean");
        }
        CronJob existing = findOwned(identity, jobId);
        if (existing.isProactiveTick()) {
            throw CronApiException.badRequest(
                    "主动推荐定时任务由设置→主动推荐开关控制，不能在面板启停。");
        }
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("enabled", isEnabled);
        return update(identity, jobId, patch);
    }

    /**
     * Deletes an owned job, stopping its runs and deleting its execution
     * sessions like Python {@code CronController.delete_job(delete_sessions=True)}.
     *
     * @param identity tenant identity
     * @param jobId job id
     */
    public void delete(CronTenantIdentity identity, String jobId) {
        delete(identity, jobId, true);
    }

    /**
     * Deletes an owned job.
     *
     * @param identity tenant identity
     * @param jobId job id
     * @param isDeleteSessions whether to delete the job's execution sessions on the AgentServer
     */
    public void delete(CronTenantIdentity identity, String jobId, boolean isDeleteSessions) {
        CronJob existing = findOwned(identity, jobId);
        if (existing.isProactiveTick()) {
            throw CronApiException.badRequest(
                    "主动推荐定时任务由设置→主动推荐开关控制，不能在面板删除；请到设置关闭开关。");
        }
        if (existing.isEnabled()) {
            // Python disables the job before deleting its sessions, so a refused session
            // deletion leaves the job disabled instead of armed.
            repository.update(existing.toBuilder().enabled(false).updatedAt(clock.instant()).build());
        }
        scheduler.cancelRunsForJob(jobId);
        if (isDeleteSessions) {
            scheduler.deleteCronSessions(jobId, identity);
        }
        if (!repository.delete(jobId)) {
            throw CronApiException.notFound("job not found");
        }
    }

    /**
     * Cancels the active runs of a job without deleting the job or its sessions.
     * Mirrors Python {@code CronSchedulerService.stop_job_runs}.
     *
     * @param jobId cron job id
     */
    public void stopRuns(String jobId) {
        scheduler.cancelRunsForJob(jobId);
    }

    /**
     * Previews upcoming wake and push times in the job timezone.
     *
     * @param identity tenant identity
     * @param jobId job id
     * @param count request count, default 5, clamped to 1..50
     * @return preview entries with {@code wake_at} and {@code push_at}
     */
    public List<Map<String, String>> preview(CronTenantIdentity identity, String jobId, Integer count) {
        CronJob job = findOwned(identity, jobId);
        int limit = count == null ? 5 : Math.max(1, Math.min(count, 50));
        StandardCronExpression expression = parseCron(job.getCronExpr());
        ZoneId zone = ZoneId.of(job.getTimezone());
        Instant cursor = clock.instant();
        int offset = Math.max(0, job.getWakeOffsetSeconds());
        List<Map<String, String>> result = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Optional<Instant> next = expression.nextFireTime(cursor, zone);
            if (next.isEmpty()) {
                break;
            }
            Instant pushAt = next.get();
            Instant wakeAt = pushAt.minusSeconds(offset);
            Map<String, String> item = new LinkedHashMap<>();
            item.put("wake_at", formatInZone(wakeAt, zone));
            item.put("push_at", formatInZone(pushAt, zone));
            result.add(item);
            cursor = pushAt;
        }
        return result;
    }

    /**
     * Triggers an owned job immediately.
     *
     * @param identity tenant identity
     * @param jobId job id
     * @return run_now response payload
     */
    public Map<String, Object> runNow(CronTenantIdentity identity, String jobId) {
        CronJob job = findOwned(identity, jobId);
        if (!job.isProactiveTick()) {
            if (job.isExpired()) {
                throw CronApiException.badRequest("任务已过期，无法执行");
            }
            if (!job.isEnabled()) {
                throw CronApiException.badRequest("任务已暂停，无法执行");
            }
        }
        requireProjectAllowed(job.projectId(), identity);
        CronScheduler.RunNowResult result = scheduler.triggerRunNow(job);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("accepted", true);
        payload.put("run_id", result.runId());
        payload.put("session_id", result.sessionId());
        if (result.isAwaitingApproval() || result.isReusedPendingSession()) {
            payload.put("awaiting_approval", true);
            payload.put("reused_pending_session", true);
        }
        return payload;
    }

    /**
     * Normalizes an MCP selection the way Python {@code normalize_cron_job_mcp}
     * does: names are stripped and de-duplicated, anything that is not a
     * non-empty list of names becomes {@code null}.
     *
     * @param raw raw MCP selection
     * @return normalized names, or null for "nothing selected"
     */
    private static List<String> normalizeMcp(Object raw) {
        List<String> result = null;
        if (raw instanceof List<?> list) {
            List<String> names = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof String text)) {
                    continue;
                }
                String name = text.trim();
                if (!name.isEmpty() && !names.contains(name)) {
                    names.add(name);
                }
            }
            if (!names.isEmpty()) {
                result = names;
            }
        }
        return result;
    }

    /**
     * Validates the model selection of a personal-edition job. Python accepts
     * one model only, as a scheduled task has a single model.
     *
     * @param raw raw selection
     * @return selection to store, or null
     */
    private static Map<String, Object> personalModelSelection(Object raw) {
        Map<String, Object> result = null;
        if (raw != null) {
            if (!(raw instanceof Map<?, ?> map)) {
                throw CronApiException.badRequest("model_selection must be an object");
            }
            Object type = map.get("type");
            if (type != null && !"model".equals(String.valueOf(type))) {
                throw CronApiException.badRequest("Scheduled tasks only support a single model");
            }
            Map<String, Object> selection = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    selection.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            result = selection;
        }
        return result;
    }

    private CronJob findOwned(CronTenantIdentity identity, String jobId) {
        if (jobId == null || jobId.isBlank()) {
            throw CronApiException.notFound("job not found");
        }
        CronJob job = repository.findById(jobId.trim())
                .orElseThrow(() -> CronApiException.notFound("job not found"));
        if (!identity.owns(job)) {
            throw CronApiException.notFound("job not found");
        }
        return job;
    }

    private void requireProjectAllowed(String projectId, CronTenantIdentity identity) {
        if (!projectGate.isAllowed(projectId, identity)) {
            throw CronApiException.badRequest(PROJECT_BLOCKED_MESSAGE);
        }
    }

    private String resolveModelName(String rawModelName, CronTenantIdentity identity) {
        return modelResolver.resolve(rawModelName, identity);
    }

    private String modelNameResolver(Object raw, CronTenantIdentity identity) {
        String value = raw == null ? null : String.valueOf(raw);
        return modelResolver.resolve(value, identity);
    }

    private static StandardCronExpression parseCron(String raw) {
        try {
            return StandardCronExpression.parse(raw);
        } catch (CronExpressionException exception) {
            throw CronApiException.badRequest(cronErrorMessage(raw, exception));
        }
    }

    /**
     * Maps a parser failure to the croniter-shaped message the Python handlers expose, keeping the
     * field-count guidance unchanged.
     *
     * @param raw raw cron expression
     * @param exception parser exception
     * @return user-facing cron error message
     */
    private static String cronErrorMessage(String raw, CronExpressionException exception) {
        String message = exception.getMessage() == null ? "" : exception.getMessage();
        if (message.contains("must have 5 or 7 fields") || message.contains("cron_expr is empty")) {
            return message;
        }
        String normalized = normalizeCronFields(raw);
        String[] fields = normalized.split("\\s+");
        if (fields.length == 7) {
            if (hasInvalidQuestionMark(fields)) {
                return "[" + normalized + "] is not acceptable. "
                        + "Question mark can only used in day_of_month or day_of_week";
            }
            String dayError = invalidDayOfWeekError(fields[5], normalized);
            if (!dayError.isEmpty()) {
                return dayError;
            }
        }
        return "[" + normalized + "] is not acceptable, out of range";
    }

    private static boolean hasInvalidQuestionMark(String[] fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i != 3 && i != 5 && fields[i].indexOf('?') >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String invalidDayOfWeekError(String field, String normalized) {
        String result = "";
        for (String item : field.toUpperCase(Locale.ROOT).split(",", -1)) {
            int hash = item.indexOf('#');
            if (hash < 0) {
                continue;
            }
            String nth = item.substring(hash + 1);
            if (!isIntBetween(nth, 1, 5)) {
                result = "[" + normalized + "] is not acceptable. Invalid day_of_week value: '" + nth + "'";
                break;
            }
        }
        return result;
    }

    private static String normalizeCronFields(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        String[] parts = trimmed.split("\\s+");
        if (parts.length == 5) {
            String[] seven = new String[7];
            seven[0] = "0";
            System.arraycopy(parts, 0, seven, 1, 5);
            seven[6] = "*";
            return String.join(" ", seven);
        }
        return trimmed;
    }

    private static boolean isIntBetween(String text, int min, int max) {
        try {
            int value = Integer.parseInt(text.trim());
            return value >= min && value <= max;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    /**
     * Python {@code max(0, safe_int(value))}: non-numeric and negative offsets become zero.
     *
     * @param raw raw offset value
     * @return non-negative offset in seconds
     */
    private static int permissiveWakeOffset(Object raw) {
        int value;
        if (raw instanceof Number number) {
            value = number.intValue();
        } else if (raw instanceof String text) {
            try {
                value = Integer.parseInt(text.trim());
            } catch (NumberFormatException invalid) {
                value = 0;
            }
        } else {
            value = 0;
        }
        return Math.max(0, value);
    }

    private Instant requireNextRun(StandardCronExpression expression, Instant now, ZoneId zone) {
        return expression.nextFireTimeWithinHorizon(now, zone)
                .orElseThrow(() -> CronApiException.badRequest("failed to find next date"));
    }

    private static int clampWakeOffset(int rawOffset, Instant now, Instant nextRunAt) {
        long delaySeconds = Math.max(0L, Duration.between(now, nextRunAt).getSeconds());
        return (int) Math.min(Math.max(0, rawOffset), Math.min(delaySeconds, Integer.MAX_VALUE));
    }

    private static String normalizeProjectFilter(String raw) {
        String value = raw == null ? "" : raw.trim();
        return value.isEmpty() ? DEFAULT_PROJECT_ID_WORK : value;
    }

    private static String resolveProjectId(String rawProjectId, String workMode) {
        String value = rawProjectId == null ? "" : rawProjectId.trim();
        if (!value.isEmpty()) {
            return value;
        }
        return "code".equals(workMode) ? DEFAULT_PROJECT_ID_CODE : DEFAULT_PROJECT_ID_WORK;
    }

    private static String normalizeDescription(String rawDescription, String rawName) {
        String description = rawDescription == null ? "" : rawDescription.trim();
        if (description.length() > DESCRIPTION_MAX_LENGTH) {
            throw CronApiException.badRequest(
                    "description must be at most " + DESCRIPTION_MAX_LENGTH + " characters");
        }
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            return description;
        }
        boolean hasTimeKeyword = false;
        for (String keyword : DESCRIPTION_TIME_KEYWORDS) {
            if (description.contains(keyword)) {
                hasTimeKeyword = true;
                break;
            }
        }
        if (!hasTimeKeyword) {
            return description;
        }
        if (description.contains(name) || description.endsWith(name)) {
            return name;
        }
        return description;
    }

    private static String routingSessionId(String targets, Object rawSessionId) {
        String raw = rawSessionId == null ? "" : String.valueOf(rawSessionId).trim();
        String result = null;
        if (!raw.isEmpty()) {
            result = targets.startsWith("feishu_enterprise:")
                    ? enterpriseSessionId(raw)
                    : genericSessionId(raw);
        }
        return result;
    }

    private static String enterpriseSessionId(String raw) {
        String result = null;
        if (raw.contains("::")) {
            String[] parts = raw.split("::");
            if (parts.length >= 3 && "feishu".equals(parts[0])) {
                result = raw;
            }
        }
        return result;
    }

    private static String genericSessionId(String raw) {
        if (!raw.matches("^[A-Za-z0-9_](?:[A-Za-z0-9_.-]{0,78}[A-Za-z0-9_])?$")) {
            throw CronApiException.badRequest("invalid session_id: " + raw);
        }
        return raw;
    }

    private static String requireName(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw CronApiException.badRequest("name is required");
        }
        if (value.length() > NAME_MAX_LENGTH) {
            throw CronApiException.badRequest("name must be at most " + NAME_MAX_LENGTH + " characters");
        }
        return value;
    }

    private static String requireDescription(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw CronApiException.badRequest("description is required");
        }
        if (value.length() > DESCRIPTION_MAX_LENGTH) {
            throw CronApiException.badRequest(
                    "description must be at most " + DESCRIPTION_MAX_LENGTH + " characters");
        }
        return value;
    }

    private static String normalizeTimezone(String raw) {
        String value = raw == null || raw.isBlank() ? DEFAULT_TIMEZONE : raw.trim();
        try {
            ZoneId.of(value);
        } catch (java.time.DateTimeException exception) {
            throw CronApiException.badRequest("invalid timezone: " + value);
        }
        return value;
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MODE;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_MODES.contains(value)) {
            List<String> valid = new ArrayList<>(SUPPORTED_MODES);
            valid.sort(String::compareTo);
            throw CronApiException.badRequest(
                    "Invalid cron job mode '" + raw + "'. Valid: " + String.join(", ", valid));
        }
        value = MODE_ALIASES.getOrDefault(value, value);
        return MODE_DEPRECATIONS.getOrDefault(value, value);
    }

    /**
     * Canonical mode shown when a stored job is read, mirroring Python {@code CronJob.from_dict},
     * which normalizes legacy values such as {@code agent} to {@code agent.work.normal}.
     *
     * @param raw stored mode
     * @return canonical display mode
     */
    static String canonicalStoredMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODE_DEPRECATIONS.getOrDefault(DEFAULT_MODE, DEFAULT_MODE);
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        value = MODE_ALIASES.getOrDefault(value, value);
        return MODE_DEPRECATIONS.getOrDefault(value, value);
    }

    private static String normalizeWorkModeOrDefault(String raw, String targets) {
        if (raw == null || raw.isBlank()) {
            return "tui".equals(targets) ? "code" : "work";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!"work".equals(value) && !"code".equals(value)) {
            throw CronApiException.badRequest("invalid work_mode: " + raw);
        }
        return value;
    }

    private static String normalizeTargets(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return DEFAULT_TARGET;
        }
        if (value.startsWith("feishu_enterprise:")) {
            String appId = value.substring("feishu_enterprise:".length()).trim();
            if (appId.isEmpty()) {
                throw CronApiException.badRequest(TARGET_INVALID_MESSAGE);
            }
            return "feishu_enterprise:" + appId;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (!SUPPORTED_TARGETS.contains(lower)) {
            throw CronApiException.badRequest(TARGET_INVALID_MESSAGE);
        }
        if ("xiaoyi".equals(lower)) {
            throw CronApiException.badRequest("targets does not support scheduled tasks: " + lower);
        }
        return lower;
    }

    private static Integer normalizeTimeout(Integer raw) {
        Integer result = null;
        if (raw != null) {
            if (raw < MIN_TIMEOUT_SECONDS) {
                throw CronApiException.badRequest("timeout_seconds must be at least " + MIN_TIMEOUT_SECONDS);
            }
            if (raw > MAX_TIMEOUT_SECONDS) {
                throw CronApiException.badRequest("timeout_seconds must be at most " + MAX_TIMEOUT_SECONDS);
            }
            result = raw;
        }
        return result;
    }

    private static String asString(Object value) {
        String result = null;
        if (value != null) {
            result = String.valueOf(value);
        }
        return result;
    }

    private static Boolean asBoolean(Object value, String field) {
        if (value instanceof Boolean isBool) {
            return isBool;
        }
        throw CronApiException.badRequest(field + " must be a boolean");
    }

    private static Integer asInteger(Object value, String field) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.valueOf(text.trim());
            } catch (NumberFormatException exception) {
                throw CronApiException.badRequest(field + " must be int");
            }
        }
        throw CronApiException.badRequest(field + " must be int");
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String blankToNull(String value) {
        String result = null;
        if (value != null && !value.isBlank()) {
            result = value.trim();
        }
        return result;
    }

    private static String formatInZone(Instant instant, ZoneId zone) {
        return ZonedDateTime.ofInstant(instant, zone).format(OFFSET_FORMAT);
    }

    private static final class CreateValues {
        private String jobId;
        private String name;
        private String description;
        private String normalizedCronExpr;
        private String timezone;
        private int wakeOffsetSeconds;
        private boolean isEnabled;
        private String mode;
        private String targets;
        private String sessionId;
        private Instant nextRunAt;
        private Instant now;
        private String projectId;
        private String workMode;
        private String modeName;
        private Integer timeoutSeconds;
    }

    private static final class UpdateContext {
        private final CronJob existing;
        private final Map<String, Object> filtered;
        private final CronJob.Builder builder;
        private final Instant now;
        private String cronExpr;
        private String timezone;
        private boolean isCronChanged;
        private boolean isPreviouslyEnabled;
        private boolean isEnabled;

        private UpdateContext(CronJob existing, Map<String, Object> filtered, CronJob.Builder builder,
                Instant now) {
            this.existing = existing;
            this.filtered = filtered;
            this.builder = builder;
            this.now = now;
            this.cronExpr = existing.getCronExpr();
            this.timezone = existing.getTimezone();
            this.isPreviouslyEnabled = existing.isEnabled();
            this.isEnabled = existing.isEnabled();
        }
    }
}
