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
import com.openjiuwen.runtime.foundation.configcontract.TemplateSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/template_schemas.py.
 *
 * <p>Python model {@code ServiceConfigTemplateUpdateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str | None}.
 * @param description Python field {@code description: str | None}.
 * @param namespace Python field {@code namespace: str | None}.
 * @param nodeName Python field {@code node_name: str | None}.
 * @param fsGroup Python field {@code fs_group: int | None}.
 * @param podName Python field {@code pod_name: str | None}.
 * @param ssePath Python field {@code sse_path: str | None}.
 * @param kubeconfig Python field {@code kubeconfig: str | None}.
 * @param readyTimeout Python field {@code ready_timeout: int | None}.
 * @param readyPollInterval Python field {@code ready_poll_interval: int | None}.
 * @param mainContainerId Python field {@code main_container_id: str | None}.
 * @param sidecarContainerIds Python field {@code sidecar_container_ids: list[str] | None}.
 * @param initSidecarContainerIds Python field {@code init_sidecar_container_ids: list[str] | None}. Init-form
 *     sidecar marker (ordered subset of sidecar_container_ids; list order = k8s initContainers start order, i.e.
 *     the "create first" order when there are several init sidecars).
 * @param volumes Python field {@code volumes: list[dict[str, Any]] | None}.
 * @param podLabels Python field {@code pod_labels: dict[str, str] | None}.
 * @param minIdlePods Python field {@code min_idle_pods: int | None}.
 * @param podConcurrency Python field {@code pod_concurrency: int | None}.
 * @param podTtl Python field {@code pod_ttl: int | None}.
 * @param messageTimeout Python field {@code message_timeout: int | None}.
 * @param scopeConcurrency Python field {@code scope_concurrency: int | None}.
 * @param sessionTtl Python field {@code session_ttl: int | None}.
 * @param periodicRefreshEnabled Python field {@code periodic_refresh_enabled: bool | None}.
 * @param periodicRefreshTimes Python field {@code periodic_refresh_times: list[str] | None}.
 * @param periodicRefreshTimezone Python field {@code periodic_refresh_timezone: str | None}.
 * @param enabled Python field {@code enabled: bool | None}.
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ServiceConfigTemplateUpdateBody(
    String templateName,
    String description,
    String namespace,
    String nodeName,
    Integer fsGroup,
    String podName,
    String ssePath,
    String kubeconfig,
    Integer readyTimeout,
    Integer readyPollInterval,
    String mainContainerId,
    List<String> sidecarContainerIds,
    List<String> initSidecarContainerIds,
    List<Map<String, Object>> volumes,
    Map<String, String> podLabels,
    Integer minIdlePods,
    Integer podConcurrency,
    Integer podTtl,
    Integer messageTimeout,
    Integer scopeConcurrency,
    Integer sessionTtl,
    Boolean periodicRefreshEnabled,
    List<String> periodicRefreshTimes,
    String periodicRefreshTimezone,
    Boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "namespace", "node_name", "fs_group", "pod_name", "sse_path", "kubeconfig",
        "ready_timeout", "ready_poll_interval", "main_container_id", "sidecar_container_ids",
        "init_sidecar_container_ids", "volumes", "pod_labels", "min_idle_pods", "pod_concurrency", "pod_ttl",
        "message_timeout", "scope_concurrency", "session_ttl", "periodic_refresh_enabled", "periodic_refresh_times",
        "periodic_refresh_timezone", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128).nullable();
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_NAMESPACE = Spec.str().maxLen(128).nullable();
    private static final Spec S_NODE_NAME = Spec.str().maxLen(128).nullable();
    private static final Spec S_FS_GROUP = Spec.integer().ge(0).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_POD_NAME = Spec.str().maxLen(128).nullable();
    private static final Spec S_SSE_PATH = Spec.str().maxLen(128).nullable();
    private static final Spec S_KUBECONFIG = Spec.str().maxLen(512).nullable();
    private static final Spec S_READY_TIMEOUT = Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_READY_POLL_INTERVAL =
        Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_MAIN_CONTAINER_ID = Spec.str().maxLen(100).nullable();
    private static final Spec S_SIDECAR_CONTAINER_IDS = Spec.list(Spec.str()).nullable();
    private static final Spec S_INIT_SIDECAR_CONTAINER_IDS = Spec.list(Spec.str()).nullable();
    private static final Spec S_VOLUMES = Spec.list(Spec.dict(null)).nullable();
    private static final Spec S_POD_LABELS = Spec.dict(Spec.str()).nullable();
    private static final Spec S_MIN_IDLE_PODS = Spec.integer().ge(0).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_POD_CONCURRENCY = Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_POD_TTL = Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_MESSAGE_TIMEOUT = Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_SCOPE_CONCURRENCY = Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_SESSION_TTL = Spec.integer().ge(1).le(TemplateSchemas.SERVICE_INT_MAX).nullable();
    private static final Spec S_PERIODIC_REFRESH_ENABLED = Spec.bool().nullable();
    private static final Spec S_PERIODIC_REFRESH_TIMES = Spec.list(Spec.str()).nullable();
    private static final Spec S_PERIODIC_REFRESH_TIMEZONE = Spec.str().maxLen(64).nullable();
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ServiceConfigTemplateUpdateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param namespace Python {@code namespace}
     * @param nodeName Python {@code node_name}
     * @param fsGroup Python {@code fs_group}
     * @param podName Python {@code pod_name}
     * @param ssePath Python {@code sse_path}
     * @param kubeconfig Python {@code kubeconfig}
     * @param readyTimeout Python {@code ready_timeout}
     * @param readyPollInterval Python {@code ready_poll_interval}
     * @param mainContainerId Python {@code main_container_id}
     * @param sidecarContainerIds Python {@code sidecar_container_ids}
     * @param initSidecarContainerIds Python {@code init_sidecar_container_ids}
     * @param volumes Python {@code volumes}
     * @param podLabels Python {@code pod_labels}
     * @param minIdlePods Python {@code min_idle_pods}
     * @param podConcurrency Python {@code pod_concurrency}
     * @param podTtl Python {@code pod_ttl}
     * @param messageTimeout Python {@code message_timeout}
     * @param scopeConcurrency Python {@code scope_concurrency}
     * @param sessionTtl Python {@code session_ttl}
     * @param periodicRefreshEnabled Python {@code periodic_refresh_enabled}
     * @param periodicRefreshTimes Python {@code periodic_refresh_times}
     * @param periodicRefreshTimezone Python {@code periodic_refresh_timezone}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public ServiceConfigTemplateUpdateBody(
        String templateName, String description, String namespace, String nodeName, Integer fsGroup, String podName,
        String ssePath, String kubeconfig, Integer readyTimeout, Integer readyPollInterval, String mainContainerId,
        List<String> sidecarContainerIds, List<String> initSidecarContainerIds, List<Map<String, Object>> volumes,
        Map<String, String> podLabels, Integer minIdlePods, Integer podConcurrency, Integer podTtl,
        Integer messageTimeout, Integer scopeConcurrency, Integer sessionTtl, Boolean periodicRefreshEnabled,
        List<String> periodicRefreshTimes, String periodicRefreshTimezone, Boolean enabled, Map<String, Object> data) {
        this(
            templateName, description, namespace, nodeName, fsGroup, podName, ssePath, kubeconfig, readyTimeout,
            readyPollInterval, mainContainerId, sidecarContainerIds, initSidecarContainerIds, volumes, podLabels,
            minIdlePods, podConcurrency, podTtl, messageTimeout, scopeConcurrency, sessionTtl, periodicRefreshEnabled,
            periodicRefreshTimes, periodicRefreshTimezone, enabled, data, null);
    }

    /**
     * Python {@code ServiceConfigTemplateUpdateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ServiceConfigTemplateUpdateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ServiceConfigTemplateUpdateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String namespace = p.field("namespace", S_NAMESPACE, false, null);
        String nodeName = p.field("node_name", S_NODE_NAME, false, null);
        Integer fsGroup = p.field("fs_group", S_FS_GROUP, false, null);
        String podName = p.field("pod_name", S_POD_NAME, false, null);
        String ssePath = p.field("sse_path", S_SSE_PATH, false, null);
        String kubeconfig = p.field("kubeconfig", S_KUBECONFIG, false, null);
        Integer readyTimeout = p.field("ready_timeout", S_READY_TIMEOUT, false, null);
        Integer readyPollInterval = p.field("ready_poll_interval", S_READY_POLL_INTERVAL, false, null);
        String mainContainerId = p.field("main_container_id", S_MAIN_CONTAINER_ID, false, null);
        List<String> sidecarContainerIds = p.field("sidecar_container_ids", S_SIDECAR_CONTAINER_IDS, false, null);
        List<String> initSidecarContainerIds = p.field(
            "init_sidecar_container_ids", S_INIT_SIDECAR_CONTAINER_IDS, false, null);
        List<Map<String, Object>> volumes = p.field("volumes", S_VOLUMES, false, null);
        Map<String, String> podLabels = p.field("pod_labels", S_POD_LABELS, false, null);
        Integer minIdlePods = p.field("min_idle_pods", S_MIN_IDLE_PODS, false, null);
        Integer podConcurrency = p.field("pod_concurrency", S_POD_CONCURRENCY, false, null);
        Integer podTtl = p.field("pod_ttl", S_POD_TTL, false, null);
        Integer messageTimeout = p.field("message_timeout", S_MESSAGE_TIMEOUT, false, null);
        Integer scopeConcurrency = p.field("scope_concurrency", S_SCOPE_CONCURRENCY, false, null);
        Integer sessionTtl = p.field("session_ttl", S_SESSION_TTL, false, null);
        Boolean periodicRefreshEnabled = p.field("periodic_refresh_enabled", S_PERIODIC_REFRESH_ENABLED, false, null);
        List<String> periodicRefreshTimes = p.field("periodic_refresh_times", S_PERIODIC_REFRESH_TIMES, false, null);
        String periodicRefreshTimezone = p.field("periodic_refresh_timezone", S_PERIODIC_REFRESH_TIMEZONE, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        ServiceConfigTemplateUpdateBody value = new ServiceConfigTemplateUpdateBody(
            templateName, description, namespace, nodeName, fsGroup, podName, ssePath, kubeconfig, readyTimeout,
            readyPollInterval, mainContainerId, sidecarContainerIds, initSidecarContainerIds, volumes, podLabels,
            minIdlePods, podConcurrency, podTtl, messageTimeout, scopeConcurrency, sessionTtl, periodicRefreshEnabled,
            periodicRefreshTimes, periodicRefreshTimezone, enabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        Map<String, String> podLabelsOut = value.podLabels();
        if (p.isSet("pod_labels")) {
            Map<String, Object> labels = new LinkedHashMap<>();
            labels.put("pod_labels", value.podLabels());
            try {
                TemplateSpec.normalizePodLabelsFields("", labels);
            } catch (IllegalArgumentException ex) {
                throw p.modelError(ex);
            }
            podLabelsOut = stringMap(labels.get("pod_labels"));
        }
        List<String> timesOut = value.periodicRefreshTimes();
        String timezoneOut = value.periodicRefreshTimezone();
        if (p.isSet("periodic_refresh_enabled") || p.isSet("periodic_refresh_times")
            || p.isSet("periodic_refresh_timezone")) {
            // Partial update: only normalise the shape of the fields given now; "enabled + times present" is checked
            // by the service layer on the merged row. Normalise with enabled=false so that changing only the
            // timezone is not rejected for empty times; enabled=true without times is rejected by the service's
            // merged_row pre-check.
            Map<String, Object> periodic = new LinkedHashMap<>();
            periodic.put("periodic_refresh_enabled", Boolean.FALSE);
            if (p.isSet("periodic_refresh_times")) {
                periodic.put("periodic_refresh_times",
                    new ArrayList<>(value.periodicRefreshTimes() == null ? List.of() : value.periodicRefreshTimes()));
            }
            if (p.isSet("periodic_refresh_timezone")) {
                periodic.put("periodic_refresh_timezone",
                    value.periodicRefreshTimezone() == null || value.periodicRefreshTimezone().isEmpty()
                        ? "Asia/Shanghai" : value.periodicRefreshTimezone());
            }
            try {
                TemplateSpec.normalizePeriodicRefreshFields("", periodic);
            } catch (IllegalArgumentException ex) {
                throw p.modelError(ex);
            }
            if (p.isSet("periodic_refresh_times")) {
                timesOut = stringList(periodic.get("periodic_refresh_times"));
            }
            if (p.isSet("periodic_refresh_timezone")) {
                timezoneOut = (String) periodic.get("periodic_refresh_timezone");
            }
        }
        value = value.withNormalized(podLabelsOut, value.periodicRefreshEnabled(), timesOut, timezoneOut,
            p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "namespace", namespace, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "node_name", nodeName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "fs_group", fsGroup, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_name", podName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sse_path", ssePath, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "kubeconfig", kubeconfig, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "ready_timeout", readyTimeout, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "ready_poll_interval", readyPollInterval, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "main_container_id", mainContainerId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "sidecar_container_ids", sidecarContainerIds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "init_sidecar_container_ids", initSidecarContainerIds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "volumes", volumes, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_labels", podLabels, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "min_idle_pods", minIdlePods, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_concurrency", podConcurrency, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pod_ttl", podTtl, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "message_timeout", messageTimeout, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "scope_concurrency", scopeConcurrency, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "session_ttl", sessionTtl, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "periodic_refresh_enabled", periodicRefreshEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "periodic_refresh_times", periodicRefreshTimes, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "periodic_refresh_timezone", periodicRefreshTimezone, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Object value) {
        return value == null ? null : new LinkedHashMap<>((Map<String, String>) value);
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        return value == null ? null : new ArrayList<>((List<String>) value);
    }

    /**
     * Copy with the normalised pod labels and periodic refresh fields.
     *
     * @param podLabels normalised pod labels
     * @param periodicRefreshEnabled enabled flag
     * @param periodicRefreshTimes normalised times
     * @param periodicRefreshTimezone timezone
     * @param fieldsSet fields set after the assignments
     * @return new instance
     */
    private ServiceConfigTemplateUpdateBody withNormalized(
        Map<String, String> podLabels, Boolean periodicRefreshEnabled, List<String> periodicRefreshTimes,
        String periodicRefreshTimezone, Set<String> fieldsSet) {
        return new ServiceConfigTemplateUpdateBody(
            templateName, description, namespace, nodeName, fsGroup, podName, ssePath, kubeconfig, readyTimeout,
            readyPollInterval, mainContainerId, sidecarContainerIds, initSidecarContainerIds, volumes, podLabels,
            minIdlePods, podConcurrency, podTtl, messageTimeout, scopeConcurrency, sessionTtl, periodicRefreshEnabled,
            periodicRefreshTimes, periodicRefreshTimezone, enabled, data, fieldsSet);
    }
}
