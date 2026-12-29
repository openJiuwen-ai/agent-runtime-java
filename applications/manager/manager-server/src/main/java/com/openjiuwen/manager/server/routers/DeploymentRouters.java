/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.deployment.DeploymentError;
import com.openjiuwen.manager.server.core.deployment.DeploymentService;
import com.openjiuwen.manager.server.core.deployment.EnvBuilder;
import com.openjiuwen.manager.server.core.deployment.Toolkit;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.schemas.DeploymentCreateBody;
import com.openjiuwen.manager.server.schemas.DeploymentDefaultsUpdateBody;
import com.openjiuwen.manager.server.schemas.DeploymentListQuery;
import com.openjiuwen.manager.server.schemas.ResponseModel;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/routers/deployment_routers.py.
 *
 * <p>Manager-launched deployment API (admin subtree: product-plane up plus idempotent re-run upgrade, v1 only for
 * this cluster). The execution chain lives in {@code core/deployment/service.py}: create a pending task -&gt; the
 * background executor loop claims it -&gt; a subprocess runs deploy.sh (structured progress/logs persisted) -&gt;
 * the instance is auto-registered after success.
 *
 * <p>Mounted at {@code /api/v1/deployments} behind {@code require_admin} (register.py); the admin guard runs in a
 * {@link ModelAttribute} method before body binding, so 401/403 win over 422 as in FastAPI. The literal
 * {@code /defaults} and {@code /manager-namespace} routes take precedence over {@code /{deployment_id}}.
 * {@code HTTPException(status, detail)} is raised as {@link ResponseStatusException}, rendered as
 * {@code {"detail": ...}} by the app-wide exception advice.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/deployments")
public class DeploymentRouters {
    /** Request attribute holding the admin user id resolved by the guard. */
    static final String ADMIN_USER_ID_ATTR = "com.openjiuwen.manager.server.routers.DeploymentRouters.adminUserId";

    private static final String TASK_NOT_FOUND = "任务不存在";

    private final AuthGuards authGuards;
    private final DeploymentService service;
    private final Toolkit toolkit;
    private final Settings settings;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param service deployment task service
     * @param toolkit tool tree helper
     * @param settings manager settings
     */
    public DeploymentRouters(AuthGuards authGuards, DeploymentService service, Toolkit toolkit, Settings settings) {
        this.authGuards = authGuards;
        this.service = service;
        this.toolkit = toolkit;
        this.settings = settings;
    }

    /**
     * Admin guard of the subtree ({@code Depends(require_admin)} in register.py); also exposes the admin user id
     * to handlers that take {@code AdminUser}.
     *
     * @param authorization {@code Authorization} header
     * @param request current request
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        var user = authGuards.getCurrentUser(authorization);
        var admin = authGuards.requireAdmin(authGuards.requireManagerSurface(user));
        String userId = admin == null || admin.userId() == null ? "" : String.valueOf(admin.userId());
        request.setAttribute(ADMIN_USER_ID_ATTR, userId);
    }

    /**
     * This manager's deployment namespace (from env {@code NAMESPACE}; prefills the new-cluster wizard).
     *
     * @return {@code {namespace}} (null when unset)
     */
    @GetMapping("/manager-namespace")
    public ResponseModel<Object> getManagerNamespace() {
        String namespace = settings.namespace() == null ? "" : settings.namespace().strip();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("namespace", namespace.isEmpty() ? null : namespace);
        return ok(data);
    }

    /**
     * Default deployment parameters (passwords masked; manager-plane component images are hidden because the
     * deploy feature only deploys the product plane) plus tool version and availability.
     *
     * @return defaults view
     */
    @GetMapping("/defaults")
    public ResponseModel<Object> getDeploymentDefaults() {
        Toolkit.ToolAvailability availability = toolkit.checkToolAvailable();
        Map<String, String> defaults = service.getDefaults();
        Map<String, String> visible = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : defaults.entrySet()) {
            if (!EnvBuilder.MANAGER_PLANE_ENV_KEYS.contains(entry.getKey())) {
                visible.put(entry.getKey(), entry.getValue());
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("env", EnvBuilder.maskSensitiveEnv(visible));
        data.put("tool_version", toolkit.readToolVersion());
        data.put("deploy_enabled", settings.deployEnabled());
        data.put("available", availability.available());
        data.put("unavailable_reason", availability.reason());
        return ok(data);
    }

    /**
     * Updates the default deployment parameters (allow-listed keys; masked values echoed back are ignored).
     *
     * @param body update body
     * @param adminUserId admin user id set by the guard
     * @return masked stored defaults
     */
    @PutMapping("/defaults")
    public ResponseModel<Object> updateDeploymentDefaults(@Valid @RequestBody DeploymentDefaultsUpdateBody body,
            @RequestAttribute(ADMIN_USER_ID_ATTR) String adminUserId) {
        Map<String, String> merged;
        try {
            merged = service.updateDefaults(body.env(), adminUserId);
        } catch (IllegalArgumentException exc) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("env", EnvBuilder.maskSensitiveEnv(merged));
        return ok(data);
    }

    /**
     * Creates a deployment task (one active task per namespace; 409 conflict / 503 feature unavailable).
     *
     * @param body create body
     * @param adminUserId admin user id set by the guard
     * @return {@code {deployment_id, status}}
     */
    @PostMapping("/")
    public ResponseModel<Object> createDeployment(@Valid @RequestBody DeploymentCreateBody body,
            @RequestAttribute(ADMIN_USER_ID_ATTR) String adminUserId) {
        Map<String, Object> data;
        try {
            data = service.createTask(body, adminUserId);
        } catch (DeploymentError exc) {
            throw new ResponseStatusException(HttpStatus.valueOf(exc.getStatusCode()),
                    String.valueOf(exc.getMessage()), exc);
        } catch (IllegalArgumentException exc) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.valueOf(exc.getMessage()), exc);
        }
        return ok(data);
    }

    /**
     * Lists deployment tasks.
     *
     * @param query list query ({@code page}, {@code page_size}, {@code status}, {@code namespace},
     *     {@code search})
     * @return {@code {items, total, page, page_size}}
     */
    @GetMapping("/")
    public ResponseModel<Object> listDeployments(@Valid @ModelAttribute DeploymentListQuery query) {
        return ok(service.listTasks(query));
    }

    /**
     * Reads one deployment task.
     *
     * @param deploymentId task id
     * @return task detail
     */
    @GetMapping("/{deployment_id}")
    public ResponseModel<Object> getDeployment(@PathVariable("deployment_id") String deploymentId) {
        Map<String, Object> task = service.getTask(deploymentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, TASK_NOT_FOUND));
        return ok(task);
    }

    /**
     * Incrementally fetches task logs ({@code after_seq} cursor).
     *
     * @param deploymentId task id
     * @param afterSeq cursor, &gt;= 0
     * @param limit maximum lines, 1..2000
     * @return {@code {items, last_seq, truncated}}
     */
    @GetMapping("/{deployment_id}/logs")
    public ResponseModel<Object> getDeploymentLogs(@PathVariable("deployment_id") String deploymentId,
            @RequestParam(value = "after_seq", defaultValue = "0") @Min(0) int afterSeq,
            @RequestParam(value = "limit", defaultValue = "500") @Min(1) @Max(2000) int limit) {
        Map<String, Object> data = service.listLogs(deploymentId, afterSeq, limit)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, TASK_NOT_FOUND));
        return ok(data);
    }

    /**
     * Cancels a task (running -&gt; request flag, the runner sends SIGTERM to the process group; 409 when already
     * terminal).
     *
     * @param deploymentId task id
     * @return {@code {deployment_id, status}}
     */
    @PostMapping("/{deployment_id}/cancel")
    public ResponseModel<Object> cancelDeployment(@PathVariable("deployment_id") String deploymentId) {
        try {
            return ok(service.requestCancel(deploymentId));
        } catch (DeploymentError exc) {
            throw new ResponseStatusException(HttpStatus.valueOf(exc.getStatusCode()),
                    String.valueOf(exc.getMessage()), exc);
        }
    }

    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }
}
