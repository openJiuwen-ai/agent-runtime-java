/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.openjiuwen.manager.server.schemas.TemplateSchemaParser.Spec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/template_schemas.py.
 *
 * <p>Python model {@code ServiceConfigTemplateOut(BaseModel)}.
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param id Python field {@code id: int} (required).
 * @param templateId Python field {@code template_id: str} (required).
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None} (required).
 * @param namespace Python field {@code namespace: str} (required).
 * @param nodeName Python field {@code node_name: str | None} (required).
 * @param fsGroup Python field {@code fs_group: int | None} (required).
 * @param podName Python field {@code pod_name: str} (required).
 * @param ssePath Python field {@code sse_path: str} (required).
 * @param kubeconfig Python field {@code kubeconfig: str | None} (required).
 * @param readyTimeout Python field {@code ready_timeout: int} (required).
 * @param readyPollInterval Python field {@code ready_poll_interval: int} (required).
 * @param mainContainerId Python field {@code main_container_id: str | None} (required).
 * @param sidecarContainerIds Python field {@code sidecar_container_ids: list[str] | None} (required).
 * @param initSidecarContainerIds Python field {@code init_sidecar_container_ids: list[str] | None}.
 * @param volumes Python field {@code volumes: list[dict[str, Any]] | None} (required).
 * @param podLabels Python field {@code pod_labels: dict[str, str] | None}.
 * @param mainImage Python field {@code main_image: str | None}.
 * @param boundContainers Python field {@code bound_containers: list[ServiceConfigContainerBrief] | None}. Binding
 *     projection: the main binding first, then sidecars; unresolved references are left out.
 * @param minIdlePods Python field {@code min_idle_pods: int} (required).
 * @param podConcurrency Python field {@code pod_concurrency: int} (required).
 * @param podTtl Python field {@code pod_ttl: int} (required).
 * @param messageTimeout Python field {@code message_timeout: int} (required).
 * @param scopeConcurrency Python field {@code scope_concurrency: int} (required).
 * @param sessionTtl Python field {@code session_ttl: int} (required).
 * @param periodicRefreshEnabled Python field {@code periodic_refresh_enabled: bool} (default {@code false}).
 * @param periodicRefreshTimes Python field {@code periodic_refresh_times: list[str] | None}.
 * @param periodicRefreshTimezone Python field {@code periodic_refresh_timezone: str} (default {@code
 *     'Asia/Shanghai'}).
 * @param enabled Python field {@code enabled: bool} (required).
 * @param data Python field {@code data: dict[str, Any] | None} (required).
 * @param createdAt Python field {@code created_at: str | None} (required).
 * @param updatedAt Python field {@code updated_at: str | None} (required).
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ServiceConfigTemplateOut(
    long id,
    String templateId,
    String templateName,
    String description,
    String namespace,
    String nodeName,
    Integer fsGroup,
    String podName,
    String ssePath,
    String kubeconfig,
    int readyTimeout,
    int readyPollInterval,
    String mainContainerId,
    List<String> sidecarContainerIds,
    List<String> initSidecarContainerIds,
    List<Map<String, Object>> volumes,
    Map<String, String> podLabels,
    String mainImage,
    List<ServiceConfigContainerBrief> boundContainers,
    int minIdlePods,
    int podConcurrency,
    int podTtl,
    int messageTimeout,
    int scopeConcurrency,
    int sessionTtl,
    boolean periodicRefreshEnabled,
    List<String> periodicRefreshTimes,
    String periodicRefreshTimezone,
    boolean enabled,
    Map<String, Object> data,
    String createdAt,
    String updatedAt) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "id", "template_id", "template_name", "description", "namespace", "node_name", "fs_group", "pod_name",
        "sse_path", "kubeconfig", "ready_timeout", "ready_poll_interval", "main_container_id", "sidecar_container_ids",
        "init_sidecar_container_ids", "volumes", "pod_labels", "main_image", "bound_containers", "min_idle_pods",
        "pod_concurrency", "pod_ttl", "message_timeout", "scope_concurrency", "session_ttl",
        "periodic_refresh_enabled", "periodic_refresh_times", "periodic_refresh_timezone", "enabled", "data",
        "created_at", "updated_at");

    private static final Spec S_ID = Spec.longInt();
    private static final Spec S_TEMPLATE_ID = Spec.str();
    private static final Spec S_TEMPLATE_NAME = Spec.str();
    private static final Spec S_DESCRIPTION = Spec.str().nullable();
    private static final Spec S_NAMESPACE = Spec.str();
    private static final Spec S_NODE_NAME = Spec.str().nullable();
    private static final Spec S_FS_GROUP = Spec.integer().nullable();
    private static final Spec S_POD_NAME = Spec.str();
    private static final Spec S_SSE_PATH = Spec.str();
    private static final Spec S_KUBECONFIG = Spec.str().nullable();
    private static final Spec S_READY_TIMEOUT = Spec.integer();
    private static final Spec S_READY_POLL_INTERVAL = Spec.integer();
    private static final Spec S_MAIN_CONTAINER_ID = Spec.str().nullable();
    private static final Spec S_SIDECAR_CONTAINER_IDS = Spec.list(Spec.str()).nullable();
    private static final Spec S_INIT_SIDECAR_CONTAINER_IDS = Spec.list(Spec.str()).nullable();
    private static final Spec S_VOLUMES = Spec.list(Spec.dict(null)).nullable();
    private static final Spec S_POD_LABELS = Spec.dict(Spec.str()).nullable();
    private static final Spec S_MAIN_IMAGE = Spec.str().nullable();
    private static final Spec S_BOUND_CONTAINERS =
        Spec.list(Spec.model(ServiceConfigContainerBrief.class, ServiceConfigContainerBrief::modelValidate)).nullable();
    private static final Spec S_MIN_IDLE_PODS = Spec.integer();
    private static final Spec S_POD_CONCURRENCY = Spec.integer();
    private static final Spec S_POD_TTL = Spec.integer();
    private static final Spec S_MESSAGE_TIMEOUT = Spec.integer();
    private static final Spec S_SCOPE_CONCURRENCY = Spec.integer();
    private static final Spec S_SESSION_TTL = Spec.integer();
    private static final Spec S_PERIODIC_REFRESH_ENABLED = Spec.bool();
    private static final Spec S_PERIODIC_REFRESH_TIMES = Spec.list(Spec.str()).nullable();
    private static final Spec S_PERIODIC_REFRESH_TIMEZONE = Spec.str();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();
    private static final Spec S_CREATED_AT = Spec.str().nullable();
    private static final Spec S_UPDATED_AT = Spec.str().nullable();

    /**
     * Python {@code ServiceConfigTemplateOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ServiceConfigTemplateOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "ServiceConfigTemplateOut", FIELDS, false, false);
        Long id = p.field("id", S_ID, true, null);
        String templateId = p.field("template_id", S_TEMPLATE_ID, true, null);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, true, null);
        String namespace = p.field("namespace", S_NAMESPACE, true, null);
        String nodeName = p.field("node_name", S_NODE_NAME, true, null);
        Integer fsGroup = p.field("fs_group", S_FS_GROUP, true, null);
        String podName = p.field("pod_name", S_POD_NAME, true, null);
        String ssePath = p.field("sse_path", S_SSE_PATH, true, null);
        String kubeconfig = p.field("kubeconfig", S_KUBECONFIG, true, null);
        Integer readyTimeout = p.field("ready_timeout", S_READY_TIMEOUT, true, null);
        Integer readyPollInterval = p.field("ready_poll_interval", S_READY_POLL_INTERVAL, true, null);
        String mainContainerId = p.field("main_container_id", S_MAIN_CONTAINER_ID, true, null);
        List<String> sidecarContainerIds = p.field("sidecar_container_ids", S_SIDECAR_CONTAINER_IDS, true, null);
        List<String> initSidecarContainerIds = p.field(
            "init_sidecar_container_ids", S_INIT_SIDECAR_CONTAINER_IDS, false, null);
        List<Map<String, Object>> volumes = p.field("volumes", S_VOLUMES, true, null);
        Map<String, String> podLabels = p.field("pod_labels", S_POD_LABELS, false, null);
        String mainImage = p.field("main_image", S_MAIN_IMAGE, false, null);
        List<ServiceConfigContainerBrief> boundContainers = p.field(
            "bound_containers", S_BOUND_CONTAINERS, false, null);
        Integer minIdlePods = p.field("min_idle_pods", S_MIN_IDLE_PODS, true, null);
        Integer podConcurrency = p.field("pod_concurrency", S_POD_CONCURRENCY, true, null);
        Integer podTtl = p.field("pod_ttl", S_POD_TTL, true, null);
        Integer messageTimeout = p.field("message_timeout", S_MESSAGE_TIMEOUT, true, null);
        Integer scopeConcurrency = p.field("scope_concurrency", S_SCOPE_CONCURRENCY, true, null);
        Integer sessionTtl = p.field("session_ttl", S_SESSION_TTL, true, null);
        Boolean periodicRefreshEnabled = p.field(
            "periodic_refresh_enabled", S_PERIODIC_REFRESH_ENABLED, false, () -> false);
        List<String> periodicRefreshTimes = p.field("periodic_refresh_times", S_PERIODIC_REFRESH_TIMES, false, null);
        String periodicRefreshTimezone = p.field(
            "periodic_refresh_timezone", S_PERIODIC_REFRESH_TIMEZONE, false, () -> "Asia/Shanghai");
        Boolean enabled = p.field("enabled", S_ENABLED, true, null);
        Map<String, Object> data = p.field("data", S_DATA, true, null);
        String createdAt = p.field("created_at", S_CREATED_AT, true, null);
        String updatedAt = p.field("updated_at", S_UPDATED_AT, true, null);
        p.finish();
        ServiceConfigTemplateOut value = new ServiceConfigTemplateOut(
            id, templateId, templateName, description, namespace, nodeName, fsGroup, podName, ssePath, kubeconfig,
            readyTimeout, readyPollInterval, mainContainerId, sidecarContainerIds, initSidecarContainerIds, volumes,
            podLabels, mainImage, boundContainers, minIdlePods, podConcurrency, podTtl, messageTimeout,
            scopeConcurrency, sessionTtl, periodicRefreshEnabled, periodicRefreshTimes, periodicRefreshTimezone,
            enabled, data, createdAt, updatedAt);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<String> fieldsSet = modelFieldsSet();
        TemplateSchemaParser.dump(out, "id", id, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "template_id", templateId, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "template_name", templateName, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "namespace", namespace, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "node_name", nodeName, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "fs_group", fsGroup, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_name", podName, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sse_path", ssePath, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "kubeconfig", kubeconfig, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "ready_timeout", readyTimeout, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "ready_poll_interval", readyPollInterval, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "main_container_id", mainContainerId, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "sidecar_container_ids", sidecarContainerIds, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "init_sidecar_container_ids", initSidecarContainerIds, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "volumes", volumes, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_labels", podLabels, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "main_image", mainImage, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "bound_containers", boundContainers, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "min_idle_pods", minIdlePods, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_concurrency", podConcurrency, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_ttl", podTtl, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "message_timeout", messageTimeout, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "scope_concurrency", scopeConcurrency, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "session_ttl", sessionTtl, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "periodic_refresh_enabled", periodicRefreshEnabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "periodic_refresh_times", periodicRefreshTimes, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "periodic_refresh_timezone", periodicRefreshTimezone, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "created_at", createdAt, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "updated_at", updatedAt, fieldsSet, excludeUnset, excludeNone);
        return out;
    }

    /**
     * Every field counts as set for a response model.
     *
     * @return all declared field names
     */
    @Override
    @JsonIgnore
    public Set<String> modelFieldsSet() {
        return TemplateSchemaParser.allSet(FIELDS);
    }
}
