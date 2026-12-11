/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an ingress REST handler method for fine-grained authorization via
 * {@link FineGrainedAuthorizer}.
 *
 * <p>When {@link #resourceIdProperty()} is set, the authorization request
 * resolver extracts the matching property from the handler's request-body
 * argument and injects it under {@code extensions["resource.id"]}, mirroring
 * the session-path {@code sessionId} extraction, so authorizers can enforce
 * resource-level ownership checks on body-carried identifiers (for example
 * {@code conversation_id} of {@code POST /v1/reset_conversation}).</p>
 *
 * @since 0.1.0
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AuthorizedResource {
    /**
     * Resource identifier (for example {@code query}, {@code a2a}, {@code agent-card}).
     *
     * @return resource name
     */
    String resource();

    /**
     * Action identifier (for example {@code execute}, {@code read}, {@code rpc}).
     *
     * @return action name
     */
    String action();

    /**
     * Name of the request-body property (Java bean getter, e.g.
     * {@code "conversationId"}) whose non-blank value is exposed to the
     * authorizer under {@code extensions["resource.id"]}; blank (default)
     * disables body extraction. Only DTO body arguments are supported; raw
     * string bodies are parsed as JSON when they carry the property.
     *
     * <p>Extraction is best-effort: a missing, non-string, or unreadable
     * property leaves the extension absent and the authorization request
     * still proceeds (subject-level decision stands). Declaring this
     * attribute therefore tells authorizer implementations to fail closed
     * on a missing {@code resource.id} for this endpoint — the runtime
     * delivers the material, the authorizer owns the decision.</p>
     *
     * @return body property name carrying the target resource id, or blank
     */
    String resourceIdProperty() default "";
}
