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
 * <p>Python model {@code A2AOutboundTemplateEditOut(BaseModel)}.
 *
 * Edit view of an outbound A2A template: {@link A2AOutboundTemplateOut} plus the plaintext credential (Python
 * subclass; a record cannot extend, so the parent fields are repeated in the same order).
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param id Python field {@code id: int} (required).
 * @param templateId Python field {@code template_id: str} (required).
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None} (required).
 * @param sourceUrl Python field {@code source_url: str} (required).
 * @param cardPath Python field {@code card_path: str} (required).
 * @param agentCard Python field {@code agent_card: dict[str, Any]} (required).
 * @param cardFingerprint Python field {@code card_fingerprint: str} (required).
 * @param cardRevision Python field {@code card_revision: int} (required).
 * @param selectedInterface Python field {@code selected_interface: dict[str, Any]} (required).
 * @param credentialConfigured Python field {@code credential_configured: bool} (required).
 * @param connectTimeoutSeconds Python field {@code connect_timeout_seconds: float} (required).
 * @param syncWaitSeconds Python field {@code sync_wait_seconds: float} (required).
 * @param enabled Python field {@code enabled: bool} (required).
 * @param referenceCount Python field {@code reference_count: int} (default {@code 0}).
 * @param pendingRevision Python field {@code pending_revision: dict[str, Any] | None} (required).
 * @param lastCheckedAt Python field {@code last_checked_at: str | None} (required).
 * @param lastErrorCode Python field {@code last_error_code: str | None} (required).
 * @param lastErrorSummary Python field {@code last_error_summary: str | None} (required).
 * @param data Python field {@code data: dict[str, Any] | None} (required).
 * @param createdAt Python field {@code created_at: str | None} (required).
 * @param updatedAt Python field {@code updated_at: str | None} (required).
 * @param credential Python field {@code credential: str | None} (required).
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2AOutboundTemplateEditOut(
    long id,
    String templateId,
    String templateName,
    String description,
    String sourceUrl,
    String cardPath,
    Map<String, Object> agentCard,
    String cardFingerprint,
    int cardRevision,
    Map<String, Object> selectedInterface,
    boolean credentialConfigured,
    double connectTimeoutSeconds,
    double syncWaitSeconds,
    boolean enabled,
    int referenceCount,
    Map<String, Object> pendingRevision,
    String lastCheckedAt,
    String lastErrorCode,
    String lastErrorSummary,
    Map<String, Object> data,
    String createdAt,
    String updatedAt,
    String credential) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "id", "template_id", "template_name", "description", "source_url", "card_path", "agent_card",
        "card_fingerprint", "card_revision", "selected_interface", "credential_configured", "connect_timeout_seconds",
        "sync_wait_seconds", "enabled", "reference_count", "pending_revision", "last_checked_at", "last_error_code",
        "last_error_summary", "data", "created_at", "updated_at", "credential");

    private static final Spec S_ID = Spec.longInt();
    private static final Spec S_TEMPLATE_ID = Spec.str();
    private static final Spec S_TEMPLATE_NAME = Spec.str();
    private static final Spec S_DESCRIPTION = Spec.str().nullable();
    private static final Spec S_SOURCE_URL = Spec.str();
    private static final Spec S_CARD_PATH = Spec.str();
    private static final Spec S_AGENT_CARD = Spec.dict(null);
    private static final Spec S_CARD_FINGERPRINT = Spec.str();
    private static final Spec S_CARD_REVISION = Spec.integer();
    private static final Spec S_SELECTED_INTERFACE = Spec.dict(null);
    private static final Spec S_CREDENTIAL_CONFIGURED = Spec.bool();
    private static final Spec S_CONNECT_TIMEOUT_SECONDS = Spec.number();
    private static final Spec S_SYNC_WAIT_SECONDS = Spec.number();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_REFERENCE_COUNT = Spec.integer();
    private static final Spec S_PENDING_REVISION = Spec.dict(null).nullable();
    private static final Spec S_LAST_CHECKED_AT = Spec.str().nullable();
    private static final Spec S_LAST_ERROR_CODE = Spec.str().nullable();
    private static final Spec S_LAST_ERROR_SUMMARY = Spec.str().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();
    private static final Spec S_CREATED_AT = Spec.str().nullable();
    private static final Spec S_UPDATED_AT = Spec.str().nullable();
    private static final Spec S_CREDENTIAL = Spec.str().nullable();

    /**
     * Python {@code A2AOutboundTemplateEditOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2AOutboundTemplateEditOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2AOutboundTemplateEditOut", FIELDS, false, false);
        Long id = p.field("id", S_ID, true, null);
        String templateId = p.field("template_id", S_TEMPLATE_ID, true, null);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, true, null);
        String sourceUrl = p.field("source_url", S_SOURCE_URL, true, null);
        String cardPath = p.field("card_path", S_CARD_PATH, true, null);
        Map<String, Object> agentCard = p.field("agent_card", S_AGENT_CARD, true, null);
        String cardFingerprint = p.field("card_fingerprint", S_CARD_FINGERPRINT, true, null);
        Integer cardRevision = p.field("card_revision", S_CARD_REVISION, true, null);
        Map<String, Object> selectedInterface = p.field("selected_interface", S_SELECTED_INTERFACE, true, null);
        Boolean credentialConfigured = p.field("credential_configured", S_CREDENTIAL_CONFIGURED, true, null);
        Double connectTimeoutSeconds = p.field("connect_timeout_seconds", S_CONNECT_TIMEOUT_SECONDS, true, null);
        Double syncWaitSeconds = p.field("sync_wait_seconds", S_SYNC_WAIT_SECONDS, true, null);
        Boolean enabled = p.field("enabled", S_ENABLED, true, null);
        Integer referenceCount = p.field("reference_count", S_REFERENCE_COUNT, false, () -> 0);
        Map<String, Object> pendingRevision = p.field("pending_revision", S_PENDING_REVISION, true, null);
        String lastCheckedAt = p.field("last_checked_at", S_LAST_CHECKED_AT, true, null);
        String lastErrorCode = p.field("last_error_code", S_LAST_ERROR_CODE, true, null);
        String lastErrorSummary = p.field("last_error_summary", S_LAST_ERROR_SUMMARY, true, null);
        Map<String, Object> data = p.field("data", S_DATA, true, null);
        String createdAt = p.field("created_at", S_CREATED_AT, true, null);
        String updatedAt = p.field("updated_at", S_UPDATED_AT, true, null);
        String credential = p.field("credential", S_CREDENTIAL, true, null);
        p.finish();
        A2AOutboundTemplateEditOut value = new A2AOutboundTemplateEditOut(
            id, templateId, templateName, description, sourceUrl, cardPath, agentCard, cardFingerprint, cardRevision,
            selectedInterface, credentialConfigured, connectTimeoutSeconds, syncWaitSeconds, enabled, referenceCount,
            pendingRevision, lastCheckedAt, lastErrorCode, lastErrorSummary, data, createdAt, updatedAt, credential);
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
        TemplateSchemaParser.dump(out, "source_url", sourceUrl, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "card_path", cardPath, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "agent_card", agentCard, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "card_fingerprint", cardFingerprint, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "card_revision", cardRevision, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "selected_interface", selectedInterface, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "credential_configured", credentialConfigured, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "connect_timeout_seconds", connectTimeoutSeconds, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sync_wait_seconds", syncWaitSeconds, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "reference_count", referenceCount, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "pending_revision", pendingRevision, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "last_checked_at", lastCheckedAt, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "last_error_code", lastErrorCode, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "last_error_summary", lastErrorSummary, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "created_at", createdAt, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "updated_at", updatedAt, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "credential", credential, fieldsSet, excludeUnset, excludeNone);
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
