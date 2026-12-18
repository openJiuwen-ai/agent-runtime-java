/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.agentdefinition.AgentDefinitionExists;
import com.openjiuwen.manager.server.core.agentdefinition.AgentDefinitionService;
import com.openjiuwen.manager.server.core.agentdefinition.AgentNameDuplicated;
import com.openjiuwen.manager.server.core.agentdefinition.TemplateUnavailable;
import com.openjiuwen.manager.server.schemas.AgentDefinitionCreateBody;
import com.openjiuwen.manager.server.schemas.AgentDefinitionListQuery;
import com.openjiuwen.manager.server.schemas.AgentDefinitionRenameBody;
import com.openjiuwen.manager.server.schemas.ResponseModel;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/routers/agent_definition_routers.py.
 *
 * <p>Agent template API: list, create, rename, delete. Python mounts {@code agent_definition_router} without a
 * prefix inside the admin subtree under {@code /api/v1} ({@code get_current_user} + {@code require_admin}, see
 * manager_server/routers/register.py). The admin guard runs in a {@link ModelAttribute} method, which Spring MVC
 * invokes before request bodies are bound and validated, so 401/403 win over 422 as in FastAPI.
 *
 * <p>{@code HTTPException(status, detail=str)} is raised as {@link ResponseStatusException} and rendered by the
 * app-wide exception advice as {@code {"detail": "..."}}. {@code HTTPException} with a dict detail
 * ({@code {"code", "message"}}) is returned directly as a {@link ResponseEntity} with the body
 * {@code {"detail": {"code": ..., "message": ...}}}, exactly as FastAPI renders it.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class AgentDefinitionRouters {
    private static final String NOT_FOUND = "agent definition not found";

    private final AuthGuards authGuards;

    private final AgentDefinitionService service;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param service agent definition service
     */
    public AgentDefinitionRouters(AuthGuards authGuards, AgentDefinitionService service) {
        this.authGuards = authGuards;
        this.service = service;
    }

    /**
     * Admin subtree guard of register.py: {@code get_current_user} then {@code require_admin}
     * (which depends on {@code require_manager_surface}).
     *
     * @param authorization the {@code Authorization} header, may be absent
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization) {
        var user = authGuards.getCurrentUser(authorization);
        authGuards.requireAdmin(authGuards.requireManagerSurface(user));
    }

    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    /** Python {@code HTTPException(status_code=status, detail={"code": code, "message": message})}. */
    private static ResponseEntity<Object> codedError(HttpStatus status, String code, String message) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("message", message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", detail);
        return ResponseEntity.status(status).body(body);
    }

    /**
     * {@code GET /api/v1/agent-definitions/}.
     *
     * @param query list query (page, page_size, search, sort_by, sort_order)
     * @return {@code {items, total, page, page_size}}
     */
    @GetMapping("/agent-definitions/")
    public ResponseModel<Object> listAgentDefinitions(@Valid @ModelAttribute AgentDefinitionListQuery query) {
        return ok(service.list(query));
    }

    /**
     * {@code POST /api/v1/agent-definitions/}.
     *
     * @param body request body
     * @return the created agent template, or a 409/400 error body
     */
    @PostMapping("/agent-definitions/")
    public ResponseEntity<Object> createAgentDefinition(@Valid @RequestBody AgentDefinitionCreateBody body) {
        Map<String, Object> data;
        try {
            data = service.create(body.agentConfigTemplateId(), body.runtimeTemplateId(), body.agentName());
        } catch (AgentDefinitionExists exc) {
            return codedError(HttpStatus.CONFLICT, "agent_id_duplicated",
                    "an agent template already exists for this template pair");
        } catch (AgentNameDuplicated exc) {
            return codedError(HttpStatus.CONFLICT, "agent_name_duplicated", String.valueOf(exc.getMessage()));
        } catch (TemplateUnavailable exc) {
            return codedError(HttpStatus.BAD_REQUEST, "template_unavailable", String.valueOf(exc.getMessage()));
        } catch (IllegalArgumentException exc) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
        }
        return ResponseEntity.ok(ok(data));
    }

    /**
     * {@code PATCH /api/v1/agent-definitions/{agent_id}}.
     *
     * @param agentId agent id
     * @param body request body
     * @return the renamed agent template, or a 409 error body
     */
    @PatchMapping("/agent-definitions/{agent_id}")
    public ResponseEntity<Object> renameAgentDefinition(@PathVariable("agent_id") String agentId,
            @Valid @RequestBody AgentDefinitionRenameBody body) {
        if (body.agentName() == null || body.agentName().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "agent_name must not be empty");
        }
        Optional<Map<String, Object>> result;
        try {
            result = service.rename(agentId, body.agentName());
        } catch (AgentNameDuplicated exc) {
            return codedError(HttpStatus.CONFLICT, "agent_name_duplicated", String.valueOf(exc.getMessage()));
        }
        if (result.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return ResponseEntity.ok(ok(result.get()));
    }

    /**
     * {@code DELETE /api/v1/agent-definitions/{agent_id}}.
     *
     * @param agentId agent id
     * @return {@code {deleted: true, agent_id}}
     */
    @DeleteMapping("/agent-definitions/{agent_id}")
    public ResponseModel<Object> deleteAgentDefinition(@PathVariable("agent_id") String agentId) {
        if (!service.delete(agentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", Boolean.TRUE);
        data.put("agent_id", agentId);
        return ok(data);
    }
}
