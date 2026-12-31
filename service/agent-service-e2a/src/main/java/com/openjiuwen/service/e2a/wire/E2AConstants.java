/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import java.util.Set;

/**
 * E2A wire constants shared by the envelope and response codecs.
 *
 * <p>Only the values used by the implemented phases are listed. Method names, error codes and event types that
 * belong to other subsystems stay out of this class.
 *
 * @since 2026-12-18
 */
public final class E2AConstants {
    /** Value of {@code protocol_version} on every envelope and response. */
    public static final String PROTOCOL_VERSION = "1.0";

    /** {@code provenance.source_protocol} for frames produced by the protocol layer. */
    public static final String SOURCE_PROTOCOL_E2A = "e2a";

    /** {@code provenance.source_protocol} of a request the gateway converted from ACP. */
    public static final String SOURCE_PROTOCOL_ACP = "acp";

    /** {@code provenance.source_protocol} of a request the gateway converted from A2A. */
    public static final String SOURCE_PROTOCOL_A2A = "a2a";

    /** Response status of a terminal successful frame. */
    public static final String STATUS_SUCCEEDED = "succeeded";

    /** Response status of a terminal failed frame. */
    public static final String STATUS_FAILED = "failed";

    /** Response status of an intermediate streaming frame. */
    public static final String STATUS_IN_PROGRESS = "in_progress";

    /** Response kind of a terminal frame carrying {@code body.result}. */
    public static final String KIND_COMPLETE = "e2a.complete";

    /** Response kind of an intermediate streaming frame carrying {@code body.delta}. */
    public static final String KIND_CHUNK = "e2a.chunk";

    /** Response kind of a terminal frame carrying an error. */
    public static final String KIND_ERROR = "e2a.error";

    /** Fixed {@code body.code} of an error response; the business code goes to {@code body.details.code}. */
    public static final String BODY_CODE_AGENT_ERROR = "E2A.AGENT_ERROR";

    /** {@code body.code} of the frame returned when an inbound frame cannot be parsed. */
    public static final String CODE_INVALID_JSON = "E2A.INVALID_JSON";

    /** {@code response_id} of the frame returned when an inbound frame cannot be parsed. */
    public static final String RESPONSE_ID_INVALID_JSON = "invalid-json";

    /** Business code returned for a method outside the two RPC sets. */
    public static final String CODE_METHOD_NOT_FOUND = "METHOD_NOT_FOUND";

    /** Business code returned when a handler rejects the request parameters. */
    public static final String CODE_BAD_REQUEST = "BAD_REQUEST";

    /** Session named in the request does not exist. */
    public static final String CODE_SESSION_NOT_FOUND = "SESSION_NOT_FOUND";

    /**
     * Session named by {@code session.permission.get} or {@code session.permission.set} does not exist. The
     * WebUI reads this code, not {@link #CODE_SESSION_NOT_FOUND}, to learn that a session was removed.
     */
    public static final String CODE_NOT_FOUND = "NOT_FOUND";

    /** The revision sent by {@code session.permission.set} is not the revision the session currently has. */
    public static final String CODE_PERMISSION_CONFLICT = "PERMISSION_CONFLICT";

    /** A project operation conflicts with an existing project in the same work mode. */
    public static final String CODE_CONFLICT = "CONFLICT";

    /** The operation targets a virtual project that cannot be modified. */
    public static final String CODE_FORBIDDEN = "FORBIDDEN";

    /** A model probe against the configured endpoint failed. */
    public static final String CODE_LLM_ERROR = "LLM_ERROR";

    /** {@code models.get} names a {@code model_id} that no entry of {@code models.defaults} has. */
    public static final String CODE_MODEL_SELECTION_NOT_FOUND = "MODEL_SELECTION_NOT_FOUND";

    /** The handler failed for a reason its contract does not name, e.g. an unreadable configuration file. */
    public static final String CODE_INTERNAL_ERROR = "INTERNAL_ERROR";

    /** The directory a new project should own does not exist. */
    public static final String CODE_PROJECT_DIR_MISSING = "PROJECT_DIR_MISSING";

    /** Session already has a chat request in flight. */
    public static final String CODE_SESSION_BUSY = "SESSION_BUSY";

    /** Session waits for an approval answer and the request carries none. */
    public static final String CODE_APPROVAL_PENDING = "APPROVAL_PENDING";

    /** Business code returned when a handler asks for an unsupported mode. */
    public static final String CODE_MODE_NOT_IMPLEMENTED = "MODE_NOT_IMPLEMENTED";

    /** Business code returned when the handler fails for a reason outside the business codes. */
    public static final String CODE_AGENT_EXECUTION_ERROR = "AGENT_EXECUTION_ERROR";

    /**
     * Business code returned when the ingress pool is saturated. Not part of the design's error code table
     * (open point, recorded as RK-1); the gateway treats it like any other business failure.
     */
    public static final String CODE_SERVER_BUSY = "SERVER_BUSY";

    /**
     * The HTTP ingress stopped waiting for the answer of a slow call. The call itself may still finish. The WebUI
     * uses the same code for its own request timeouts.
     */
    public static final String CODE_REQUEST_TIMEOUT = "REQUEST_TIMEOUT";

    /** Business code carried by the {@code chat.error} event. */
    public static final String CODE_AGENT_STREAM_ERROR = "AGENT_STREAM_ERROR";

    /** The parameters of a permission policy request carry an unknown field or a value that is not allowed. */
    public static final String CODE_INVALID_PARAMS = "INVALID_PARAMS";

    /** A permission policy write tries to change a built-in rule, path or URL. */
    public static final String CODE_BUILTIN_READONLY = "BUILTIN_READONLY";

    /**
     * The RPCs implemented in phase one. The design counts the {@code METHOD_NOT_FOUND} fallback as the last
     * contract row, so the routed set holds the 39 method names below: eight session and chat RPCs, seven
     * configuration RPCs of the settings page, nine project RPCs of the workspace, the two session permission
     * RPCs and the thirteen permission configuration RPCs of the settings page.
     */
    public static final Set<String> PHASE_ONE_METHODS = Set.of(
            "session.create",
            "session.list",
            "session.get_metadata",
            "session.rename",
            "session.delete",
            "history.get",
            "chat.send",
            "chat.interrupt",
            "session.permission.get",
            "session.permission.set",
            "config.get",
            "locale.get_conf",
            "models.list",
            "models.get",
            "models.upsert",
            "config.validate_model",
            "models.replace_all",
            "project.list",
            "project.info",
            "project.get_sessions",
            "project.pinned_sessions",
            "project.create",
            "project.rename",
            "project.pin",
            "project.remove",
            "project.restore",
            "permissions.tools.get",
            "permissions.tools.set",
            "permissions.tools.update",
            "permissions.tools.update_user",
            "permissions.tools.delete",
            "permissions.rules.get",
            "permissions.rules.create",
            "permissions.rules.update",
            "permissions.rules.delete",
            "permissions.approval_overrides.get",
            "permissions.approval_overrides.delete",
            "permissions.policy.get",
            "permissions.policy.set");

    /** The A4P User Authorizer RPCs routed to the handler. */
    public static final Set<String> A4P_METHODS = Set.of(
            "a4p.config.get",
            "a4p.config.update",
            "a4p.authorization.pending",
            "a4p.authorization.complete",
            "a4p.authorization.reject",
            "a4p.authorization.reprepare");

    /**
     * The RPCs added in phase two: the skill family with {@code plugin_packages.list}, which the same page of the
     * WebUI calls, and the MCP family. Every other method of these families answers {@code METHOD_NOT_FOUND}.
     */
    public static final Set<String> PHASE_TWO_METHODS = Set.of(
            "skills.list",
            "skills.get",
            "skills.files.list",
            "skills.files.get",
            "skills.toggle",
            "skills.import_upload",
            "skills.import_local",
            "skills.uninstall",
            "skills.uninstall_batch",
            "skills.versions.list",
            "plugin_packages.list",
            "mcp.list",
            "mcp.show",
            "mcp.register_custom",
            "mcp.connect",
            "mcp.cancel_connect",
            "mcp.disconnect",
            "mcp.delete_custom",
            "mcp.uninstall",
            "mcp.save_credentials");

    /**
     * The RPCs added in phase three: the connector store and its logins, the skill markets, the configured skill
     * sources and the creation of skills by a silent agent run. {@code command.mcp} carries the OAuth callback of the
     * gateway and nothing else.
     */
    public static final Set<String> PHASE_THREE_METHODS = Set.of(
            "skills.online_search.search",
            "skills.online_search.install",
            "skills.clawhub.get_token",
            "skills.clawhub.set_token",
            "skills.clawhub.search",
            "skills.clawhub.download",
            "skills.skillnet.search",
            "skills.skillnet.install",
            "skills.skillnet.install_status",
            "skills.teamskillshub.info",
            "skills.teamskillshub.search",
            "skills.teamskillshub.install",
            "skills.swarmskillshub.recommend",
            "skills.swarmskillshub.detail",
            "skills.source.providers",
            "skills.source.search",
            "skills.source.install",
            "skills.updates.check",
            "skills.update",
            "skills.create_from_knowledge",
            "skills.rebuild",
            "skills.rebuild_status",
            "mcp.install",
            "mcp.import_local",
            "mcp.sources.providers",
            "mcp.wait_auth",
            "mcp.oauth.start",
            "command.mcp");

    private E2AConstants() {
    }
}
