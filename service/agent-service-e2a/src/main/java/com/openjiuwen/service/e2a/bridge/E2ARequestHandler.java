/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import com.openjiuwen.service.e2a.wire.E2AConstants;

/**
 * Handles the RPCs of phase one: the eight session and chat RPCs every handler implements, the session
 * permission profile RPCs an implementation may add, the five configuration and nine project RPCs, and the
 * thirteen permission configuration RPCs of the settings page, whose default answers keep a minimal handler
 * unchanged.
 *
 * <p>Every method receives the protocol-neutral {@link E2ARequestContext}, so an implementation works for the
 * WebSocket transport and the HTTP transport alike (design D6). The dispatcher owns routing, in-flight bookkeeping
 * and the {@code METHOD_NOT_FOUND} fallback; it never calls a method of this interface for an unknown RPC.
 *
 * <p>Unary methods return a {@link HandlerResult}. Streaming methods ({@link #chat} and {@link #history}) write
 * their frames to the supplied {@link ResponseChannel} and also send the terminal frame themselves, because the
 * number and order of frames depend on the execution.
 *
 * <p>The configuration, project and permission configuration RPCs arrive only where a full instance runs: the
 * configuration and permission configuration ones only on the WebSocket transport of the personal edition, the
 * project ones on both transports. Their interface methods are defaults that answer {@code METHOD_NOT_FOUND}, so a
 * handler that implements only the session and chat RPCs keeps its previous behaviour and stays compilable. The
 * instance handler overrides all twenty-seven.
 *
 * <p>Method names follow section 5.6 of the protocol design and are provisional (open point O2).
 *
 * @since 2026-12-18
 */
public interface E2ARequestHandler {
    /**
     * Handle {@code session.create}.
     *
     * @param request the request
     * @return new session metadata with a {@code created} field, or a failure
     */
    HandlerResult createSession(E2ARequestContext request);

    /**
     * Handle {@code session.list}.
     *
     * @param request the request
     * @return {@code sessions}, {@code total}, {@code limit} and {@code offset}
     */
    HandlerResult listSessions(E2ARequestContext request);

    /**
     * Handle {@code session.get_metadata}.
     *
     * @param request the request
     * @return session metadata, or {@code SESSION_NOT_FOUND}
     */
    HandlerResult getSession(E2ARequestContext request);

    /**
     * Handle {@code session.rename}.
     *
     * @param request the request
     * @return {@code session_id} and the new {@code title}
     */
    HandlerResult renameSession(E2ARequestContext request);

    /**
     * Handle {@code session.pin}: pin or unpin a session and compact pinned orders.
     *
     * @param request the request
     * @return updated pin state, or a failure
     */
    default HandlerResult pinSession(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code session.delete}.
     *
     * @param request the request
     * @return {@code session_id}
     */
    HandlerResult deleteSession(E2ARequestContext request);

    /**
     * Handle {@code history.get}: one {@code history.message} frame per record and a closing frame with
     * {@code status=done}.
     *
     * @param request the request
     * @param channel the channel to write frames to
     */
    void history(E2ARequestContext request, ResponseChannel channel);

    /**
     * Handle {@code chat.send}. Writes the visible events of the execution and the terminal frame.
     *
     * <p>When the request carries approval {@code answers} and a matching approval is pending, the handler
     * resumes the paused execution. Otherwise it starts a new execution.
     *
     * @param request the request
     * @param channel the channel to write frames to
     */
    void chat(E2ARequestContext request, ResponseChannel channel);

    /**
     * Handle {@code chat.interrupt}.
     *
     * @param request the request
     * @return {@code accepted}, {@code session_id} and {@code cancelled}
     */
    HandlerResult interrupt(E2ARequestContext request);

    /**
     * Handle scheduled-task extension RPCs ({@code cron.job.*} and {@code heartbeat.job.*}).
     *
     * <p>The default answer is {@code METHOD_NOT_FOUND} so an AgentServer that does not wire a scheduled-task
     * module keeps its previous behaviour.</p>
     *
     * @param request the request
     * @return the scheduled-task answer, or a failure
     * @since 2026-12-22
     */
    default HandlerResult handleScheduled(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.cron.resolve_binding}: resolve a scheduled task's
     * project binding against this server's project registry.
     *
     * @param request the request carrying {@code project_id}, {@code project_dir} and {@code work_mode}
     * @return {@code project_id} and {@code work_mode}, or {@code BAD_REQUEST}/{@code NOT_FOUND}
     * @since 2026-12-24
     */
    default HandlerResult resolveCronProjectBinding(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code models.zen_entries}: the public Zen free-model rows of this server.
     *
     * @param request the request
     * @return {@code models} list, empty when the server has no Zen catalog
     * @since 2026-12-24
     */
    default HandlerResult zenEntries(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code cron.sessions.delete}: delete the persisted execution sessions of one cron job.
     *
     * @param request the request carrying {@code cron_id}
     * @return per-session results with {@code succeeded_count} and {@code failed_count}
     * @since 2026-12-24
     */
    default HandlerResult deleteCronSessions(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code history.append_record}: append a platform-written assistant record to a
     * session history (used for cron failure notes).
     *
     * @param request the request carrying {@code session_id}, {@code content} and optional metadata
     * @return {@code ok} and the session id
     * @since 2026-12-24
     */
    default HandlerResult appendHistoryRecord(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code session.permission.get}. Returns the permission profile of the session and the revision the
     * next {@link #setSessionPermission} must send.
     *
     * <p>The method reaches the AgentServer only on the WebSocket transport of the personal edition. The default
     * answer is {@code METHOD_NOT_FOUND}, the same answer the dispatcher gave before the method existed, so a
     * handler that does not override it keeps its previous behaviour.
     *
     * @param request the request
     * @return {@code permission_selection}, {@code ready} and {@code read_only}, or a failure
     * @since 2026-12-21
     */
    default HandlerResult getSessionPermission(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code session.permission.set}. Replaces the permission profile of the session when the revision
     * sent with the request is the revision the session currently has.
     *
     * <p>The method reaches the AgentServer only on the WebSocket transport of the personal edition. The default
     * answer is {@code METHOD_NOT_FOUND}, the same answer the dispatcher gave before the method existed.
     *
     * @param request the request
     * @return {@code permission_selection} with the new revision, {@code ready} and {@code read_only}, or a
     * failure such as {@code PERMISSION_CONFLICT}
     * @since 2026-12-21
     */
    default HandlerResult setSessionPermission(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code session.selection.set}. Persists the model the user picked for the session, so the next
     * {@code chat} turn resolves it instead of the session's previous model.
     *
     * <p>The default answer is {@code METHOD_NOT_FOUND}, the same answer the dispatcher gave before the method
     * existed, so a handler that does not override it keeps its previous behaviour.
     *
     * @param request the request, whose {@code model_selection} names the model
     * @return {@code model_selection} with the stored selection, or a failure
     * @since 2026-12-24
     */
    default HandlerResult setSessionSelection(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code config.get}. Returns the flat configuration table the settings page reads.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the configuration keys, or a failure such as {@code INTERNAL_ERROR}
     * @since 2026-12-21
     */
    default HandlerResult getConfig(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code config.set}. Writes the flat configuration keys the settings page sends.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying the flat configuration updates
     * @return the updated keys and whether they took effect without a restart, or a failure
     * @since 2026-12-30
     */
    default HandlerResult setConfig(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code config.save_all}. Saves a settings-page draft when the page submits
     * {@code config} instead of calling {@code config.set}.
     *
     * @param request the request carrying a configuration draft
     * @return the updated keys and whether they took effect without a restart, or a failure
     */
    default HandlerResult saveConfigAll(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code locale.get_conf}. Returns the preferred language of the user.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code preferred_language} as {@code zh} or {@code en}, or a failure
     * @since 2026-12-21
     */
    default HandlerResult getLocale(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code models.list}. Returns every model entry of {@code config.yaml} with the resolved fields the
     * settings page displays.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code models}, {@code model_groups} and {@code active_model}, or a failure
     * @since 2026-12-21
     */
    default HandlerResult listModels(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code models.get}. Returns the one entry of {@code config.yaml} the {@code model_id} names, in
     * the shape the model dialog of the settings page reads.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code model_id}
     * @return {@code model}, or {@code BAD_REQUEST} / {@code MODEL_SELECTION_NOT_FOUND}
     * @since 2026-12-22
     */
    default HandlerResult getModel(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code models.upsert}. Saves one model: the entry the {@code model_id} names is edited in place,
     * a model without a matching entry is appended.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code model}
     * @return {@code model} and the apply flags, or {@code BAD_REQUEST} / {@code INTERNAL_ERROR}
     * @since 2026-12-22
     */
    default HandlerResult upsertModel(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code config.validate_model}. Probes the model endpoint the settings page is about to save.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code ok} and {@code model_provider}, or {@code BAD_REQUEST} / {@code LLM_ERROR}
     * @since 2026-12-21
     */
    default HandlerResult validateModel(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code models.replace_all}. Rewrites {@code models.defaults} with the list the settings page
     * submitted.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code count} and {@code applied_without_restart}, or a failure
     * @since 2026-12-21
     */
    default HandlerResult replaceModels(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.list}. Returns the projects of the work mode with the two default projects last.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code projects}, or a failure
     * @since 2026-12-21
     */
    default HandlerResult listProjects(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.info}. Returns one project, generating the answer for a default project id.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the flat project fields and the {@code project} object, or {@code NOT_FOUND}
     * @since 2026-12-21
     */
    default HandlerResult getProject(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.get_sessions}. Returns the sessions that belong to the project.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code sessions} and {@code total}, or {@code NOT_FOUND}
     * @since 2026-12-21
     */
    default HandlerResult listProjectSessions(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.get_cron_sessions}. Returns the cron execution sessions that belong to the project.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code sessions} and {@code total}, or {@code NOT_FOUND}
     * @since 2026-12-25
     */
    default HandlerResult listProjectCronSessions(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.pinned_sessions}. Phase one answers with an empty list: no session carries pin
     * metadata yet.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code sessions}, empty in phase one
     * @since 2026-12-21
     */
    default HandlerResult listPinnedSessions(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.create}. Creates a project directory and registers the project.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the new project identifiers and the {@code project} object, or a failure such as
     * {@code PROJECT_DIR_MISSING} / {@code CONFLICT}
     * @since 2026-12-21
     */
    default HandlerResult createProject(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.rename}.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the renamed project, or {@code FORBIDDEN} for a default project
     * @since 2026-12-21
     */
    default HandlerResult renameProject(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.pin}.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the pinned or unpinned project, or {@code FORBIDDEN} for a default project
     * @since 2026-12-21
     */
    default HandlerResult pinProject(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.remove}. Hides the project and reports how many sessions it held.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code project_id}, {@code hidden} and {@code affected_sessions}, or {@code FORBIDDEN} for a
     * default project
     * @since 2026-12-21
     */
    default HandlerResult removeProject(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code project.restore}. Brings a removed project back.
     *
     * <p>Reaches the AgentServer on both transports. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the restored project, or {@code CONFLICT} when it is not removed
     * @since 2026-12-21
     */
    default HandlerResult restoreProject(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code memory.portal.open}. Returns the personal memory Portal launch URL.
     *
     * <p>Only the personal edition has a local Portal launcher. The default answer is
     * {@code METHOD_NOT_FOUND}, so handlers without a memory provider keep their previous behavior.
     *
     * @param request the Portal open request
     * @return {@code url} and {@code status}, or a failure such as {@code portal_unavailable}
     * @since 2026-12-30
     */
    default HandlerResult openMemoryPortal(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    // ---------- permission configuration of the settings page ----------

    /**
     * Handle {@code permissions.tools.get}. Returns the level of every tool after the three permission layers
     * are composed, without the session layer.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code tools}, or {@code INTERNAL_ERROR}
     * @since 2026-12-24
     */
    default HandlerResult getPermissionTools(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.tools.set}. Replaces the three level lists of the user layer with the levels
     * the request submits.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code tools}
     * @return {@code ok}, or {@code BAD_REQUEST}
     * @since 2026-12-24
     */
    default HandlerResult setPermissionTools(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.tools.update}. Merges one tool level into the {@code permissions} section of
     * {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code tool} and {@code level}
     * @return {@code tools}, the complete map after the update, or {@code BAD_REQUEST} / {@code INTERNAL_ERROR}
     * @since 2026-12-24
     */
    default HandlerResult updatePermissionTool(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.tools.update_user}. Sets one tool level of the user layer; at {@code ask} it
     * also revokes what was remembered for the tool.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code tool} and {@code level}
     * @return {@code tool}, {@code level}, {@code effective_level} and {@code revoked}, or {@code BAD_REQUEST}
     * @since 2026-12-24
     */
    default HandlerResult updateUserPermissionTool(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.tools.delete}. Removes one tool from the {@code permissions} section of
     * {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code tool}
     * @return {@code tools}, the complete map after the deletion, or {@code NOT_FOUND} / {@code BAD_REQUEST}
     * @since 2026-12-24
     */
    default HandlerResult deletePermissionTool(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.rules.get}. Returns the rules of the {@code permissions} section of
     * {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code rules}, or {@code INTERNAL_ERROR}
     * @since 2026-12-24
     */
    default HandlerResult getPermissionRules(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.rules.create}. Appends one rule to the {@code permissions} section of
     * {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code rule}
     * @return the stored {@code rule}, or {@code BAD_REQUEST} / {@code INTERNAL_ERROR}
     * @since 2026-12-24
     */
    default HandlerResult createPermissionRule(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.rules.update}. Merges a patch into one rule of the {@code permissions} section
     * of {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code id} and {@code patch}
     * @return the merged {@code rule}, or {@code NOT_FOUND} / {@code BAD_REQUEST}
     * @since 2026-12-24
     */
    default HandlerResult updatePermissionRule(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.rules.delete}. Removes one rule from the {@code permissions} section of
     * {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code id}
     * @return {@code ok}, or {@code NOT_FOUND} / {@code BAD_REQUEST}
     * @since 2026-12-24
     */
    default HandlerResult deletePermissionRule(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.approval_overrides.get}. Returns the approval overrides of the
     * {@code permissions} section of {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return {@code approval_overrides}, or {@code INTERNAL_ERROR}
     * @since 2026-12-24
     */
    default HandlerResult getApprovalOverrides(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.approval_overrides.delete}. Removes one approval override from the
     * {@code permissions} section of {@code config.yaml}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request carrying {@code id}
     * @return {@code ok}, or {@code NOT_FOUND} / {@code BAD_REQUEST}
     * @since 2026-12-24
     */
    default HandlerResult deleteApprovalOverride(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.policy.get}. Returns the policy view: the writable parts of the
     * {@code permissions} section of {@code config.yaml} and the read-only built-in floors.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the policy view, or {@code INVALID_PARAMS} / {@code INTERNAL_ERROR}
     * @since 2026-12-24
     */
    default HandlerResult getPermissionPolicy(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle {@code permissions.policy.set}. Replaces the submitted sections of the {@code permissions} section
     * of {@code config.yaml}: {@code tools}, {@code defaults}, {@code rules}, {@code file_guard} and
     * {@code net_guard}.
     *
     * <p>Reaches the AgentServer only on the WebSocket transport of the personal edition. The default answer is
     * {@code METHOD_NOT_FOUND}. An enterprise edition answers {@code FORBIDDEN}: its permissions come from the
     * permissions template of the gateway.
     *
     * @param request the request carrying at least one of the five writable sections
     * @return the policy view, the same shape as {@link #getPermissionPolicy}, or {@code INVALID_PARAMS} /
     * {@code BUILTIN_READONLY} / {@code FORBIDDEN}
     * @since 2026-12-24
     */
    default HandlerResult setPermissionPolicy(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle a {@code skills.*} RPC, or {@code plugin_packages.list}, which the same page of the WebUI calls.
     *
     * <p>The family has one entry point because its methods share a store; the handler selects the operation from
     * {@link E2ARequestContext#method()}. The default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the answer
     */
    default HandlerResult skills(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Handle an {@code mcp.*} RPC. The handler selects the operation from {@link E2ARequestContext#method()}. The
     * default answer is {@code METHOD_NOT_FOUND}.
     *
     * @param request the request
     * @return the answer
     */
    default HandlerResult mcp(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "Method is not implemented: " + request.method());
    }

    /**
     * Lists the entries of a workspace directory. The default answers {@code METHOD_NOT_FOUND}, the same
     * answer the dispatcher gave before the method existed.
     *
     * @param request the request, with {@code relative_path}
     * @return the directory listing
     */
    default HandlerResult workspaceTree(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "unsupported method: workspace.tree");
    }

    /**
     * Answers the space the workspace of the request uses. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code force_refresh}
     * @return {@code used_bytes}
     */
    default HandlerResult workspaceUsage(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "unsupported method: workspace.usage");
    }

    /**
     * Previews a workspace file. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code relative_path} and {@code max_bytes}
     * @return the preview
     */
    default HandlerResult workspacePreview(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "unsupported method: workspace.preview");
    }

    /**
     * Deletes workspace entries. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code relative_paths}
     * @return the per-path results and the usage after the deletion
     */
    default HandlerResult deleteWorkspaceEntries(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "unsupported method: workspace.entries.delete");
    }

    /**
     * Answers a workspace download. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code relative_path}
     * @return the content in base64
     */
    default HandlerResult downloadWorkspaceEntry(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "unsupported method: workspace.download");
    }

    /**
     * Lists the agent templates the request may see. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, whose metadata carries the granted expert packages
     * @return the cards
     */
    default HandlerResult listAgentTemplates(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "unsupported method: agent_templates.list");
    }

    /**
     * Shows one agent template. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code name}
     * @return the card
     */
    default HandlerResult showAgentTemplate(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "unsupported method: agent_templates.show");
    }

    /**
     * Lists the files of one agent template. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code name}
     * @return the file tree
     */
    default HandlerResult listAgentTemplateFiles(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "unsupported method: agent_templates.file.list");
    }

    /**
     * Reads one file of an agent template. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code name} and {@code path}
     * @return the file preview
     */
    default HandlerResult readAgentTemplateFile(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "unsupported method: agent_templates.file.read");
    }

    /**
     * Installs one agent template from the Hub. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code name} and {@code version}
     * @return the installed package id and version
     */
    default HandlerResult installAgentTemplate(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "unsupported method: agent_templates.install");
    }

    /**
     * Uninstalls one agent template. The default answers {@code METHOD_NOT_FOUND}.
     *
     * @param request the request, with {@code name}
     * @return the uninstalled package id and version
     */
    default HandlerResult uninstallAgentTemplate(E2ARequestContext request) {
        return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                "unsupported method: agent_templates.uninstall");
    }
}
