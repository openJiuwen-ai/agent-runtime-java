/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.Constraint;
import jakarta.validation.GroupSequence;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Locale;
import java.util.Map;

/**
 * Port of manager_server/schemas/link_binding_schemas.py (LinkBindingCreateBody).
 *
 * <p>Pydantic {@code mode="before"} field validators run in the compact constructor: required text fields are
 * stripped (a blank value then fails with "value must not be blank") and certificate fingerprints are stripped and
 * lower-cased before the SHA-256 pattern check. The {@code mode="after"} model validator is the
 * class-level {@link DistinctEndpoints} constraint, so its error carries no field location (FastAPI
 * {@code loc=["body"]}). It sits in the {@link ModelChecks} group of the redefined default group sequence, so,
 * like a Pydantic {@code mode="after"} model validator, it only runs when every field constraint passed.
 *
 * @param mtlsBindingId binding id, 1..64 chars
 * @param mtlsBindingEpoch binding epoch, 1..INT32_MAX
 * @param mtlsGatewayEndpoint Gateway mTLS endpoint, 1..128 chars
 * @param mtlsRuntimeEndpoint Runtime mTLS endpoint, 1..128 chars, must differ from the Gateway endpoint
 * @param managerCertFingerprint Manager certificate SHA-256 fingerprint (lower-case hex)
 * @param gatewayCertFingerprint Gateway certificate SHA-256 fingerprint
 * @param runtimeCertFingerprint Runtime certificate SHA-256 fingerprint
 * @param agentserverCertFingerprint AgentServer certificate SHA-256 fingerprint
 * @param trustBundleRef trust bundle reference, 1..512 chars
 * @param updatedBy updater, 1..64 chars (default {@code system})
 * @param data free-form data
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@LinkBindingCreateBody.DistinctEndpoints(groups = LinkBindingCreateBody.ModelChecks.class)
@GroupSequence({LinkBindingCreateBody.class, LinkBindingCreateBody.ModelChecks.class})
public record LinkBindingCreateBody(
    @NotNull @Pattern(regexp = LinkBindingSchemas.NOT_BLANK_REGEX, message = LinkBindingSchemas.BLANK_MESSAGE)
    @Size(max = 64) String mtlsBindingId,
    @NotNull @Min(1) @Max(CommonSchemas.INT32_MAX) Long mtlsBindingEpoch,
    @NotNull @Pattern(regexp = LinkBindingSchemas.NOT_BLANK_REGEX, message = LinkBindingSchemas.BLANK_MESSAGE)
    @Size(max = 128) String mtlsGatewayEndpoint,
    @NotNull @Pattern(regexp = LinkBindingSchemas.NOT_BLANK_REGEX, message = LinkBindingSchemas.BLANK_MESSAGE)
    @Size(max = 128) String mtlsRuntimeEndpoint,
    @NotNull @Pattern(regexp = LinkBindingSchemas.SHA256_PATTERN) String managerCertFingerprint,
    @NotNull @Pattern(regexp = LinkBindingSchemas.SHA256_PATTERN) String gatewayCertFingerprint,
    @NotNull @Pattern(regexp = LinkBindingSchemas.SHA256_PATTERN) String runtimeCertFingerprint,
    @NotNull @Pattern(regexp = LinkBindingSchemas.SHA256_PATTERN) String agentserverCertFingerprint,
    @NotNull @Pattern(regexp = LinkBindingSchemas.NOT_BLANK_REGEX, message = LinkBindingSchemas.BLANK_MESSAGE)
    @Size(max = 512) String trustBundleRef,
    @NotNull @Pattern(regexp = LinkBindingSchemas.NOT_BLANK_REGEX, message = LinkBindingSchemas.BLANK_MESSAGE)
    @Size(max = 64) @JsonDeserialize(using = RejectExplicitNull.class) String updatedBy,
    Map<String, Object> data) {

    /**
     * Runs the {@code strip_required_text} and {@code normalize_fingerprint} before-validators and applies the
     * {@code updated_by} default.
     */
    public LinkBindingCreateBody {
        mtlsBindingId = stripText(mtlsBindingId);
        mtlsGatewayEndpoint = stripText(mtlsGatewayEndpoint);
        mtlsRuntimeEndpoint = stripText(mtlsRuntimeEndpoint);
        trustBundleRef = stripText(trustBundleRef);
        updatedBy = updatedBy == null ? "system" : updatedBy.strip();
        managerCertFingerprint = normalizeFingerprint(managerCertFingerprint);
        gatewayCertFingerprint = normalizeFingerprint(gatewayCertFingerprint);
        runtimeCertFingerprint = normalizeFingerprint(runtimeCertFingerprint);
        agentserverCertFingerprint = normalizeFingerprint(agentserverCertFingerprint);
    }

    /**
     * Model validator {@code validate_distinct_endpoints}: the Gateway and Runtime endpoints must differ.
     *
     * @return true when the endpoints differ (or one is missing, which other constraints report)
     */
    @JsonIgnore
    public boolean isEndpointsDistinct() {
        if (mtlsGatewayEndpoint == null || mtlsRuntimeEndpoint == null) {
            return true;
        }
        return !mtlsGatewayEndpoint.strip().equals(mtlsRuntimeEndpoint.strip());
    }

    private static String stripText(String value) {
        return value == null ? null : value.strip();
    }

    private static String normalizeFingerprint(String value) {
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Validation group of the model-level checks; runs after the default (field) group succeeded.
     */
    public interface ModelChecks {
    }

    /**
     * Class-level constraint for the {@code validate_distinct_endpoints} model validator.
     */
    @Documented
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @Constraint(validatedBy = DistinctEndpointsValidator.class)
    public @interface DistinctEndpoints {
        /**
         * Violation message (the Python {@code ValueError} text in Pydantic form).
         *
         * @return message
         */
        String message() default LinkBindingSchemas.DISTINCT_ENDPOINTS_MESSAGE;

        /**
         * Validation groups.
         *
         * @return groups
         */
        Class<?>[] groups() default {};

        /**
         * Payload.
         *
         * @return payload
         */
        Class<? extends Payload>[] payload() default {};
    }

    /**
     * Validator behind {@link DistinctEndpoints}.
     */
    public static final class DistinctEndpointsValidator
        implements ConstraintValidator<DistinctEndpoints, LinkBindingCreateBody> {
        /**
         * Checks that the Gateway and Runtime endpoints differ.
         *
         * @param value body being validated
         * @param context validation context
         * @return true when valid
         */
        @Override
        public boolean isValid(LinkBindingCreateBody value, ConstraintValidatorContext context) {
            return value == null || value.isEndpointsDistinct();
        }
    }
}
