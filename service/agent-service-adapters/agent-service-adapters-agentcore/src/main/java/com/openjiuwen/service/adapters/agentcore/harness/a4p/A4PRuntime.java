/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import com.openjiuwen.harness.security.PermissionLevel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Process-wide A4P runtime of an AgentServer, porting Python {@code A4PRuntime} together with the Web
 * authorizer broker, intent token store and execution context registry.
 *
 * @since 2026-12-30
 */
public final class A4PRuntime implements A4PPermissionGate {
    /** Default A4P server id. */
    public static final String DEFAULT_SERVER_ID = "local://jiuwenswarm-a4p";

    /** Default intent token validity in seconds. */
    public static final int DEFAULT_INTENT_VALIDITY_SECONDS = 3600;

    /** Default cron intent token validity in seconds (30 days). */
    public static final int DEFAULT_CRON_INTENT_VALIDITY_SECONDS = 30 * 24 * 60 * 60;

    /** Tool name of the intent authorization tool. */
    public static final String INTENT_TOOL_NAME = "request_a4p_intent_authorization";

    /** Error code of a request that names an action the permission policy denies. */
    public static final String A4P_POLICY_DENIED = "A4P_ACTION_POLICY_DENIED";

    /** Error code of a request that could not be prepared or answered. */
    public static final String A4P_AUTHORIZATION_FAILED = "A4P_AUTHORIZATION_FAILED";

    private static final Logger LOG = LoggerFactory.getLogger(A4PRuntime.class);
    private static final Pattern QUOTED_SHELL_VALUE = Pattern.compile("(['\"])([^'\"]+)\\1");
    private static final String SHELL_SAFE_CHARS = "/._:@%+=,-";
    private static final Map<String, String> SHELL_COMMAND_KEYS = Map.of(
            "bash", "command",
            "mcp_exec_command", "command",
            "create_terminal", "cmd");
    private static final String CRON_SCOPE_EN_TEMPLATE = "Scheduled tasks cannot use interactive approval. "
            + "job=%s tool=%s; %s. Check the A4P action/params scope, token lifetime, and agent binding in the "
            + "runtime context; do not retry an out-of-scope call unchanged.";
    private static final String CRON_SCOPE_ZH_TEMPLATE = "定时任务无法使用交互式审批。job=%s tool=%s；%s。"
            + "请检查运行上下文中注入的 A4P action/params scope、token 有效期和 agent 绑定；不要原样重试 scope 外调用。";

    private final Path configDir;
    private final Path a4pDir;
    private final Clock clock;
    private final A4PExecutionRegistry registry = new A4PExecutionRegistry();
    private final A4PWebAuthorizerBroker broker;
    private final A4PCronIntentTokenStore cronTokens;
    private final A4PIntentTokenUsageStore usageStore;
    private final ConcurrentMap<String, SessionGate> sessionGates = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, List<Map<String, Object>>> sessionTokens = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, PreparedMandate> prepared = new ConcurrentHashMap<>();
    private volatile boolean isDefaultEnabled;
    private volatile Map<String, Object> defaultA4PConfig = Map.of();
    private volatile Map<String, Object> defaultPermissions = Map.of();
    private volatile String serverId = DEFAULT_SERVER_ID;

    /**
     * Creates the runtime.
     *
     * @param configDir configuration directory that holds the {@code a4p} subdirectory
     * @param clock clock
     * @param publisher event push publisher, may be null for tests
     */
    public A4PRuntime(Path configDir, Clock clock, A4PPushPublisher publisher) {
        this.configDir = configDir.toAbsolutePath().normalize();
        this.a4pDir = this.configDir.resolve("a4p");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.broker = new A4PWebAuthorizerBroker(A4PWebAuthorizerBroker.DEFAULT_TIMEOUT_SECONDS, publisher);
        this.cronTokens = new A4PCronIntentTokenStore(a4pDir.resolve(A4PCronIntentTokenStore.DB_FILENAME), this.clock);
        this.usageStore = new A4PIntentTokenUsageStore.SqliteStore(
                a4pDir.resolve("intent_token_usage.sqlite3"), this.clock);
        this.cronTokens.pruneExpired();
    }

    /**
     * Returns the configuration directory.
     *
     * @return configuration directory
     */
    public Path configDir() {
        return configDir;
    }

    /**
     * Returns the execution context registry.
     *
     * @return registry
     */
    public A4PExecutionRegistry registry() {
        return registry;
    }

    /**
     * Returns the authorizer broker.
     *
     * @return broker
     */
    public A4PWebAuthorizerBroker broker() {
        return broker;
    }

    /**
     * Returns the cron intent token store.
     *
     * @return token store
     */
    public A4PCronIntentTokenStore cronTokens() {
        return cronTokens;
    }

    /**
     * Returns whether the process-level A4P switch is on.
     *
     * @return whether enabled
     */
    public boolean isGlobalEnabled() {
        return isDefaultEnabled;
    }

    /**
     * Returns the process-level A4P configuration.
     *
     * @return configuration map
     */
    public Map<String, Object> globalA4PConfig() {
        Map<String, Object> config = new LinkedHashMap<>(defaultA4PConfig);
        config.put("enabled", isDefaultEnabled);
        return config;
    }

    /**
     * Applies a process-level configuration change, cancelling pending authorizations on disable.
     *
     * @param isEnabled whether A4P is enabled
     * @param a4pConfig A4P configuration slice
     */
    public synchronized void setGlobalConfig(boolean isEnabled, Map<String, Object> a4pConfig) {
        Map<String, Object> next = a4pConfig == null ? Map.of() : A4PJson.copyMap(a4pConfig);
        boolean isChanged = isEnabled != isDefaultEnabled || !next.equals(defaultA4PConfig);
        if (!isChanged) {
            return;
        }
        if (!isEnabled) {
            if (isDefaultEnabled) {
                broker.cancelAll("A4P was disabled while authorization is pending", "A4P_DISABLED");
                prepared.clear();
                sessionTokens.clear();
            }
            isDefaultEnabled = false;
            defaultA4PConfig = next;
            return;
        }
        if (!isDefaultEnabled) {
            broker.enable();
        }
        isDefaultEnabled = true;
        defaultA4PConfig = next;
        String configuredServer = A4PJson.text(next.get("server_id")).strip();
        if (!configuredServer.isEmpty()) {
            serverId = configuredServer;
        }
    }

    /**
     * Sets the default permissions policy used to decide whether A4P preauthorization is active.
     *
     * @param permissions permissions policy slice
     */
    public void setDefaultPermissions(Map<String, Object> permissions) {
        defaultPermissions = permissions == null ? Map.of() : A4PJson.copyMap(permissions);
    }

    /**
     * Returns the effective A4P settings of the process.
     *
     * @return map carrying {@code enabled}
     */
    public Map<String, Object> effectiveGlobalConfig() {
        return Map.of("enabled", isDefaultEnabled);
    }

    /**
     * Binds the A4P configuration of one session for the duration of a turn.
     *
     * @param sessionId session id
     * @param a4pConfig A4P configuration slice; null clears the binding
     * @param permissions permissions slice
     * @param requestId request id owning this binding
     */
    public void bindSessionConfig(String sessionId, Map<String, Object> a4pConfig,
            Map<String, Object> permissions, String requestId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.strip();
        if (a4pConfig == null) {
            unbindSessionConfig(sid, requestId);
            return;
        }
        String owner = requestId == null ? "" : requestId.strip();
        SessionGate previous = sessionGates.get(sid);
        if (owner.isEmpty() && previous != null && !previous.requestId().isEmpty()) {
            owner = previous.requestId();
        }
        sessionGates.put(sid, new SessionGate(A4PJson.copyMap(a4pConfig),
                permissions == null ? null : A4PJson.copyMap(permissions), owner));
    }

    /**
     * Removes a session binding owned by a request.
     *
     * @param sessionId session id
     * @param requestId request id; blank forces removal
     */
    public void unbindSessionConfig(String sessionId, String requestId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.strip();
        SessionGate current = sessionGates.get(sid);
        if (current == null) {
            return;
        }
        String owner = requestId == null ? "" : requestId.strip();
        if (!owner.isEmpty() && !current.requestId().isEmpty() && !owner.equals(current.requestId())) {
            return;
        }
        sessionGates.remove(sid, current);
    }

    /**
     * Returns the A4P configuration of a session.
     *
     * @param sessionId session id
     * @return configuration map carrying {@code enabled}
     */
    public Map<String, Object> configForSession(String sessionId) {
        SessionGate gate = sessionId == null ? null : sessionGates.get(sessionId.strip());
        Map<String, Object> config = gate == null ? defaultA4PConfig : gate.a4p();
        boolean isSessionEnabled = gate == null ? isDefaultEnabled : Boolean.TRUE.equals(config.get("enabled"));
        Map<String, Object> out = new LinkedHashMap<>(config);
        out.put("enabled", isSessionEnabled);
        return out;
    }

    /**
     * Returns whether A4P is enabled for a session.
     *
     * @param sessionId session id
     * @return whether enabled
     */
    public boolean isEnabled(String sessionId) {
        return Boolean.TRUE.equals(configForSession(sessionId).get("enabled"));
    }

    /**
     * Returns whether A4P preauthorization is active for a session: A4P enabled, permission boundary not
     * disabled and permission mode not automatic.
     *
     * @param sessionId session id
     * @return whether active
     */
    public boolean isPreauthorizationActive(String sessionId) {
        SessionGate gate = sessionId == null ? null : sessionGates.get(sessionId.strip());
        Map<String, Object> a4p = gate == null ? defaultA4PConfig : gate.a4p();
        boolean isSessionEnabled = gate == null ? isDefaultEnabled : Boolean.TRUE.equals(a4p.get("enabled"));
        Map<String, Object> permissions = gate != null && gate.permissions() != null
                ? gate.permissions() : defaultPermissions;
        if (!isSessionEnabled) {
            return false;
        }
        if (Boolean.FALSE.equals(permissions.get("enabled"))) {
            return false;
        }
        String mode = A4PJson.text(permissions.get("mode")).strip().toLowerCase(Locale.ROOT);
        return !"auto".equals(mode);
    }

    /**
     * Whether A4P preauthorization is active when no session is connected.
     *
     * @return whether active
     */
    public boolean isGlobalPreauthorizationActive() {
        if (!isDefaultEnabled || Boolean.FALSE.equals(defaultPermissions.get("enabled"))) {
            return false;
        }
        return !"auto".equals(A4PJson.text(defaultPermissions.get("mode")).strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Registers a turn context.
     *
     * @param data execution data
     * @return the active context, empty when the data is null
     */
    public Optional<A4PExecutionData> activate(A4PExecutionData data) {
        return registry.activate(data);
    }

    /**
     * Releases a turn context.
     *
     * @param sessionId session id
     * @param requestId request id
     */
    public void release(String sessionId, String requestId) {
        registry.release(sessionId, requestId);
    }

    /**
     * Returns a turn context by session.
     *
     * @param sessionId session id
     * @return context when present
     */
    public Optional<A4PExecutionData> context(String sessionId) {
        return registry.get(sessionId);
    }

    /**
     * Returns a turn context by request id.
     *
     * @param requestId request id
     * @param sessionId optional session filter
     * @param userId optional user filter
     * @return context when present
     */
    public Optional<A4PExecutionData> contextByRequestId(String requestId, String sessionId, String userId) {
        return registry.getByRequestId(requestId, sessionId, userId);
    }

    /**
     * Request data for intent authorization.
     *
     * @param sessionId session id
     * @param channelId channel id
     * @param agentId fallback agent id
     * @param actions normalized pending actions (may carry {@code allowExtraParams})
     * @param validitySeconds optional validity in seconds
     * @param cronJobId cron job id, empty for session authorization
     * @param cronTarget cron authorization target, may be null
     * @param reason display-only reason
     * @param preflight policy preflight of the session, may be null when no permission rail evaluates the actions
     */
    public record IntentRequest(String sessionId, String channelId, String agentId, List<Map<String, Object>> actions,
            Integer validitySeconds, String cronJobId, Map<String, Object> cronTarget, String reason,
            A4PPolicyPreflight preflight) {
    }

    /**
     * Requests interactive A4P intent authorization and blocks until the user answers or it times out.
     *
     * @param request request data
     * @return tool result map
     */
    public Map<String, Object> requestIntentAuthorization(IntentRequest request) {
        String sessionId = request.sessionId() == null ? "" : request.sessionId().strip();
        A4PExecutionData context = requireInteractiveContext(sessionId);
        List<Map<String, Object>> normalized = A4PScope.normalizeActionSpecs(request.actions());
        String agentId = context.resolvedAgentId(request.agentId());
        String cronJobId = request.cronJobId() == null ? "" : request.cronJobId().strip();
        boolean isCron = !cronJobId.isEmpty();
        ActionPartition partition = partitionActions(request, sessionId, agentId, isCron, normalized);
        AuthorizationState state = new AuthorizationState(sessionId, agentId, cronJobId, isCron,
                context, partition.permitted(), partition.pendingActions());
        if (!partition.deniedActions().isEmpty()) {
            return policyDeniedResult(state, partition.deniedActions());
        }
        if (partition.pendingActions().isEmpty()) {
            return completeWithoutPending(state);
        }
        registry.setAttempt(sessionId, context.requestId(), A4PExecutionRegistry.STATUS_PENDING, "");
        try {
            return authorizePending(request, state);
        } catch (A4PException error) {
            return failedResult(state, error);
        }
    }

    private A4PExecutionData requireInteractiveContext(String sessionId) {
        if (!isEnabled(sessionId)) {
            throw new A4PException("A4P_DISABLED", "A4P is disabled");
        }
        if (!isPreauthorizationActive(sessionId)) {
            throw new A4PException("A4P_DISABLED",
                    "A4P preauthorization is available only in default permission mode with A4P enabled");
        }
        A4PExecutionData context = registry.get(sessionId).orElse(null);
        if (context != null && context.isCronExecution()) {
            throw new A4PException("A4P_CRON_AUTHORIZATION_UNAVAILABLE",
                    "Unattended cron execution cannot request interactive A4P authorization");
        }
        if (context == null || !context.isInteractiveWeb()) {
            throw new A4PException("A4P_WEB_SESSION_REQUIRED",
                    "A4P intent authorization requires an interactive Web session");
        }
        return context;
    }

    /**
     * Sorts the requested actions the way Python's {@code request_a4p_intent_authorization} does: an action the
     * policy allows needs no approval, one it denies is refused, and one a valid token already covers is not asked
     * for again. Everything else waits for the user.
     *
     * @param request request data, carrying the policy preflight
     * @param sessionId session id
     * @param agentId agent id the tokens are bound to
     * @param isCron whether the authorization is for a scheduled job
     * @param normalized normalized actions
     * @return permitted, pending and denied actions
     */
    private ActionPartition partitionActions(IntentRequest request, String sessionId, String agentId,
            boolean isCron, List<Map<String, Object>> normalized) {
        List<Map<String, Object>> permitted = new ArrayList<>();
        List<Map<String, Object>> pendingActions = new ArrayList<>();
        List<Map<String, Object>> denied = new ArrayList<>();
        A4PPolicyPreflight preflight = request.preflight();
        for (Map<String, Object> action : normalized) {
            Map<String, Object> publicAction = publicAction(action);
            if (isCron) {
                // A future run of the job cannot inherit what the policy of this session allows: its complete
                // scope is put in the request.
                pendingActions.add(action);
                continue;
            }
            // The policy speaks about one call and so does a token: a pattern stays unknown and unverified.
            boolean isConcrete = A4PPolicyPreflight.isConcreteAction(action);
            PermissionLevel level = !isConcrete || preflight == null ? null
                    : preflight.evaluate(sessionId, A4PJson.text(action.get("name")),
                            A4PJson.stringMap(action.get("params"))).orElse(null);
            if (level == PermissionLevel.DENY) {
                denied.add(publicAction);
                continue;
            }
            if (level == PermissionLevel.ALLOW) {
                permitted.add(publicAction);
                continue;
            }
            if (level == PermissionLevel.ASK && isConcrete
                    && !findValidIntentToken(sessionId, agentId, A4PJson.text(action.get("name")),
                            A4PJson.stringMap(action.get("params"))).isEmpty()) {
                permitted.add(publicAction);
                continue;
            }
            pendingActions.add(action);
        }
        return new ActionPartition(permitted, pendingActions, denied);
    }

    private Map<String, Object> policyDeniedResult(AuthorizationState state, List<Map<String, Object>> denied) {
        String error = "Permission policy denies candidate actions; revise the plan before requesting authorization";
        registry.setAttempt(state.sessionId(), state.context().requestId(), A4PExecutionRegistry.STATUS_FAILED,
                error);
        List<Map<String, Object>> unapproved = new ArrayList<>();
        for (Map<String, Object> action : state.pendingActions()) {
            unapproved.add(publicAction(action));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("code", A4P_POLICY_DENIED);
        result.put("error", error);
        result.put("authorizationRequired", false);
        result.put("permittedActions", state.permitted());
        result.put("unapprovedActions", unapproved);
        result.put("deniedActions", denied);
        return result;
    }

    private Map<String, Object> failedResult(AuthorizationState state, A4PException error) {
        registry.setAttempt(state.sessionId(), state.context().requestId(), A4PExecutionRegistry.STATUS_FAILED,
                error.getMessage());
        List<Map<String, Object>> unapproved = new ArrayList<>();
        for (Map<String, Object> action : state.pendingActions()) {
            unapproved.add(publicAction(action));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", "A4P intent authorization failed: " + error.getMessage());
        result.put("code", A4P_AUTHORIZATION_FAILED);
        result.put("authorizationRequired", true);
        result.put("permittedActions", state.permitted());
        result.put("unapprovedActions", unapproved);
        result.put("deniedActions", List.of());
        return result;
    }

    private Map<String, Object> completeWithoutPending(AuthorizationState state) {
        registry.setAttempt(state.sessionId(), state.context().requestId(),
                A4PExecutionRegistry.STATUS_APPROVED, "");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("authorizationRequired", false);
        result.put("approved", false);
        result.put("partial", false);
        result.put("rejectReason", null);
        result.put("requestId", null);
        result.put("token", null);
        result.put("cronJobId", state.isCron() ? state.cronJobId() : null);
        result.put("permittedActions", state.permitted());
        result.put("unapprovedActions", List.of());
        result.put("deniedActions", List.of());
        return result;
    }

    private Map<String, Object> authorizePending(IntentRequest request, AuthorizationState state) {
        int validity = request.validitySeconds() != null
                ? Math.max(1, request.validitySeconds())
                : (state.isCron() ? DEFAULT_CRON_INTENT_VALIDITY_SECONDS : DEFAULT_INTENT_VALIDITY_SECONDS);
        PreparedPayload payload = buildRequestPayload(request, state, validity);
        PreparedMandate initial = prepareMandate(payload.requestPayload(), state.pendingActions());
        String requestId = A4PJson.text(initial.mandate().get("mandateId")).strip();
        List<String> preparedIds = java.util.Collections.synchronizedList(new ArrayList<>());
        preparedIds.add(requestId);
        List<Map<String, Object>> originalActions = A4PJson.deepCopy(state.pendingActions()) instanceof List<?> list
                ? copyActionList(list) : List.of();
        A4PWebAuthorizerBroker.ReprepareFunction reprepare = buildReprepare(payload.requestPayload(),
                originalActions, preparedIds);
        A4PWebAuthorizerBroker.WebAuthorizationRequest authRequest = new A4PWebAuthorizerBroker.WebAuthorizationRequest(
                requestId, initial.mandate(), Map.of(), payload.uiContext(), state.context().route(),
                originalActions, indexes(state.pendingActions().size()), null, reprepare);
        try {
            A4PWebAuthorizerBroker.AuthorizationResponse response = broker.requestAuthorization(authRequest);
            if (!response.isApproved() || response.signedMandate() == null) {
                return rejectedResult(state, response, requestId);
            }
            Map<String, Object> token = completeMandate(response.signedMandate(), requestId);
            return completeAuthorization(state, token, requestId);
        } finally {
            clearPrepared(preparedIds);
        }
    }

    private static PreparedPayload buildRequestPayload(IntentRequest request, AuthorizationState state,
            int validity) {
        Map<String, Object> requestPayload = new LinkedHashMap<>();
        requestPayload.put("agentId", state.agentId());
        requestPayload.put("userId", A4PExecutionData.INTERNAL_A4P_USER_ID);
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("actions", state.pendingActions());
        requestPayload.put("intent", intent);
        requestPayload.put("validitySeconds", validity);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("sessionId", state.sessionId());
        metadata.put("channelId", state.context().channelId());
        metadata.put("reason", request.reason() == null ? "" : request.reason());
        if (state.isCron()) {
            metadata.put("cronJobId", state.cronJobId());
            metadata.put("authorizationTarget", request.cronTarget() == null
                    ? Map.of() : A4PJson.copyMap(request.cronTarget()));
        }
        requestPayload.put("metadata", metadata);
        Map<String, Object> uiContext = new LinkedHashMap<>();
        uiContext.put("kind", "intent");
        uiContext.put("userId", A4PExecutionData.INTERNAL_A4P_USER_ID);
        uiContext.put("agentId", state.agentId());
        uiContext.putAll(metadata);
        return new PreparedPayload(requestPayload, uiContext);
    }

    private A4PWebAuthorizerBroker.ReprepareFunction buildReprepare(Map<String, Object> requestPayload,
            List<Map<String, Object>> originalActions, List<String> preparedIds) {
        return indexes -> {
            List<Map<String, Object>> subset = new ArrayList<>();
            List<Integer> sorted = new ArrayList<>(indexes);
            sorted.sort(Integer::compareTo);
            for (Integer index : sorted) {
                if (index >= 0 && index < originalActions.size()) {
                    subset.add(A4PJson.copyMap(originalActions.get(index)));
                }
            }
            Map<String, Object> replacementPayload = A4PJson.copyMap(requestPayload);
            Map<String, Object> replacementIntent = new LinkedHashMap<>();
            replacementIntent.put("actions", subset);
            replacementPayload.put("intent", replacementIntent);
            PreparedMandate replacement = prepareMandate(replacementPayload, subset);
            String newId = A4PJson.text(replacement.mandate().get("mandateId")).strip();
            preparedIds.add(newId);
            return new A4PWebAuthorizerBroker.ReprepareResult(newId, replacement.mandate(), Map.of(), sorted);
        };
    }

    private Map<String, Object> rejectedResult(AuthorizationState state,
            A4PWebAuthorizerBroker.AuthorizationResponse response, String requestId) {
        String reason = response.rejectReason() == null || response.rejectReason().isBlank()
                ? "User rejected A4P authorization" : response.rejectReason();
        registry.setAttempt(state.sessionId(), state.context().requestId(),
                A4PExecutionRegistry.STATUS_REJECTED, reason);
        List<Map<String, Object>> unapproved = new ArrayList<>();
        for (Map<String, Object> action : state.pendingActions()) {
            unapproved.add(publicAction(action));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("authorizationRequired", true);
        result.put("approved", false);
        result.put("partial", false);
        result.put("rejectReason", reason);
        result.put("requestId", requestId);
        result.put("token", null);
        result.put("cronJobId", state.isCron() ? state.cronJobId() : null);
        result.put("permittedActions", state.permitted());
        result.put("unapprovedActions", unapproved);
        result.put("deniedActions", List.of());
        return result;
    }

    private Map<String, Object> completeAuthorization(AuthorizationState state, Map<String, Object> token,
            String requestId) {
        if (state.isCron()) {
            cronTokens.put(state.cronJobId(), token);
        } else {
            storeSessionToken(state.sessionId(), token);
        }
        registry.setAttempt(state.sessionId(), state.context().requestId(),
                A4PExecutionRegistry.STATUS_APPROVED, "");
        List<Map<String, Object>> authorized = new ArrayList<>();
        List<Map<String, Object>> tokenActions = new ArrayList<>();
        Map<String, Object> tokenIntent = A4PJson.stringMap(token.get("intent"));
        if (tokenIntent.get("actions") instanceof List<?> list) {
            for (Object item : list) {
                tokenActions.add(A4PJson.stringMap(item));
            }
        }
        List<Map<String, Object>> remaining = new ArrayList<>();
        for (Map<String, Object> action : state.pendingActions()) {
            Map<String, Object> publicAction = publicAction(action);
            if (containsAction(tokenActions, action)) {
                authorized.add(publicAction);
                state.permitted().add(publicAction);
            } else {
                remaining.add(publicAction);
            }
        }
        boolean isPartial = authorized.size() < state.pendingActions().size();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("authorizationRequired", true);
        result.put("approved", true);
        result.put("partial", isPartial);
        result.put("rejectReason", null);
        result.put("requestId", requestId);
        result.put("token", A4PIntentToken.summary(token));
        result.put("cronJobId", state.isCron() ? state.cronJobId() : null);
        result.put("permittedActions", state.permitted());
        result.put("unapprovedActions", remaining);
        result.put("deniedActions", List.of());
        return result;
    }

    private void clearPrepared(List<String> ids) {
        synchronized (ids) {
            for (String id : ids) {
                prepared.remove(id);
            }
            ids.clear();
        }
    }

    private List<Integer> indexes(int count) {
        List<Integer> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(i);
        }
        return out;
    }

    private static List<Map<String, Object>> copyActionList(List<?> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : raw) {
            out.add(A4PJson.copyMap(A4PJson.stringMap(item)));
        }
        return out;
    }

    private static boolean containsAction(List<Map<String, Object>> tokenActions, Map<String, Object> action) {
        for (Map<String, Object> candidate : tokenActions) {
            if (A4PJson.text(candidate.get("name")).equals(A4PJson.text(action.get("name")))
                    && A4PJson.jsonEquals(candidate.get("params"), action.get("params"))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> publicAction(Map<String, Object> action) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", action.get("name"));
        out.put("params", A4PJson.deepCopy(action.get("params")));
        return out;
    }

    private PreparedMandate prepareMandate(Map<String, Object> requestPayload,
            List<Map<String, Object>> actions) {
        String agentId = A4PJson.text(requestPayload.get("agentId")).strip();
        Object validityRaw = requestPayload.getOrDefault("validitySeconds", DEFAULT_INTENT_VALIDITY_SECONDS);
        int validity = validityRaw instanceof Number number ? number.intValue() : DEFAULT_INTENT_VALIDITY_SECONDS;
        A4PIntentMandate.CreateSpec spec = new A4PIntentMandate.CreateSpec(serverId, agentId, actions, null,
                validity, null, false, null, null);
        Map<String, Object> mandate = A4PIntentMandate.create(spec, clock);
        String mandateId = A4PJson.text(mandate.get("mandateId")).strip();
        PreparedMandate preparedMandate = new PreparedMandate(A4PJson.copyMap(requestPayload), mandate);
        prepared.put(mandateId, preparedMandate);
        return preparedMandate;
    }

    private Map<String, Object> completeMandate(Map<String, Object> signedMandate, String requestId) {
        String mandateId = A4PJson.text(signedMandate.get("mandateId")).strip();
        PreparedMandate pending = prepared.get(mandateId);
        if (pending == null) {
            prepared.remove(requestId);
            throw new A4PException("AUTHORIZATION_NOT_PENDING",
                    "No pending intent authorization: " + mandateId);
        }
        if (!A4PIntentMandate.matchesPending(signedMandate, pending.mandate())) {
            throw new A4PException("MANDATE_PENDING_MISMATCH",
                    "Signed mandate does not match pending intent authorization");
        }
        String expectedServer = serverId;
        Map<String, Object> requestPayload = pending.payload();
        String expectedUser = A4PJson.text(requestPayload.get("userId"));
        A4PIntentMandate.Verification verification = A4PIntentMandate.verify(
                signedMandate, expectedServer, expectedUser, false, clock);
        if (!verification.isValid()) {
            prepared.remove(mandateId);
            throw new A4PException(A4PIntentToken.errorCode(verification.reason(), "MANDATE"),
                    verification.reason());
        }
        prepared.remove(mandateId);
        return A4PIntentToken.issue(signedMandate, expectedUser, clock);
    }

    private void storeSessionToken(String sessionId, Map<String, Object> token) {
        if (sessionId == null || sessionId.isBlank() || token == null) {
            return;
        }
        String sid = sessionId.strip();
        String tokenId = A4PJson.text(token.get("tokenId"));
        sessionTokens.compute(sid, (key, existing) -> {
            List<Map<String, Object>> next = new ArrayList<>();
            if (existing != null) {
                for (Map<String, Object> item : existing) {
                    if (!A4PJson.text(item.get("tokenId")).equals(tokenId)) {
                        next.add(item);
                    }
                }
            }
            next.add(A4PJson.copyMap(token));
            return next;
        });
    }

    /**
     * Stores a cron intent token.
     *
     * @param cronJobId cron job id
     * @param token intent token
     */
    public void storeCronIntentToken(String cronJobId, Map<String, Object> token) {
        cronTokens.put(cronJobId, token);
    }

    /**
     * Finds a valid session intent token matching an action and its params.
     *
     * @param sessionId session id
     * @param agentId agent id
     * @param action tool name
     * @param params tool arguments
     * @return matching token, or an empty map
     */
    public Map<String, Object> findValidIntentToken(String sessionId, String agentId, String action,
            Map<String, Object> params) {
        if (sessionId == null || sessionId.isBlank()) {
            return Map.of();
        }
        List<Map<String, Object>> tokens = sessionTokens.get(sessionId.strip());
        if (tokens == null || tokens.isEmpty()) {
            return Map.of();
        }
        for (Map<String, Object> token : new ArrayList<>(tokens)) {
            if (!verifyToken(token, agentId, action, params).isEmpty()) {
                return token;
            }
        }
        return Map.of();
    }

    /**
     * Finds a valid cron intent token matching an action and its params.
     *
     * @param cronJobId cron job id
     * @param agentId agent id
     * @param action tool name
     * @param params tool arguments
     * @return matching token, or an empty map
     */
    public Map<String, Object> findValidCronIntentToken(String cronJobId, String agentId, String action,
            Map<String, Object> params) {
        if (cronJobId == null || cronJobId.isBlank()) {
            return Map.of();
        }
        Map<String, Object> token = cronTokens.get(cronJobId.strip());
        if (token.isEmpty()) {
            return Map.of();
        }
        return verifyToken(token, agentId, action, params);
    }

    private Map<String, Object> verifyToken(Map<String, Object> token, String agentId, String action,
            Map<String, Object> params) {
        try {
            Map<String, Object> normalizedParams = A4PFileScope.normalizeReadPathParams(
                    action, normalizeActionParams(action, params), false);
            Map<String, Object> expected = new LinkedHashMap<>();
            expected.put("action", action);
            expected.put("params", normalizedParams);
            expected.put("agentId", A4PExecutionData.agentSubjectId(agentId));
            expected.put("userId", A4PExecutionData.INTERNAL_A4P_USER_ID);
            A4PIntentToken.Verification result = A4PIntentToken.verify(token, expected, usageStore, clock);
            if (!result.isValid()) {
                return Map.of();
            }
            if (A4PFileScope.READ_PATH_FIELDS.containsKey(action)
                    && !A4PFileScope.readScopeMatches(token, action, normalizedParams)) {
                return Map.of();
            }
            return token;
        } catch (A4PException error) {
            return Map.of();
        }
    }

    /**
     * Normalizes shell command quoting in action params, matching Python
     * {@code normalize_a4p_action_params}.
     *
     * @param action tool name
     * @param params params
     * @return normalized params copy
     */
    public static Map<String, Object> normalizeActionParams(String action, Map<String, Object> params) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (params != null) {
            normalized.putAll(params);
        }
        String commandKey = SHELL_COMMAND_KEYS.get(action == null ? "" : action.strip());
        if (commandKey == null || !(normalized.get(commandKey) instanceof String command)) {
            return normalized;
        }
        Matcher matcher = QUOTED_SHELL_VALUE.matcher(command);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = matcher.group(2);
            String replacement = matcher.group(0);
            if (value.startsWith("/") && value.chars().allMatch(ch -> Character.isLetterOrDigit(ch)
                    || SHELL_SAFE_CHARS.indexOf(ch) >= 0)) {
                replacement = value;
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        normalized.put(commandKey, out.toString());
        return normalized;
    }

    /**
     * Returns a non-secret summary of a cron job's active authorization.
     *
     * @param cronJobId cron job id
     * @return summary or an empty map
     */
    public Map<String, Object> cronIntentAuthorizationSummary(String cronJobId) {
        if (cronJobId == null || cronJobId.isBlank()) {
            return Map.of();
        }
        Map<String, Object> token = cronTokens.get(cronJobId.strip());
        if (token.isEmpty()) {
            return Map.of();
        }
        return A4PCronIntentTokenStore.summary(cronJobId.strip(), token);
    }

    /**
     * Cancels every pending authorization.
     *
     * @param reason reason
     * @param code code
     * @return cancelled count
     */
    public int cancelAllPending(String reason, String code) {
        return broker.cancelAll(reason, code);
    }

    @Override
    public A4PPermissionGate.Decision decide(String sessionId, String toolName, Map<String, Object> params) {
        if (INTENT_TOOL_NAME.equals(toolName)) {
            return A4PPermissionGate.Decision.approve();
        }
        String sid = sessionId == null ? "" : sessionId.strip();
        A4PExecutionData context = registry.get(sid).orElse(null);
        String channel = context == null ? "" : context.channelId();
        Map<String, Object> metadata = context == null ? Map.of() : context.metadata();
        String requestId = context == null ? "" : context.requestId();
        boolean isCron = "__cron__".equals(channel) || truthy(metadata.get("cron")) || requestId.startsWith("cron-");
        boolean isInteractiveWeb = context != null && context.isInteractiveWeb();
        if (!isCron && !isInteractiveWeb) {
            return A4PPermissionGate.Decision.passThrough();
        }
        try {
            boolean isActive = sid.isEmpty() ? isGlobalPreauthorizationActive() : isPreauthorizationActive(sid);
            if (isActive) {
                return decideActive(sid, toolName, params, context, isCron);
            }
        } catch (A4PException | IllegalArgumentException | IllegalStateException error) {
            LOG.warn("[A4P] authorization check failed session={} tool={}", sid, toolName, error);
            Optional<A4PPermissionGate.Decision> failure = failureDecision(sid, toolName, context, isCron, error);
            if (failure.isPresent()) {
                return failure.get();
            }
        }
        return inactiveDecision(context, toolName, isCron);
    }

    private A4PPermissionGate.Decision decideActive(String sid, String toolName, Map<String, Object> params,
            A4PExecutionData context, boolean isCron) {
        String agentName = context == null ? "jiuwenswarm" : context.resolvedAgentId(context.agentId());
        String jobId = context == null ? "" : context.cronJobId();
        if (!jobId.isEmpty()) {
            Map<String, Object> token = findValidCronIntentToken(jobId, agentName, toolName, params);
            if (!token.isEmpty()) {
                return A4PPermissionGate.Decision.approve();
            }
            if (isCron) {
                return cronScopeDecision(jobId, toolName,
                        "没有匹配当前 action 和实际参数的有效 A4P cron intent token，"
                                + "或 token 已过期、agent 绑定不匹配");
            }
        }
        if (isCron) {
            String reason = jobId.isEmpty() ? "请求 metadata.cron.job_id 缺失，无法定位 job 授权"
                    : "没有匹配当前 action 和实际参数的有效 A4P cron intent token，"
                            + "或 token 已过期、agent 绑定不匹配";
            return cronScopeDecision(jobId.isEmpty() ? "unknown" : jobId, toolName, reason);
        }
        if (sid.isEmpty()) {
            return A4PPermissionGate.Decision.passThrough();
        }
        Map<String, Object> token = findValidIntentToken(sid, agentName, toolName, params);
        if (!token.isEmpty()) {
            return A4PPermissionGate.Decision.approve();
        }
        return attemptDecision(sid, toolName, context);
    }

    private A4PPermissionGate.Decision attemptDecision(String sid, String toolName,
            A4PExecutionData context) {
        A4PExecutionRegistry.Attempt attempt = registry.getAttempt(sid).orElse(null);
        if (attempt == null || context == null || !attempt.requestId().equals(context.requestId())
                || A4PExecutionRegistry.STATUS_NOT_REQUESTED.equals(attempt.status())) {
            return A4PPermissionGate.Decision.passThrough();
        }
        String code = A4PExecutionRegistry.STATUS_APPROVED.equals(attempt.status())
                ? "A4P_SCOPE_DENIED" : "A4P_AUTHORIZATION_UNAVAILABLE";
        String detail = attempt.error().isBlank()
                ? "the approved token does not match the actual action and params" : attempt.error();
        String feedback = "[" + code + "] A4P authorization status=" + attempt.status()
                + "; tool=" + toolName + "; " + detail
                + ". Correct the action scope and request authorization again; "
                + "do not retry the protected call unchanged.";
        return A4PPermissionGate.Decision.reject(code, feedback);
    }

    private Optional<A4PPermissionGate.Decision> failureDecision(String sid, String toolName,
            A4PExecutionData context, boolean isCron, RuntimeException error) {
        if (isCron) {
            String jobId = context == null ? "" : context.cronJobId();
            return Optional.of(cronScopeDecision(jobId.isEmpty() ? "unknown" : jobId, toolName,
                    "A4P token 校验异常：" + error.getMessage()));
        }
        if (context == null) {
            return Optional.empty();
        }
        A4PExecutionRegistry.Attempt attempt = registry.getAttempt(sid).orElse(null);
        if (attempt == null || !attempt.requestId().equals(context.requestId())
                || A4PExecutionRegistry.STATUS_NOT_REQUESTED.equals(attempt.status())) {
            return Optional.empty();
        }
        String code = A4PExecutionRegistry.STATUS_APPROVED.equals(attempt.status())
                ? "A4P_SCOPE_DENIED" : "A4P_AUTHORIZATION_UNAVAILABLE";
        return Optional.of(A4PPermissionGate.Decision.reject(code,
                "[" + code + "] A4P authorization status=" + attempt.status() + "; tool=" + toolName
                        + "; A4P token verification failed: " + error.getMessage()));
    }

    private static A4PPermissionGate.Decision inactiveDecision(A4PExecutionData context, String toolName,
            boolean isCron) {
        if (!isCron) {
            return A4PPermissionGate.Decision.passThrough();
        }
        String jobId = context == null ? "" : context.cronJobId();
        return cronScopeDecision(jobId.isEmpty() ? "unknown" : jobId, toolName,
                "定时任务无法使用交互式审批；ask 需有效 A4P cron intent token，或将工具设为 allow/deny");
    }

    private static A4PPermissionGate.Decision cronScopeDecision(String jobId, String toolName, String reason) {
        String feedback = "[A4P_CRON_SCOPE_DENIED] "
                + String.format(CRON_SCOPE_ZH_TEMPLATE, jobId, toolName, reason)
                + " / " + String.format(CRON_SCOPE_EN_TEMPLATE, jobId, toolName, reason);
        return A4PPermissionGate.Decision.reject("A4P_CRON_SCOPE_DENIED", feedback);
    }

    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean isFlag) {
            return isFlag;
        }
        if (value instanceof String text) {
            return !text.isBlank();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }

    private record SessionGate(Map<String, Object> a4p, Map<String, Object> permissions, String requestId) {
    }

    private record PreparedMandate(Map<String, Object> payload, Map<String, Object> mandate) {
    }

    private record ActionPartition(List<Map<String, Object>> permitted,
            List<Map<String, Object>> pendingActions, List<Map<String, Object>> deniedActions) {
    }

    private record AuthorizationState(String sessionId, String agentId, String cronJobId, boolean isCron,
            A4PExecutionData context, List<Map<String, Object>> permitted,
            List<Map<String, Object>> pendingActions) {
    }

    private record PreparedPayload(Map<String, Object> requestPayload, Map<String, Object> uiContext) {
    }
}
