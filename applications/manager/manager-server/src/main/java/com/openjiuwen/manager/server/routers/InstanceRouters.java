/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.instance.ComponentStatus;
import com.openjiuwen.manager.server.core.instance.InstanceLinkBindingService;
import com.openjiuwen.manager.server.core.instance.InstanceService;
import com.openjiuwen.manager.server.core.instance.LinkBindingConflict;
import com.openjiuwen.manager.server.core.instance.PodStatusCache;
import com.openjiuwen.manager.server.schedulers.HeartbeatScanner;
import com.openjiuwen.manager.server.schemas.CreateInstanceBody;
import com.openjiuwen.manager.server.schemas.InstanceDetail;
import com.openjiuwen.manager.server.schemas.InstanceListQuery;
import com.openjiuwen.manager.server.schemas.InstanceUpdateBody;
import com.openjiuwen.manager.server.schemas.LinkBindingCreateBody;
import com.openjiuwen.manager.server.schemas.LinkBindingView;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Port of manager_server/routers/instance_routers.py.
 *
 * <p>Instance management API (paths follow design document section 4.1). Gateway / Runtime liveness is confirmed
 * by the Manager periodically probing the {@code *_config_host} health checks.
 *
 * <p>Python mounts {@code instance_router} with prefix {@code /instances} inside the admin subtree under
 * {@code /api/v1} ({@code get_current_user} + {@code require_admin}, see manager_server/routers/register.py). The
 * admin guard runs in a {@link ModelAttribute} method, which Spring MVC invokes before request bodies are bound and
 * validated, so 401/403 win over 422 as in FastAPI. The link-binding endpoints additionally declare
 * {@code AdminUser} in Python, which is the same (cached) dependency.
 *
 * <p>{@code HTTPException(status, detail)} is raised as {@link ResponseStatusException}; the app-wide exception
 * advice renders it as {@code {"detail": ...}}.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/instances")
public class InstanceRouters {
    private static final String INSTANCE_NOT_FOUND = "instance not found";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final AuthGuards authGuards;

    private final DbHandler handler;

    private final InstanceService instanceService;

    private final InstanceLinkBindingService linkBindingService;

    private final ComponentStatus componentStatus;

    private final HeartbeatScanner heartbeatScanner;

    private final ObjectMapper objectMapper;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param handler database handler (Python {@code get_db_handler})
     * @param instanceService instance service ({@code _svc})
     * @param linkBindingService link binding service ({@code _link_svc})
     * @param componentStatus component status builder
     * @param heartbeatScanner instance health scanner
     * @param objectMapper application JSON mapper (snake_case), used for {@code model_dump()}
     */
    public InstanceRouters(AuthGuards authGuards, DbHandler handler, InstanceService instanceService,
            InstanceLinkBindingService linkBindingService, ComponentStatus componentStatus,
            HeartbeatScanner heartbeatScanner, ObjectMapper objectMapper) {
        this.authGuards = authGuards;
        this.handler = handler;
        this.instanceService = instanceService;
        this.linkBindingService = linkBindingService;
        this.componentStatus = componentStatus;
        this.heartbeatScanner = heartbeatScanner;
        this.objectMapper = objectMapper;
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

    private static ResponseStatusException http(HttpStatus status, RuntimeException exc) {
        return new ResponseStatusException(status, String.valueOf(exc.getMessage()), exc);
    }

    private static ResponseStatusException notFound(String detail) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, detail);
    }

    // ------------------------------------------------------------------ request volume helpers

    private static int requestVolumeValue(Map<?, ?> bv, String key, String legacyKey) {
        Object value = bv.get(key);
        if (value == null && legacyKey != null) {
            value = bv.get(legacyKey);
        }
        return pyInt(value);
    }

    private static int requestVolumeValue(Map<?, ?> bv, String key) {
        return requestVolumeValue(bv, key, null);
    }

    /** Python {@code int(value or 0)}. */
    private static int pyInt(Object value) {
        if (value == null || Boolean.FALSE.equals(value) || "".equals(value)) {
            return 0;
        }
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(String.valueOf(value).strip());
    }

    /**
     * {@code _normalize_request_volume}: canonical request volume keys (legacy {@code sm_*} keys accepted).
     *
     * @param bv raw request_volume dict
     * @return normalised dict
     */
    static Map<String, Object> normalizeRequestVolume(Map<?, ?> bv) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("gateway_queued", requestVolumeValue(bv, "gateway_queued"));
        out.put("gateway_running", requestVolumeValue(bv, "gateway_running"));
        out.put("service_manager_queued", requestVolumeValue(bv, "service_manager_queued", "sm_queued"));
        out.put("service_manager_routing", requestVolumeValue(bv, "service_manager_routing", "sm_routing"));
        out.put("service_manager_running", requestVolumeValue(bv, "service_manager_running", "sm_running"));
        out.put("requests_started_total", requestVolumeValue(bv, "requests_started_total"));
        out.put("requests_finished_total", requestVolumeValue(bv, "requests_finished_total"));
        out.put("pods_in_use", requestVolumeValue(bv, "pods_in_use"));
        out.put("pods_idle", requestVolumeValue(bv, "pods_idle"));
        return out;
    }

    /**
     * {@code _build_request_volume_summary}.
     *
     * @param bv normalised request_volume dict
     * @return summary dict
     */
    static Map<String, Object> buildRequestVolumeSummary(Map<?, ?> bv) {
        int queuedRequests = requestVolumeValue(bv, "gateway_queued")
                + requestVolumeValue(bv, "service_manager_queued", "sm_queued");
        int runningRequests = requestVolumeValue(bv, "service_manager_running", "sm_running");
        if (runningRequests == 0) {
            runningRequests = requestVolumeValue(bv, "gateway_running");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queued_requests", queuedRequests);
        out.put("running_requests", runningRequests);
        out.put("finished_requests", requestVolumeValue(bv, "requests_finished_total"));
        out.put("active_pods", requestVolumeValue(bv, "pods_in_use"));
        out.put("idle_pods", requestVolumeValue(bv, "pods_idle"));
        return out;
    }

    // ------------------------------------------------------------------ endpoints

    /**
     * {@code POST /instances/}: creates an instance. Python runs with {@code redirect_slashes=False}, so only the
     * trailing-slash path matches (no {@code /api/v1/instances} alias).
     *
     * @param body create body
     * @return created instance identity and status
     */
    @PostMapping("/")
    public ResponseModel<Object> createInstance(@Valid @RequestBody CreateInstanceBody body) {
        Map<String, Object> data;
        try {
            data = instanceService.create(body);
        } catch (IllegalArgumentException exc) {
            throw http(HttpStatus.BAD_REQUEST, exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /instances/}: lists instances (trailing-slash path only, like the create endpoint).
     *
     * @param query list query (page, page_size, filters, search, sort)
     * @return page of instance summaries
     */
    @GetMapping("/")
    public ResponseModel<Object> listInstances(@Valid @ModelAttribute InstanceListQuery query) {
        return ok(instanceService.listInstances(query));
    }

    /**
     * {@code POST /instances/health-probe}: immediately probes Gateway / Runtime of every instance and updates
     * online/offline.
     *
     * @return probe statistics
     */
    @PostMapping("/health-probe")
    public ResponseModel<Object> probeInstanceHealth() {
        return ok(heartbeatScanner.scanInstanceHealthOnce(handler));
    }

    /**
     * {@code PATCH /instances/{cluster_id}}: updates an instance (unset fields are left unchanged).
     *
     * @param clusterId instance ID
     * @param body update body
     * @return updated instance detail
     */
    @PatchMapping("/{cluster_id}")
    public ResponseModel<Object> updateInstance(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody InstanceUpdateBody body) {
        Optional<InstanceDetail> row;
        try {
            row = instanceService.update(clusterId, body);
        } catch (IllegalArgumentException exc) {
            throw http(HttpStatus.BAD_REQUEST, exc);
        }
        return ok(row.orElseThrow(() -> notFound(INSTANCE_NOT_FOUND)));
    }

    /**
     * {@code GET /instances/{cluster_id}}: reads an instance.
     *
     * @param clusterId instance ID
     * @return instance detail
     */
    @GetMapping("/{cluster_id}")
    public ResponseModel<Object> getInstance(@PathVariable("cluster_id") String clusterId) {
        return ok(instanceService.get(clusterId).orElseThrow(() -> notFound(INSTANCE_NOT_FOUND)));
    }

    /**
     * {@code DELETE /instances/{cluster_id}}: deletes an instance.
     *
     * @param clusterId instance ID
     * @param force reserved: forced K8s reclamation later
     * @return {@code {"deleted": true}}
     */
    @DeleteMapping("/{cluster_id}")
    public ResponseModel<Object> deleteInstance(@PathVariable("cluster_id") String clusterId,
            @RequestParam(value = "force", defaultValue = "false") boolean force) {
        // force is reserved: later wired to forced K8s reclamation.
        if (!instanceService.delete(clusterId)) {
            throw notFound(INSTANCE_NOT_FOUND);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", Boolean.TRUE);
        return ok(data);
    }

    /**
     * {@code PUT /instances/{cluster_id}/link-binding}: establishes the active Gateway / Runtime binding; an
     * identical request is idempotent.
     *
     * @param clusterId instance ID
     * @param body binding body
     * @return binding view
     */
    @PutMapping("/{cluster_id}/link-binding")
    public ResponseModel<Object> bindInstanceLink(@PathVariable("cluster_id") String clusterId,
            @Valid @RequestBody LinkBindingCreateBody body) {
        LinkBindingView binding;
        try {
            binding = linkBindingService.bind(clusterId, body);
        } catch (NoSuchElementException exc) {
            throw http(HttpStatus.NOT_FOUND, exc);
        } catch (LinkBindingConflict exc) {
            throw http(HttpStatus.CONFLICT, exc);
        }
        return ok(binding);
    }

    /**
     * {@code GET /instances/{cluster_id}/link-binding}.
     *
     * @param clusterId instance ID
     * @return binding view
     */
    @GetMapping("/{cluster_id}/link-binding")
    public ResponseModel<Object> getInstanceLinkBinding(@PathVariable("cluster_id") String clusterId) {
        return ok(linkBindingService.get(clusterId).orElseThrow(() -> notFound("link binding not found")));
    }

    /**
     * {@code DELETE /instances/{cluster_id}/link-binding}: unbinds and reports whether the data plane must rotate.
     *
     * @param clusterId instance ID
     * @param updatedBy operator (1-64 characters, default {@code system})
     * @return binding view plus {@code rotation_required}
     */
    @DeleteMapping("/{cluster_id}/link-binding")
    public ResponseModel<Object> unbindInstanceLink(@PathVariable("cluster_id") String clusterId,
            @RequestParam(value = "updated_by", required = false) @Size(min = 1, max = 64) String updatedBy) {
        // FastAPI applies the default only when the parameter is absent; an empty value fails min_length (422).
        // Spring's defaultValue would also replace an empty value, so the default is applied here instead.
        String operator = updatedBy == null ? "system" : updatedBy;
        Map.Entry<LinkBindingView, Boolean> result;
        try {
            result = linkBindingService.unbind(clusterId, operator);
        } catch (NoSuchElementException exc) {
            throw http(HttpStatus.NOT_FOUND, exc);
        } catch (LinkBindingConflict exc) {
            throw http(HttpStatus.CONFLICT, exc);
        }
        Map<String, Object> data = new LinkedHashMap<>(objectMapper.convertValue(result.getKey(), MAP_TYPE));
        data.put("rotation_required", result.getValue());
        return ok(data);
    }

    /**
     * {@code GET /instances/{cluster_id}/component-status}: component connection state plus Gateway / Runtime /
     * AgentServer pods and CPU / memory usage in the namespace.
     *
     * @param clusterId instance ID
     * @return component status
     */
    @GetMapping("/{cluster_id}/component-status")
    public ResponseModel<Object> getInstanceComponentStatus(@PathVariable("cluster_id") String clusterId) {
        return ok(componentStatus.buildComponentStatus(handler, clusterId)
                .orElseThrow(() -> notFound(INSTANCE_NOT_FOUND)));
    }

    /**
     * {@code GET /instances/{cluster_id}/pods}: pod status of a cluster instance from the latest Gateway snapshot.
     *
     * @param clusterId cluster instance ID (the gateway_id)
     * @param includeMetrics whether CPU / memory usage was requested
     * @return {@code total}, {@code running}, {@code failed}, {@code pods} plus snapshot metadata
     */
    @GetMapping("/{cluster_id}/pods")
    public ResponseModel<Object> getInstancePods(@PathVariable("cluster_id") String clusterId,
            @RequestParam(value = "include_metrics", defaultValue = "false") boolean includeMetrics) {
        InstanceDetail instance = instanceService.get(clusterId).orElseThrow(() -> notFound(INSTANCE_NOT_FOUND));

        // Read the latest pod status snapshot reported by the Gateway (empty while there is no write path).
        Optional<Map<String, Object>> snapshot = PodStatusCache.getPodStatusSnapshot(clusterId);
        Map<String, Object> podData;
        if (snapshot.isPresent()) {
            podData = new LinkedHashMap<>(snapshot.get());
        } else {
            podData = new LinkedHashMap<>();
            podData.put("source", "no_snapshot");
            podData.put("stale", Boolean.TRUE);
            podData.put("snapshot_age_seconds", null);
            podData.put("cluster_id", clusterId);
            String namespace = instance.namespace();
            podData.put("namespace", namespace == null || namespace.isEmpty() ? "default" : namespace);
            podData.put("total", 0);
            podData.put("running", 0);
            podData.put("failed", 0);
            podData.put("pods", List.of());
        }
        podData.put("include_metrics_requested", includeMetrics);
        return ok(podData);
    }

    /**
     * {@code GET /instances/{cluster_id}/request-volume}: business volume of a Gateway instance (queued / running
     * messages) from the pod status snapshot's {@code request_volume}; {@code stale=true} means the snapshot is
     * older than 90 seconds.
     *
     * @param clusterId instance ID
     * @return request volume and summary
     */
    @GetMapping("/{cluster_id}/request-volume")
    public ResponseModel<Object> getInstanceRequestVolume(@PathVariable("cluster_id") String clusterId) {
        if (instanceService.get(clusterId).isEmpty()) {
            throw notFound(INSTANCE_NOT_FOUND);
        }
        Optional<Map<String, Object>> found = PodStatusCache.getPodStatusSnapshot(clusterId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cluster_id", clusterId);
        if (found.isEmpty()) {
            data.put("snapshot_time", null);
            data.put("stale", Boolean.TRUE);
            data.put("request_volume", null);
            data.put("summary", null);
            return ok(data);
        }
        Map<String, Object> snapshot = found.get();
        Object bv = snapshot.get("request_volume");
        Object summary = null;
        if (bv instanceof Map<?, ?> raw) {
            Map<String, Object> normalized = normalizeRequestVolume(raw);
            bv = normalized;
            summary = buildRequestVolumeSummary(normalized);
        }
        data.put("snapshot_time", snapshot.get("snapshot_time"));
        data.put("snapshot_age_seconds", snapshot.get("snapshot_age_seconds"));
        data.put("stale", snapshot.getOrDefault("stale", Boolean.TRUE));
        data.put("request_volume", bv);
        data.put("summary", summary);
        return ok(data);
    }
}
