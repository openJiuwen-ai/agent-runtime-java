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
 * <p>Python model {@code ServiceConfigContainerCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param containerId Python field {@code container_id: str} (required).
 * @param name Python field {@code name: str} (default {@code 'agent'}).
 * @param image Python field {@code image: str} (required).
 * @param imagePullPolicy Python field {@code image_pull_policy: str} (default {@code 'IfNotPresent'}).
 * @param ports Python field {@code ports: list[dict[str, Any]] | None}.
 * @param env Python field {@code env: list[dict[str, Any]] | None}.
 * @param envFrom Python field {@code env_from: list[dict[str, Any]] | None}.
 * @param resources Python field {@code resources: dict[str, Any] | None}.
 * @param volumeMounts Python field {@code volume_mounts: list[dict[str, Any]] | None}.
 * @param securityContext Python field {@code security_context: dict[str, Any] | None}.
 * @param command Python field {@code command: list[str] | None}.
 * @param args Python field {@code args: list[str] | None}.
 * @param readinessProbe Python field {@code readiness_probe: dict[str, Any] | None}.
 * @param restartPolicy Python field {@code restart_policy: CONTAINER_RESTART_POLICY_LITERAL | None} (default {@code
 *     'Always'}).
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ServiceConfigContainerCreateBody(
    String templateName,
    String description,
    String containerId,
    String name,
    String image,
    String imagePullPolicy,
    List<Map<String, Object>> ports,
    List<Map<String, Object>> env,
    List<Map<String, Object>> envFrom,
    Map<String, Object> resources,
    List<Map<String, Object>> volumeMounts,
    Map<String, Object> securityContext,
    List<String> command,
    List<String> args,
    Map<String, Object> readinessProbe,
    String restartPolicy,
    boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "container_id", "name", "image", "image_pull_policy", "ports", "env",
        "env_from", "resources", "volume_mounts", "security_context", "command", "args", "readiness_probe",
        "restart_policy", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_CONTAINER_ID = Spec.str().minLen(1).maxLen(100);
    private static final Spec S_NAME = Spec.str().maxLen(128);
    private static final Spec S_IMAGE = Spec.str().minLen(1).maxLen(512);
    private static final Spec S_IMAGE_PULL_POLICY = Spec.str().maxLen(64);
    private static final Spec S_PORTS = Spec.list(Spec.dict(null)).nullable();
    private static final Spec S_ENV = Spec.list(Spec.dict(null)).nullable();
    private static final Spec S_ENV_FROM = Spec.list(Spec.dict(null)).nullable();
    private static final Spec S_RESOURCES = Spec.dict(null).nullable();
    private static final Spec S_VOLUME_MOUNTS = Spec.list(Spec.dict(null)).nullable();
    private static final Spec S_SECURITY_CONTEXT = Spec.dict(null).nullable();
    private static final Spec S_COMMAND = Spec.list(Spec.str()).nullable();
    private static final Spec S_ARGS = Spec.list(Spec.str()).nullable();
    private static final Spec S_READINESS_PROBE = Spec.dict(null).nullable();
    private static final Spec S_RESTART_POLICY =
        Spec.literal(TemplateSchemas.CONTAINER_RESTART_POLICY_LITERAL).nullable();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ServiceConfigContainerCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param containerId Python {@code container_id}
     * @param name Python {@code name}
     * @param image Python {@code image}
     * @param imagePullPolicy Python {@code image_pull_policy}
     * @param ports Python {@code ports}
     * @param env Python {@code env}
     * @param envFrom Python {@code env_from}
     * @param resources Python {@code resources}
     * @param volumeMounts Python {@code volume_mounts}
     * @param securityContext Python {@code security_context}
     * @param command Python {@code command}
     * @param args Python {@code args}
     * @param readinessProbe Python {@code readiness_probe}
     * @param restartPolicy Python {@code restart_policy}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public ServiceConfigContainerCreateBody(
        String templateName, String description, String containerId, String name, String image, String imagePullPolicy,
        List<Map<String, Object>> ports, List<Map<String, Object>> env, List<Map<String, Object>> envFrom,
        Map<String, Object> resources, List<Map<String, Object>> volumeMounts, Map<String, Object> securityContext,
        List<String> command, List<String> args, Map<String, Object> readinessProbe, String restartPolicy,
        boolean enabled, Map<String, Object> data) {
        this(
            templateName, description, containerId, name, image, imagePullPolicy, ports, env, envFrom, resources,
            volumeMounts, securityContext, command, args, readinessProbe, restartPolicy, enabled, data, null);
    }

    /**
     * Python {@code ServiceConfigContainerCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ServiceConfigContainerCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ServiceConfigContainerCreateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String containerId = p.field("container_id", S_CONTAINER_ID, true, null);
        String name = p.field("name", S_NAME, false, () -> "agent");
        String image = p.field("image", S_IMAGE, true, null);
        String imagePullPolicy = p.field("image_pull_policy", S_IMAGE_PULL_POLICY, false, () -> "IfNotPresent");
        List<Map<String, Object>> ports = p.field("ports", S_PORTS, false, null);
        List<Map<String, Object>> env = p.field("env", S_ENV, false, null);
        List<Map<String, Object>> envFrom = p.field("env_from", S_ENV_FROM, false, null);
        Map<String, Object> resources = p.field("resources", S_RESOURCES, false, null);
        List<Map<String, Object>> volumeMounts = p.field("volume_mounts", S_VOLUME_MOUNTS, false, null);
        Map<String, Object> securityContext = p.field("security_context", S_SECURITY_CONTEXT, false, null);
        List<String> command = p.field("command", S_COMMAND, false, null);
        List<String> args = p.field("args", S_ARGS, false, null);
        Map<String, Object> readinessProbe = p.field("readiness_probe", S_READINESS_PROBE, false, null);
        String restartPolicy = p.field("restart_policy", S_RESTART_POLICY, false, () -> "Always");
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        ServiceConfigContainerCreateBody value = new ServiceConfigContainerCreateBody(
            templateName, description, containerId, name, image, imagePullPolicy, ports, env, envFrom, resources,
            volumeMounts, securityContext, command, args, readinessProbe, restartPolicy, enabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "container_id", containerId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "name", name, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "image", image, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "image_pull_policy", imagePullPolicy, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "ports", ports, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "env", env, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "env_from", envFrom, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "resources", resources, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "volume_mounts", volumeMounts, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "security_context", securityContext, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "command", command, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "args", args, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "readiness_probe", readinessProbe, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "restart_policy", restartPolicy, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
