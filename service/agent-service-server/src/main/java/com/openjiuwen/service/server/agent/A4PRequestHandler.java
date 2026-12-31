/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PAuthorizerRoute;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PException;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionData;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionRegistry;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseIdentityStore;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.session.SessionMetadata;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Handles the A4P User Authorizer RPCs of the AgentServer and resolves the A4P configuration of turns.
 *
 * @since 2026-12-30
 */
public final class A4PRequestHandler {
    /** Method of reading the A4P configuration. */
    public static final String METHOD_CONFIG_GET = "a4p.config.get";

    /** Method of updating the A4P configuration. */
    public static final String METHOD_CONFIG_UPDATE = "a4p.config.update";

    /** Method of querying the pending authorization. */
    public static final String METHOD_PENDING = "a4p.authorization.pending";

    /** Method of completing an authorization request. */
    public static final String METHOD_COMPLETE = "a4p.authorization.complete";

    /** Method of rejecting an authorization request. */
    public static final String METHOD_REJECT = "a4p.authorization.reject";

    /** Method of re-preparing an authorization request. */
    public static final String METHOD_REPREPARE = "a4p.authorization.reprepare";

    private static final Set<String> TENANT_PARAM_KEYS = Set.of("user_id", "group_id", "bot_id", "gateway_id");
    private static final Set<String> COMPLETE_KEYS = Set.of("requestId", "session_id");
    private static final Set<String> REPREPARE_KEYS = Set.of("session_id", "requestId", "selectedActionIndexes");
    private static final String PROFILE_DEFAULT = SessionMetadata.PermissionSelection.PROFILE_DEFAULT;
    private static final String PROFILE_AUTOMATIC = "automatic";
    private static final String PROFILE_FULL_ACCESS = SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS;

    private final A4PRuntime runtime;
    private final EnterpriseAgentOptions enterpriseOptions;
    private final EnterpriseEdition edition;
    private final PermissionLayers permissionLayers;
    private final Path configFile;

    /**
     * Creates the handler.
     *
     * @param runtime A4P runtime
     * @param enterpriseOptions enterprise configuration source, may be null
     * @param edition edition switch
     * @param permissionLayers personal permission layers, may be null in the enterprise edition
     * @param configFile personal config.yaml
     */
    public A4PRequestHandler(A4PRuntime runtime, EnterpriseAgentOptions enterpriseOptions, EnterpriseEdition edition,
            PermissionLayers permissionLayers, Path configFile) {
        this.runtime = runtime;
        this.enterpriseOptions = enterpriseOptions == null ? EnterpriseAgentOptions.EMPTY : enterpriseOptions;
        this.edition = edition;
        this.permissionLayers = permissionLayers;
        this.configFile = configFile;
        if (this.edition == null || !this.edition.isEnterprise()) {
            Map<String, Object> section = A4PConfigFile.read(configFile);
            Map<String, Object> config = new LinkedHashMap<>(section);
            config.put("enabled", Boolean.TRUE.equals(section.get("enabled")));
            this.runtime.setGlobalConfig(Boolean.TRUE.equals(section.get("enabled")), config);
        }
    }

    /**
     * Returns the A4P runtime.
     *
     * @return A4P runtime
     */
    public A4PRuntime runtime() {
        return runtime;
    }

    /**
     * Resolves the effective A4P configuration of a request's instance.
     *
     * @param request the request
     * @return configuration map carrying {@code enabled}
     */
    public Map<String, Object> a4pConfigFor(E2ARequestContext request) {
        if (edition == null || !edition.isEnterprise()) {
            Map<String, Object> section = A4PConfigFile.read(configFile);
            Map<String, Object> out = new LinkedHashMap<>(section);
            out.put("enabled", Boolean.TRUE.equals(section.get("enabled")));
            return out;
        }
        String botId = botIdOf(request).orElse("");
        Map<String, Boolean> advanced = enterpriseOptionsOf(request).advancedConfig(botId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", Boolean.TRUE.equals(advanced.get("a4p_enabled")));
        return out;
    }

    /**
     * Resolves whether A4P is enabled for a request's instance.
     *
     * @param request the request
     * @return whether enabled
     */
    public boolean isEnabledFor(E2ARequestContext request) {
        return Boolean.TRUE.equals(a4pConfigFor(request).get("enabled"));
    }

    private EnterpriseAgentOptions enterpriseOptionsOf(E2ARequestContext request) {
        return EnterpriseIdentityStore.namesAnAgent(request.metadata())
                ? enterpriseOptions.forAgentIdentity() : enterpriseOptions;
    }

    private static Optional<String> botIdOf(E2ARequestContext request) {
        if (request == null) {
            return Optional.empty();
        }
        E2ARequestContext.TenantIdentity identity = request.tenantIdentity();
        if (identity != null && identity.botId() != null && !identity.botId().isBlank()) {
            return Optional.of(identity.botId());
        }
        Object routing = request.metadata().get("routing");
        Object bot = routing instanceof Map<?, ?> map ? map.get("bot_id") : null;
        return bot instanceof String text && !text.isBlank() ? Optional.of(text) : Optional.empty();
    }

    /**
     * Resolves the permission slice of a request, overlaying the session permission profile.
     *
     * @param request the request
     * @param sessionId session id
     * @return permissions map
     */
    public Map<String, Object> permissionsFor(E2ARequestContext request, String sessionId) {
        return permissionsFor(request, sessionId, permissionProfileOf(request));
    }

    /**
     * Resolves the permission slice of a request for a permission profile.
     *
     * @param request the request
     * @param sessionId session id
     * @param profile permission profile
     * @return permissions map
     */
    public Map<String, Object> permissionsFor(E2ARequestContext request, String sessionId, String profile) {
        Map<String, Object> permissions = basePermissions(request, sessionId);
        if (PROFILE_FULL_ACCESS.equals(profile)) {
            permissions.put("enabled", false);
            permissions.put("mode", "manual");
        } else if (PROFILE_AUTOMATIC.equals(profile)) {
            permissions.put("enabled", true);
            permissions.put("mode", "auto");
        } else if (PROFILE_DEFAULT.equals(profile)) {
            permissions.put("enabled", true);
            permissions.put("mode", "manual");
        } else {
            // Unknown profiles keep the resolved instance permissions unchanged.
            return permissions;
        }
        return permissions;
    }

    private Map<String, Object> basePermissions(E2ARequestContext request, String sessionId) {
        Map<String, Object> permissions = new LinkedHashMap<>();
        if (edition == null || !edition.isEnterprise()) {
            if (permissionLayers != null) {
                permissions.putAll(permissionLayers.effective(sessionId));
            }
        } else {
            enterpriseOptionsOf(request).permissionPolicy(botIdOf(request).orElse(""))
                    .ifPresent(permissions::putAll);
        }
        return permissions;
    }

    private static String permissionProfileOf(E2ARequestContext request) {
        Object value = request == null ? null : request.metadata().get(SessionMetadata.PermissionSelection.KEY);
        return value instanceof String text && !text.isBlank() ? text.strip() : PROFILE_DEFAULT;
    }

    /**
     * Resolves the configuration bound to one turn.
     *
     * @param request the request
     * @param sessionId session id
     * @return A4P and permissions slices
     */
    public TurnConfig resolveTurnConfig(E2ARequestContext request, String sessionId) {
        return new TurnConfig(a4pConfigFor(request), permissionsFor(request, sessionId));
    }

    /**
     * Resolves the configuration bound to one turn for a permission profile.
     *
     * @param request the request
     * @param sessionId session id
     * @param profile permission profile of the turn
     * @return A4P and permissions slices
     */
    public TurnConfig resolveTurnConfig(E2ARequestContext request, String sessionId, String profile) {
        return new TurnConfig(a4pConfigFor(request), permissionsFor(request, sessionId, profile));
    }

    /**
     * Tells whether a cron turn runs under the permission profile of its session instead of with full access.
     *
     * <p>An enterprise cron always does, whatever A4P says: its guardrail does not depend on A4P, and a call the
     * policy asks about fails closed when no A4P token covers it, because nobody is there to answer. A personal
     * cron does so only while A4P preauthorization is active; otherwise the unattended turn runs outside the
     * permission flow. Python decides the same in {@code _skip_cron_permission_rail} and
     * {@code build_permission_interrupt}.</p>
     *
     * @param request the request
     * @param sessionId session id
     * @return whether the turn keeps the permission profile of its session
     */
    public boolean shouldKeepDefaultPermissionForCron(E2ARequestContext request, String sessionId) {
        if (edition != null && edition.isEnterprise()) {
            return true;
        }
        if (!isEnabledFor(request)) {
            return false;
        }
        Map<String, Object> permissions = basePermissions(request, sessionId);
        if (Boolean.FALSE.equals(permissions.get("enabled"))) {
            return false;
        }
        String mode = String.valueOf(permissions.getOrDefault("mode", "manual")).strip();
        return !"auto".equalsIgnoreCase(mode);
    }

    /**
     * A4P and permissions slices bound to one turn.
     *
     * @param a4p A4P configuration slice
     * @param permissions permissions slice
     */
    public record TurnConfig(Map<String, Object> a4p, Map<String, Object> permissions) {
    }

    /**
     * Dispatches one A4P RPC.
     *
     * @param request the request
     * @return handler result
     */
    public HandlerResult handle(E2ARequestContext request) {
        Map<String, Object> params = sanitize(request.params());
        String method = request.method();
        if (METHOD_CONFIG_GET.equals(method) || METHOD_CONFIG_UPDATE.equals(method)) {
            return handleConfig(request, method, params);
        }
        return handleAuthorization(request, method, params);
    }

    private static Map<String, Object> sanitize(Map<String, Object> params) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (params != null) {
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                if (!TENANT_PARAM_KEYS.contains(entry.getKey())) {
                    out.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return out;
    }

    private HandlerResult handleConfig(E2ARequestContext request, String method, Map<String, Object> params) {
        if (!"web".equals(request.channel()) || truthy(request.metadata().get("cron"))
                || Boolean.TRUE.equals(params.get("attach_goal"))) {
            return HandlerResult.fail(E2AConstants.CODE_FORBIDDEN,
                    "A4P config RPC requires a Web management request");
        }
        if (edition != null && edition.isEnterprise()) {
            String userId = request.userId() == null ? "" : request.userId().strip();
            if (userId.isEmpty() || E2ARequestContext.ANONYMOUS_USER.equals(userId)) {
                return HandlerResult.fail(E2AConstants.CODE_FORBIDDEN,
                        "A4P config RPC requires an authenticated Web user");
            }
        }
        Map<String, Object> updates = new LinkedHashMap<>(params);
        updates.remove("session_id");
        if (METHOD_CONFIG_UPDATE.equals(method)) {
            return updateConfig(request, updates);
        }
        if (!updates.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "a4p.config.get accepts no config fields");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", isEnabledFor(request));
        return HandlerResult.ok(result);
    }

    private HandlerResult updateConfig(E2ARequestContext request, Map<String, Object> updates) {
        if (updates.isEmpty() || !Set.of("enabled").containsAll(updates.keySet())) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "Provide enabled only");
        }
        for (Object value : updates.values()) {
            if (!(value instanceof Boolean)) {
                return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                        "A4P config values must be booleans");
            }
        }
        if (edition != null && edition.isEnterprise()) {
            return HandlerResult.fail(E2AConstants.CODE_FORBIDDEN,
                    "Enterprise A4P enabled is managed by advanced_config templates in Manager; "
                            + "runtime RPC updates are not allowed");
        }
        boolean isEnabled = Boolean.TRUE.equals(updates.get("enabled"));
        try {
            A4PConfigFile.writeEnabled(configFile, isEnabled);
        } catch (ConfigWriteException error) {
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, error.getMessage());
        }
        Map<String, Object> config = a4pConfigFor(request);
        config.put("enabled", isEnabled);
        try {
            runtime.setGlobalConfig(isEnabled, config);
        } catch (A4PException | IllegalArgumentException | IllegalStateException error) {
            return HandlerResult.fail("A4P_CONFIG_APPLY_FAILED",
                    "A4P config saved but runtime reconfiguration failed: " + error.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", runtime.isGlobalEnabled());
        return HandlerResult.ok(result);
    }

    private HandlerResult handleAuthorization(E2ARequestContext request, String method, Map<String, Object> params) {
        String sessionId = sessionIdOf(request, params);
        boolean isEnabled = isEnabledFor(request);
        if (METHOD_PENDING.equals(method)) {
            return handlePendingAuthorization(request, sessionId, isEnabled, params);
        }
        if (!isEnabled) {
            return HandlerResult.fail("A4P_DISABLED", "A4P is disabled");
        }
        A4PAuthorizerRoute route = routeOf(request, sessionId, params);
        if (route == null) {
            return HandlerResult.fail("A4P_WEB_SESSION_REQUIRED",
                    "A4P authorization RPC requires an interactive Web route");
        }
        return dispatchAuthorization(method, route, params);
    }

    private HandlerResult handlePendingAuthorization(E2ARequestContext request, String sessionId,
            boolean isEnabled, Map<String, Object> params) {
        if (!isEnabled) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("ok", true);
            empty.put("pending", null);
            return HandlerResult.ok(empty);
        }
        A4PAuthorizerRoute route = routeOf(request, sessionId, params);
        if (route == null) {
            return HandlerResult.fail("A4P_WEB_SESSION_REQUIRED",
                    "A4P authorization RPC requires an interactive Web route");
        }
        return HandlerResult.ok(runtime.broker().pendingForRoute(route));
    }

    private HandlerResult dispatchAuthorization(String method, A4PAuthorizerRoute route,
            Map<String, Object> params) {
        Map<String, Object> result;
        if (METHOD_REPREPARE.equals(method)) {
            if (!REPREPARE_KEYS.containsAll(params.keySet())) {
                return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                        "Unexpected range modification fields");
            }
            result = runtime.broker().reprepare(text(params.get("requestId")), route,
                    params.get("selectedActionIndexes"));
        } else if (METHOD_COMPLETE.equals(method)) {
            if (!COMPLETE_KEYS.containsAll(params.keySet())) {
                return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "Unexpected authorization fields");
            }
            result = runtime.broker().complete(text(params.get("requestId")), route);
        } else if (METHOD_REJECT.equals(method)) {
            result = runtime.broker().reject(text(params.get("requestId")), route, text(params.get("reason")));
        } else {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "unknown A4P req_method");
        }
        return authorizationResult(result);
    }

    private static HandlerResult authorizationResult(Map<String, Object> result) {
        if (Boolean.TRUE.equals(result.get("ok"))) {
            return HandlerResult.ok(result);
        }
        String error = text(result.get("error"));
        if (error.isEmpty()) {
            error = "request failed";
        }
        String code = text(result.get("code"));
        if (code.isEmpty()) {
            code = error.contains("route mismatch") ? "A4P_ROUTE_MISMATCH" : "A4P_NOT_PENDING";
        }
        return HandlerResult.fail(code, error);
    }

    private static String sessionIdOf(E2ARequestContext request, Map<String, Object> params) {
        String sessionId = sessionText(params.get("session_id"));
        if (sessionId.isEmpty() && request.sessionId() != null) {
            sessionId = request.sessionId().strip();
        }
        return sessionId;
    }

    private static A4PAuthorizerRoute routeOf(E2ARequestContext request, String sessionId,
            Map<String, Object> params) {
        Map<String, Object> metadata = new LinkedHashMap<>(request.metadata());
        if (!metadata.containsKey("app_id") && !metadata.containsKey("agent_ref")) {
            // Direct HTTP callers that omit routing dimensions keep them empty so route matching skips them,
            // matching the Python HTTP outbound sentinel.
            metadata.put("app_id", "");
            metadata.put("agent_ref", Map.of("mode", "", "id", ""));
        }
        A4PExecutionRegistry.TurnInput input = new A4PExecutionRegistry.TurnInput(request.requestId(), sessionId,
                request.channel(), "", request.userId(), metadata, params, request.method());
        A4PExecutionData data = A4PExecutionRegistry.build(input);
        return data.route();
    }

    private static String sessionText(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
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
}
