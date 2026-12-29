/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.instanceresource.InstanceAgentResourceService;
import com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceService;
import com.openjiuwen.manager.server.infrastructure.ClusterId;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.manager.server.schemas.CreateInstanceAgentResourceBody;
import com.openjiuwen.manager.server.schemas.CreateInstanceServiceResourceBody;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.UpdateInstanceAgentResourceBody;
import com.openjiuwen.manager.server.schemas.UpdateInstanceServiceResourceBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Port of manager_server/routers/instance_resource_routers.py.
 *
 * <p>Instance resource API: {@code instance_agent_resource} and {@code instance_service_resource}. Python mounts
 * {@code instance_resource_router} without a prefix inside the admin subtree under {@code /api/v1}
 * ({@code get_current_user} + {@code require_admin}, see manager_server/routers/register.py). The admin guard runs
 * in a {@link ModelAttribute} method, which Spring MVC invokes before request bodies are bound and validated, so
 * 401/403 win over 422 as in FastAPI.
 *
 * <p>{@code HTTPException(status, detail)} is raised as {@link ResponseStatusException}; the app-wide exception
 * advice renders it as {@code {"detail": ...}}. {@link AppError} propagates unchanged and is localised by the
 * global handler.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class InstanceResourceRouters {
    private static final String AGENT_RESOURCES = "/instances/{cluster_id}/agent-resources";

    private static final String SERVICE_RESOURCES = "/instances/{cluster_id}/service-resources";

    private final AuthGuards authGuards;

    private final DbHandler handler;

    private final ClusterId clusterIds;

    private final InstanceAgentResourceService agentResources;

    private final InstanceServiceResourceService serviceResources;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param handler database handler (Python {@code get_db_handler})
     * @param clusterIds cluster id validation
     * @param agentResources instance agent resource service
     * @param serviceResources instance service resource service
     */
    public InstanceResourceRouters(AuthGuards authGuards, DbHandler handler, ClusterId clusterIds,
            InstanceAgentResourceService agentResources, InstanceServiceResourceService serviceResources) {
        this.authGuards = authGuards;
        this.handler = handler;
        this.clusterIds = clusterIds;
        this.agentResources = agentResources;
        this.serviceResources = serviceResources;
    }

    /**
     * Admin guard of the subtree ({@code Depends(require_admin)} in register.py).
     *
     * @param authorization {@code Authorization} header
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization) {
        var user = authGuards.getCurrentUser(authorization);
        authGuards.requireAdmin(authGuards.requireManagerSurface(user));
    }

    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    /** Python {@code _jid}: validates the cluster id, unknown ids become HTTP 404. */
    private String jid(String clusterId) {
        try {
            return clusterIds.validateClusterId(handler, clusterId);
        } catch (IllegalArgumentException exc) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, String.valueOf(exc.getMessage()), exc);
        }
    }

    /**
     * Python {@code _map_write_error}: {@code LookupError} becomes 404, every other {@code ValueError} 400.
     * {@link AppError} never reaches here: callers rethrow it unchanged.
     */
    private static ResponseStatusException mapWriteError(RuntimeException exc) {
        if (exc instanceof NoSuchElementException) {
            return new ResponseStatusException(HttpStatus.NOT_FOUND, String.valueOf(exc.getMessage()), exc);
        }
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
    }

    private static Map<String, Object> itemsOf(List<Map<String, Object>> items) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        return data;
    }

    private static Map<String, Object> removed() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("removed", Boolean.TRUE);
        return data;
    }

    /** Python {@code bool} field with default {@code True}: only an explicit false disables. */
    private static boolean enabledOf(Boolean enabled) {
        return !Boolean.FALSE.equals(enabled);
    }

    /** Python {@code int} field with default {@code 0}; the schema already bounds it to INT32. */
    private static int priorityOf(Long priority) {
        return priority == null ? 0 : Math.toIntExact(priority);
    }

    /**
     * Lists the agent resources of an instance.
     *
     * @param clusterId instance id
     * @param page page number (&gt;= 1)
     * @param pageSize page size (1..200)
     * @param search optional keyword (max 256 characters)
     * @param enabled optional enabled filter
     * @param sortBy sort field: resource_id, resource_name, template_name, granted_by, expires_at, enabled,
     *     updated_at
     * @param sortOrder sort direction: asc, desc
     * @return {@code {items, total, page, page_size}}
     */
    @GetMapping(AGENT_RESOURCES)
    public ResponseModel<Object> listInstanceAgentResources(
            @PathVariable("cluster_id") String clusterId,
            @RequestParam(value = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(value = "page_size", defaultValue = "20") @Min(1) @Max(200) int pageSize,
            @RequestParam(value = "search", required = false) @Size(max = 256) String search,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "sort_by", required = false) String sortBy,
            @RequestParam(value = "sort_order", required = false) String sortOrder) {
        String jid = jid(clusterId);
        Map<String, Object> result = agentResources.listInstanceAgentResources(jid, page, pageSize, search,
                enabled, sortBy, sortOrder);
        return ok(new LinkedHashMap<>(result));
    }

    /**
     * Creates an agent resource on an instance.
     *
     * @param clusterId instance id
     * @param body request body
     * @return {@code {items}}: the grants of the template on the instance
     */
    @PostMapping(AGENT_RESOURCES)
    public ResponseModel<Object> createInstanceAgentResource(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody CreateInstanceAgentResourceBody body) {
        String jid = jid(clusterId);
        try {
            List<Map<String, Object>> items = agentResources.createResource(jid, body.refTemplateId(),
                    body.matchExprs(), body.resourceId(), body.resourceName(), body.resourceDesc(), null,
                    enabledOf(body.enabled()), body.expiresAt(), body.data());
            return ok(itemsOf(items));
        } catch (AppError exc) {
            throw exc;
        } catch (IllegalArgumentException | NoSuchElementException exc) {
            throw mapWriteError(exc);
        }
    }

    /**
     * Overwrites an agent resource by {@code resource_id} (template may be rebound).
     *
     * @param clusterId instance id
     * @param resourceId resource id
     * @param body request body
     * @return {@code {items}}: the grants of the template on the instance
     */
    @PatchMapping(AGENT_RESOURCES + "/{resource_id}")
    public ResponseModel<Object> updateInstanceAgentResource(@PathVariable("cluster_id") String clusterId,
            @PathVariable("resource_id") String resourceId,
            @Valid @RequestBody UpdateInstanceAgentResourceBody body) {
        String jid = jid(clusterId);
        try {
            List<Map<String, Object>> items = agentResources.updateResource(jid, resourceId, body.matchExprs(),
                    body.refTemplateId(), body.resourceName(), body.resourceDesc(), null,
                    enabledOf(body.enabled()), body.expiresAt(), body.data());
            return ok(itemsOf(items));
        } catch (AppError exc) {
            throw exc;
        } catch (IllegalArgumentException | NoSuchElementException exc) {
            throw mapWriteError(exc);
        }
    }

    /**
     * Removes an agent resource from an instance.
     *
     * @param clusterId instance id
     * @param resourceId resource id
     * @return {@code {removed: true}}
     * @throws AppError {@code instance_agent_resource_not_found} (404) when nothing was removed
     */
    @DeleteMapping(AGENT_RESOURCES + "/{resource_id}")
    public ResponseModel<Object> removeInstanceAgentResource(@PathVariable("cluster_id") String clusterId,
            @PathVariable("resource_id") String resourceId) {
        String jid = jid(clusterId);
        boolean removed = agentResources.removeResource(jid, resourceId);
        if (!removed) {
            throw new AppError(ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, 404, Map.of("resource_id", resourceId));
        }
        return ok(removed());
    }

    /**
     * Lists the service resources of an instance.
     *
     * @param clusterId instance id
     * @param page page number (&gt;= 1)
     * @param pageSize page size (1..200)
     * @param search optional keyword (max 256 characters)
     * @param enabled optional enabled filter
     * @param sortBy sort field: resource_id, resource_name, template_name, priority, granted_by, expires_at,
     *     enabled, updated_at
     * @param sortOrder sort direction: asc, desc
     * @return {@code {items, total, page, page_size}}
     */
    @GetMapping(SERVICE_RESOURCES)
    public ResponseModel<Object> listInstanceServiceResources(
            @PathVariable("cluster_id") String clusterId,
            @RequestParam(value = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(value = "page_size", defaultValue = "20") @Min(1) @Max(200) int pageSize,
            @RequestParam(value = "search", required = false) @Size(max = 256) String search,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "sort_by", required = false) String sortBy,
            @RequestParam(value = "sort_order", required = false) String sortOrder) {
        String jid = jid(clusterId);
        Map<String, Object> result = serviceResources.listInstanceResources(jid, page, pageSize, search, enabled,
                sortBy, sortOrder);
        return ok(new LinkedHashMap<>(result));
    }

    /**
     * Creates a service resource on an instance.
     *
     * @param clusterId instance id
     * @param body request body
     * @return {@code {items}}
     */
    @PostMapping(SERVICE_RESOURCES)
    public ResponseModel<Object> createInstanceServiceResource(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody CreateInstanceServiceResourceBody body) {
        String jid = jid(clusterId);
        try {
            List<Map<String, Object>> items = serviceResources.createResource(jid, body.refTemplateId(),
                    body.matchExprs(), body.resourceId(), body.resourceName(), body.resourceDesc(),
                    priorityOf(body.priority()), null, enabledOf(body.enabled()), body.expiresAt(), body.data());
            return ok(itemsOf(items));
        } catch (AppError exc) {
            throw exc;
        } catch (IllegalArgumentException | NoSuchElementException exc) {
            throw mapWriteError(exc);
        }
    }

    /**
     * Overwrites a service resource by {@code resource_id} (template may be rebound).
     *
     * @param clusterId instance id
     * @param resourceId resource id
     * @param body request body
     * @return {@code {items}}
     */
    @PatchMapping(SERVICE_RESOURCES + "/{resource_id}")
    public ResponseModel<Object> updateInstanceServiceResource(@PathVariable("cluster_id") String clusterId,
            @PathVariable("resource_id") String resourceId,
            @Valid @RequestBody UpdateInstanceServiceResourceBody body) {
        String jid = jid(clusterId);
        try {
            List<Map<String, Object>> items = serviceResources.updateResource(jid, resourceId, body.matchExprs(),
                    body.refTemplateId(), body.resourceName(), body.resourceDesc(), priorityOf(body.priority()),
                    null, enabledOf(body.enabled()), body.expiresAt(), body.data());
            return ok(itemsOf(items));
        } catch (AppError exc) {
            throw exc;
        } catch (IllegalArgumentException | NoSuchElementException exc) {
            throw mapWriteError(exc);
        }
    }

    /**
     * Removes a service resource from an instance.
     *
     * @param clusterId instance id
     * @param resourceId resource id
     * @return {@code {removed: true}}
     * @throws AppError {@code instance_service_resource_not_found} (404) when nothing was removed
     */
    @DeleteMapping(SERVICE_RESOURCES + "/{resource_id}")
    public ResponseModel<Object> removeInstanceServiceResource(@PathVariable("cluster_id") String clusterId,
            @PathVariable("resource_id") String resourceId) {
        String jid = jid(clusterId);
        boolean removed;
        try {
            removed = serviceResources.removeResource(jid, resourceId);
        } catch (AppError exc) {
            throw exc;
        } catch (IllegalArgumentException exc) {
            // Python catches (AppError, ValueError) only here: LookupError propagates.
            throw mapWriteError(exc);
        }
        if (!removed) {
            throw new AppError(ErrorCodes.INSTANCE_SERVICE_RESOURCE_NOT_FOUND, 404,
                    Map.of("resource_id", resourceId));
        }
        return ok(removed());
    }
}
