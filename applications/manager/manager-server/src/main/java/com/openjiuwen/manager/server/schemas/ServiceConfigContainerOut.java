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
 * <p>Python model {@code ServiceConfigContainerOut(BaseModel)}.
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param id Python field {@code id: int} (required).
 * @param templateId Python field {@code template_id: str} (required). The API key equals container_id (the table
 *     has no separate template_id column).
 * @param templateName Python field {@code template_name: str} (default {@code ''}).
 * @param description Python field {@code description: str | None}.
 * @param containerId Python field {@code container_id: str} (required).
 * @param name Python field {@code name: str} (required).
 * @param image Python field {@code image: str} (required).
 * @param imagePullPolicy Python field {@code image_pull_policy: str} (required).
 * @param ports Python field {@code ports: list[dict[str, Any]] | None} (required).
 * @param env Python field {@code env: list[dict[str, Any]] | None} (required).
 * @param envFrom Python field {@code env_from: list[dict[str, Any]] | None} (required).
 * @param resources Python field {@code resources: dict[str, Any] | None} (required).
 * @param volumeMounts Python field {@code volume_mounts: list[dict[str, Any]] | None} (required).
 * @param securityContext Python field {@code security_context: dict[str, Any] | None} (required).
 * @param command Python field {@code command: list[str] | None} (required).
 * @param args Python field {@code args: list[str] | None} (required).
 * @param readinessProbe Python field {@code readiness_probe: dict[str, Any] | None} (required).
 * @param restartPolicy Python field {@code restart_policy: CONTAINER_RESTART_POLICY_LITERAL | None}. Only effective
 *     when assembled as an init container (ordinary k8s containers have no per-container restartPolicy).
 * @param referenceCount Python field {@code reference_count: int} (default {@code 0}). Reference count: how many
 *     runtime templates bind it (main + sidecar, de-duplicated).
 * @param enabled Python field {@code enabled: bool} (required).
 * @param data Python field {@code data: dict[str, Any] | None} (required).
 * @param createdAt Python field {@code created_at: str | None} (required).
 * @param updatedAt Python field {@code updated_at: str | None} (required).
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ServiceConfigContainerOut(
    long id,
    String templateId,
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
    int referenceCount,
    boolean enabled,
    Map<String, Object> data,
    String createdAt,
    String updatedAt) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "id", "template_id", "template_name", "description", "container_id", "name", "image", "image_pull_policy",
        "ports", "env", "env_from", "resources", "volume_mounts", "security_context", "command", "args",
        "readiness_probe", "restart_policy", "reference_count", "enabled", "data", "created_at", "updated_at");

    private static final Spec S_ID = Spec.longInt();
    private static final Spec S_TEMPLATE_ID = Spec.str();
    private static final Spec S_TEMPLATE_NAME = Spec.str();
    private static final Spec S_DESCRIPTION = Spec.str().nullable();
    private static final Spec S_CONTAINER_ID = Spec.str();
    private static final Spec S_NAME = Spec.str();
    private static final Spec S_IMAGE = Spec.str();
    private static final Spec S_IMAGE_PULL_POLICY = Spec.str();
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
    private static final Spec S_REFERENCE_COUNT = Spec.integer();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();
    private static final Spec S_CREATED_AT = Spec.str().nullable();
    private static final Spec S_UPDATED_AT = Spec.str().nullable();

    /**
     * Python {@code ServiceConfigContainerOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ServiceConfigContainerOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "ServiceConfigContainerOut", FIELDS, false, false);
        Long id = p.field("id", S_ID, true, null);
        String templateId = p.field("template_id", S_TEMPLATE_ID, true, null);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, () -> "");
        String description = p.field("description", S_DESCRIPTION, false, null);
        String containerId = p.field("container_id", S_CONTAINER_ID, true, null);
        String name = p.field("name", S_NAME, true, null);
        String image = p.field("image", S_IMAGE, true, null);
        String imagePullPolicy = p.field("image_pull_policy", S_IMAGE_PULL_POLICY, true, null);
        List<Map<String, Object>> ports = p.field("ports", S_PORTS, true, null);
        List<Map<String, Object>> env = p.field("env", S_ENV, true, null);
        List<Map<String, Object>> envFrom = p.field("env_from", S_ENV_FROM, true, null);
        Map<String, Object> resources = p.field("resources", S_RESOURCES, true, null);
        List<Map<String, Object>> volumeMounts = p.field("volume_mounts", S_VOLUME_MOUNTS, true, null);
        Map<String, Object> securityContext = p.field("security_context", S_SECURITY_CONTEXT, true, null);
        List<String> command = p.field("command", S_COMMAND, true, null);
        List<String> args = p.field("args", S_ARGS, true, null);
        Map<String, Object> readinessProbe = p.field("readiness_probe", S_READINESS_PROBE, true, null);
        String restartPolicy = p.field("restart_policy", S_RESTART_POLICY, false, null);
        Integer referenceCount = p.field("reference_count", S_REFERENCE_COUNT, false, () -> 0);
        Boolean enabled = p.field("enabled", S_ENABLED, true, null);
        Map<String, Object> data = p.field("data", S_DATA, true, null);
        String createdAt = p.field("created_at", S_CREATED_AT, true, null);
        String updatedAt = p.field("updated_at", S_UPDATED_AT, true, null);
        p.finish();
        ServiceConfigContainerOut value = new ServiceConfigContainerOut(
            id, templateId, templateName, description, containerId, name, image, imagePullPolicy, ports, env, envFrom,
            resources, volumeMounts, securityContext, command, args, readinessProbe, restartPolicy, referenceCount,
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
        TemplateSchemaParser.dump(out, "container_id", containerId, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "name", name, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "image", image, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "image_pull_policy", imagePullPolicy, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "ports", ports, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "env", env, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "env_from", envFrom, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "resources", resources, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "volume_mounts", volumeMounts, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "security_context", securityContext, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "command", command, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "args", args, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "readiness_probe", readinessProbe, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "restart_policy", restartPolicy, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "reference_count", referenceCount, fieldsSet, excludeUnset, excludeNone);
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
