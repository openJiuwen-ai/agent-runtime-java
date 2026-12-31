/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronBackend;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Factory of the A4P intent authorization tool, ported from Python
 * {@code jiuwenswarm.agents.harness.common.tools.a4p_tools}.
 *
 * @since 2026-12-30
 */
public final class A4PTools {
    private static final Map<String, List<String>> ACTION_SCOPE_POLICY = Map.ofEntries(
            Map.entry("bash", List.of("command")),
            Map.entry("mcp_exec_command", List.of("command")),
            Map.entry("create_terminal", List.of("cmd")),
            Map.entry("write_file", List.of("file_path")),
            Map.entry("edit_file", List.of("file_path")),
            Map.entry("acp_chat", List.of("agent")),
            Map.entry("read_file", List.of("file_path")),
            Map.entry("list_files", List.of("path")),
            Map.entry("glob", List.of("path")),
            Map.entry("grep", List.of("path")));
    private static final List<String> FILE_SCOPE_TOOLS = List.of("write_file", "edit_file");
    private static final String GLOB_CHARS = "*?[";

    private A4PTools() {
    }

    /**
     * Returns the supported action names in stable order.
     *
     * @return supported tool names
     */
    public static List<String> supportedActionNames() {
        return List.of("bash", "mcp_exec_command", "create_terminal", "write_file", "edit_file", "acp_chat",
                "read_file", "list_files", "glob", "grep");
    }

    /**
     * Creates the A4P tool for one agent without a policy preflight.
     *
     * <p>Without a preflight every action stays in the authorization request, because nothing can tell an action
     * the policy allows from one it asks about.</p>
     *
     * @param runtime A4P runtime
     * @param cronBackend cron backend used to resolve cron authorization targets, may be null
     * @param cronContext request cron context, may be null
     * @return tool list with the single A4P tool
     */
    public static List<Tool> create(A4PRuntime runtime, HarnessCronBackend cronBackend,
            HarnessCronContext cronContext) {
        return create(runtime, null, cronBackend, cronContext);
    }

    /**
     * Creates the A4P tool for one agent.
     *
     * @param runtime A4P runtime
     * @param preflight policy preflight that sorts the requested actions, may be null
     * @param cronBackend cron backend used to resolve cron authorization targets, may be null
     * @param cronContext request cron context, may be null
     * @return tool list with the single A4P tool
     */
    public static List<Tool> create(A4PRuntime runtime, A4PPolicyPreflight preflight,
            HarnessCronBackend cronBackend, HarnessCronContext cronContext) {
        if (runtime == null) {
            return List.of();
        }
        String description = """
                Before reading, listing, searching, writing or running Shell commands, submit candidate scopes \
                for bash, mcp_exec_command, create_terminal, write_file, edit_file, acp_chat, read_file, \
                list_files, glob, grep. Do not read files first to prepare authorization. The backend filters \
                session actions already allowed by policy or covered by valid tokens; uncertain scopes still \
                require approval.

                Without cronJobId, authorization belongs to the current Web session and may cover only the \
                current stage. Reuse approved scopes when runtime values match. With cronJobId, authorize the \
                complete future scope of an existing disabled cron job; cron authorization cannot be staged or \
                rely on interactive approval during execution.

                Inspect permittedActions, unapprovedActions and deniedActions: permittedActions combines \
                policy-allowed, token-covered and newly approved actions; unapprovedActions still lack approval, \
                including user-unselected actions; deniedActions are prohibited by policy. Execute only \
                permittedActions. Keep a cron job disabled until every planned action is permitted.

                This tool prepares authorization and does not execute actions. ok=true with \
                authorizationRequired=false means no new approval or token was needed; approved may be false. \
                Actual calls still check permissions. Requires A4P enabled and an interactive Web session.""";
        ToolCard card = ToolCard.builder()
                .id("harness.a4p.request_intent_authorization")
                .name(A4PRuntime.INTENT_TOOL_NAME)
                .description(description)
                .inputParams(schema())
                .build();
        card.setParallelSafe(false);
        Access access = new Access(runtime, preflight, cronBackend, cronContext);
        LocalFunction.ContextFunction function = (inputs, kwargs) -> execute(access,
                sessionIdOf(kwargs, cronContext), inputs);
        return List.of(new LocalFunction(card, function));
    }

    /**
     * What the intent tool of one agent works with.
     *
     * @param runtime A4P runtime
     * @param preflight policy preflight that sorts the requested actions, may be null
     * @param cronBackend cron backend used to resolve cron authorization targets, may be null
     * @param cronContext request cron context, may be null
     */
    record Access(A4PRuntime runtime, A4PPolicyPreflight preflight, HarnessCronBackend cronBackend,
            HarnessCronContext cronContext) {
    }

    private static String sessionIdOf(Map<String, Object> kwargs, HarnessCronContext cronContext) {
        Object session = kwargs == null ? null : kwargs.get("session");
        if (session instanceof AgentSessionApi agentSession && agentSession.getSessionId() != null
                && !agentSession.getSessionId().isBlank()) {
            return agentSession.getSessionId().strip();
        }
        String fallback = cronContext == null ? "" : cronContext.sessionId();
        return fallback == null ? "" : fallback.strip();
    }

    private static Map<String, Object> schema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> actionSchema = new LinkedHashMap<>();
        actionSchema.put("type", "object");
        actionSchema.put("properties", Map.of(
                "name", Map.of("type", "string", "description", "Actual supported tool name."),
                "params", Map.of("type", "object", "minProperties", 1,
                        "description", actionScopeSchemaDescription())));
        actionSchema.put("required", List.of("name", "params"));
        properties.put("actions", Map.of("type", "array", "minItems", 1,
                "description", "Non-empty list of candidate tool action scopes; the backend filters session "
                        + "requests.",
                "items", actionSchema));
        properties.put("validitySeconds", Map.of("type", "integer",
                "description", "Optional token validity in seconds. Session tokens default to one hour; "
                        + "cron tokens default to 30 days."));
        properties.put("cronJobId", Map.of("type", "string",
                "description", "Optional cron job id returned by cron_create_job. When set, the token is "
                        + "stored for that cron job and used during future scheduled runs instead of the "
                        + "current interactive session. The existing job must be disabled."));
        properties.put("reason", Map.of("type", "string",
                "description", "Optional display-only explanation; it does not constrain the token."));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("actions"));
        schema.put("additionalProperties", false);
        return schema;
    }

    /**
     * Describes the scope an action may declare, field by field, the way Python's
     * {@code _action_scope_schema_description} does.
     *
     * @return the description of the {@code params} of an action
     */
    static String actionScopeSchemaDescription() {
        StringBuilder supported = new StringBuilder();
        for (String name : supportedActionNames()) {
            if (!supported.isEmpty()) {
                supported.append(", ");
            }
            supported.append(name).append(" -> ").append(String.join(" or ", ACTION_SCOPE_POLICY.get(name)));
        }
        return "Non-empty security-critical constraints using real tool schema keys. "
                + "Supported tool fields: " + supported + ". "
                + "Other ordinary call parameters are allowed automatically. "
                + "For Shell tools, authorize each complete exact command by default. Use a narrowly scoped "
                + "wildcard only when one dynamic argument cannot be known in advance and the wildcard cannot "
                + "absorb whitespace, Shell operators, redirections, or extra arguments. For "
                + "read_file/write_file/edit_file, file_path must be a concrete filename or a filename glob under "
                + "a fixed directory; a directory path alone is invalid. For batch file writes in one task under "
                + "the same fixed directory with the same extension, prefer one write_file action with a filename "
                + "glob (e.g. /output/stories/*.md) over listing each file. Never use a bare * as the entire "
                + "parameter or submit unresolved placeholders as scope constraints. Runtime values need not be "
                + "known yet if their allowed scope can already be expressed. For read_file, list_files, glob and "
                + "grep, both authorization and execution must use explicit absolute paths without '..' segments "
                + "(never omit path or use '.'). read_file permits a filename glob under one fixed directory; "
                + "list_files/glob require an exact directory path; grep requires an exact file or directory path. "
                + "glob authorizes recursive filename discovery; grep authorizes recursive content search "
                + "including snippets. Search keywords and result limits may change inside the authorized root. "
                + "Browsing or filename search does not grant read_file permission, and reading never grants "
                + "writing.";
    }

    static Map<String, Object> execute(Access access, String sessionId, Map<String, Object> inputs) {
        List<Map<String, Object>> actions;
        try {
            actions = normalizeActions(inputs == null ? null : inputs.get("actions"));
        } catch (ActionScopeError error) {
            return actionScopeErrorResult(error);
        }
        Object validityRaw = inputs.get("validitySeconds");
        if (validityRaw != null && (validityRaw instanceof Boolean || !(validityRaw instanceof Number))) {
            return toolError("A4P_ACTION_SCOPE_INVALID", "validitySeconds must be an integer", null);
        }
        String cronJobId = A4PJson.text(inputs.get("cronJobId")).strip();
        Map<String, Object> cronTarget = null;
        if (!cronJobId.isEmpty()) {
            CronTargetResult resolved = resolveCronTarget(cronJobId, access.cronBackend(), access.cronContext());
            if (resolved.error() != null) {
                return resolved.error();
            }
            cronTarget = resolved.target();
        }
        String reason = A4PJson.text(inputs.get("reason")).strip();
        HarnessCronContext cronContext = access.cronContext();
        String agentId = cronContext == null ? "" : A4PJson.text(cronContext.metadata().get("agent_id")).strip();
        String channel = cronContext == null ? "web" : cronContext.channelId();
        Integer validitySeconds = validityRaw == null ? null : Math.max(1, ((Number) validityRaw).intValue());
        try {
            return access.runtime().requestIntentAuthorization(new A4PRuntime.IntentRequest(sessionId, channel,
                    agentId, actions, validitySeconds, cronJobId, cronTarget, reason, access.preflight()));
        } catch (A4PException error) {
            return toolError(error.code(), error.getMessage(), cronJobId.isEmpty() ? null : cronJobId);
        }
    }

    private static Map<String, Object> actionScopeErrorResult(ActionScopeError error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", error.getMessage());
        result.put("code", error.code);
        if (error.index != null) {
            result.put("actionIndex", error.index);
        }
        if (error.actionName != null) {
            result.put("actionName", error.actionName);
        }
        if (error.requiredFields != null && !error.requiredFields.isEmpty()) {
            result.put("requiredScopeFields", error.requiredFields);
        }
        return result;
    }

    private static CronTargetResult resolveCronTarget(String cronJobId, HarnessCronBackend cronBackend,
            HarnessCronContext cronContext) {
        if (cronBackend == null) {
            return new CronTargetResult(toolError("CRON_JOB_QUERY_FAILED", "cron backend is unavailable", null),
                    null);
        }
        Map<String, Object> job;
        try {
            job = fetchCronJob(cronBackend, cronJobId, cronContext);
        } catch (InterruptedException error) {
            return new CronTargetResult(toolError("CRON_JOB_QUERY_FAILED", "cron job query interrupted", null),
                    null);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            String message = cause.getMessage() == null ? "cron job query failed" : cause.getMessage();
            return new CronTargetResult(toolError("CRON_JOB_QUERY_FAILED", message, null), null);
        }
        if (job == null) {
            return new CronTargetResult(toolError("CRON_JOB_NOT_FOUND", "Cron job not found: " + cronJobId, null),
                    null);
        }
        boolean isEnabled = !Boolean.FALSE.equals(job.get("enabled"));
        if (isEnabled) {
            return new CronTargetResult(toolError("CRON_JOB_MUST_BE_DISABLED",
                    "Cron job must be disabled before A4P authorization: " + cronJobId, null), null);
        }
        return new CronTargetResult(null, buildCronTarget(cronJobId, job));
    }

    private static Map<String, Object> fetchCronJob(HarnessCronBackend cronBackend, String cronJobId,
            HarnessCronContext cronContext) throws InterruptedException, ExecutionException {
        FutureTask<Map<String, Object>> task = new FutureTask<>(
                () -> cronBackend.getJob(cronJobId, cronContext));
        task.run();
        return task.get();
    }

    private static Map<String, Object> buildCronTarget(String cronJobId, Map<String, Object> job) {
        Map<String, Object> cronTarget = new LinkedHashMap<>();
        cronTarget.put("type", "cronJob");
        cronTarget.put("cronJobId", cronJobId);
        cronTarget.put("name", job.get("name"));
        cronTarget.put("description", job.get("description"));
        cronTarget.put("persistent", true);
        cronTarget.put("enabled", false);
        cronTarget.put("activationRequiredAfterApproval", true);
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("cronExpression", job.get("cron_expr"));
        schedule.put("timezone", job.get("timezone"));
        cronTarget.put("schedule", schedule);
        return cronTarget;
    }

    private static Map<String, Object> toolError(String code, String message, String cronJobId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", message == null ? "A4P intent authorization failed" : message);
        result.put("code", code);
        if (cronJobId != null) {
            result.put("cronJobId", cronJobId);
        }
        return result;
    }

    private static List<Map<String, Object>> normalizeActions(Object rawActions) {
        if (!(rawActions instanceof List<?> list) || list.isEmpty()) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID", "actions must be a non-empty list",
                    null, null, List.of());
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        int index = 0;
        for (Object raw : list) {
            normalized.add(normalizeAction(raw, index));
            index++;
        }
        return normalized;
    }

    private static Map<String, Object> normalizeAction(Object raw, int index) {
        if (!(raw instanceof Map<?, ?> rawMap)) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID",
                    "action at index " + index + " must be an object", index, null, List.of());
        }
        Map<String, Object> item = A4PJson.stringMap(rawMap);
        String name = A4PJson.text(item.get("name")).strip();
        if (name.isEmpty()) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID",
                    "action at index " + index + " is missing name", index, null, List.of());
        }
        List<String> requiredFields = ACTION_SCOPE_POLICY.get(name);
        if (requiredFields == null) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_UNSUPPORTED",
                    "A4P intent scope is not configured for tool: " + name
                            + "; use the normal tool approval flow", index, name, List.of());
        }
        Object rawParams = item.get("params");
        if (!(rawParams instanceof Map<?, ?>)) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID",
                    "action " + name + " at index " + index + " requires a non-empty params object",
                    index, name, requiredFields);
        }
        Map<String, Object> params = normalizeActionParams(name, rawParams, index, requiredFields);
        validateRequiredScope(name, params, requiredFields, index);
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("name", name);
        action.put("params", params);
        action.put("allowExtraParams", true);
        return action;
    }

    private static Map<String, Object> normalizeActionParams(String name, Object rawParams, int index,
            List<String> requiredFields) {
        Map<String, Object> params = A4PJson.copyMap(A4PJson.stringMap(rawParams));
        params.remove("allowExtraParams");
        params = A4PRuntime.normalizeActionParams(name, params);
        try {
            params = A4PFileScope.normalizeReadPathParams(name, params, true);
        } catch (A4PException error) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID", error.getMessage(),
                    index, name, requiredFields);
        }
        if (params.isEmpty()) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID",
                    "action " + name + " at index " + index + " requires non-empty params",
                    index, name, requiredFields);
        }
        return params;
    }

    private static void validateRequiredScope(String name, Map<String, Object> params,
            List<String> requiredFields, int index) {
        boolean hasScope = false;
        for (String field : requiredFields) {
            if (hasScopeValue(params.get(field))) {
                hasScope = true;
                break;
            }
        }
        if (!hasScope) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID",
                    "action " + name + " at index " + index + " must constrain a non-empty "
                            + String.join(" or ", requiredFields), index, name, requiredFields);
        }
        if (FILE_SCOPE_TOOLS.contains(name) && !isValidFileScope(params.get("file_path"))) {
            throw new ActionScopeError("A4P_ACTION_SCOPE_INVALID",
                    "action " + name + " at index " + index + " file_path must be a concrete filename "
                            + "or a filename glob under a fixed directory; a directory path alone is invalid",
                    index, name, requiredFields);
        }
    }

    private static boolean hasScopeValue(Object value) {
        return value instanceof String text && !text.isBlank();
    }

    private static boolean isValidFileScope(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return false;
        }
        String normalized = text.strip().replace('\\', '/');
        int index = normalized.lastIndexOf('/');
        String directory = index < 0 ? "" : normalized.substring(0, index);
        String filename = index < 0 ? normalized : normalized.substring(index + 1);
        if (filename.isEmpty() || directory.chars().anyMatch(ch -> GLOB_CHARS.indexOf(ch) >= 0)) {
            return false;
        }
        return index >= 0 || filename.chars().noneMatch(ch -> GLOB_CHARS.indexOf(ch) >= 0);
    }

    private record CronTargetResult(Map<String, Object> error, Map<String, Object> target) {
    }

    private static final class ActionScopeError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;
        private final Integer index;
        private final String actionName;
        private final List<String> requiredFields;

        private ActionScopeError(String code, String message, Integer index, String actionName,
                List<String> requiredFields) {
            super(message);
            this.code = code;
            this.index = index;
            this.actionName = actionName;
            this.requiredFields = requiredFields;
        }
    }
}
