/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

/**
 * Port of manager_server/infrastructure/errors/catalog.py (class {@code ErrorCodes}).
 *
 * <p>Business error code constants (stable strings, do not rename casually). To add an error: register the
 * constant here, then add the zh / en messages in {@link Catalog} (placeholders aligned with the
 * {@link AppError} params).
 *
 * @since 2026-12-18
 */
public final class ErrorCodes {
    // -- Instance resources --

    /** Resource id already exists ({@code resource_id}). */
    public static final String RESOURCE_ID_ALREADY_EXISTS = "resource_id_already_exists";

    /** Resource id has an invalid format ({@code resource_id}). */
    public static final String RESOURCE_ID_INVALID = "resource_id_invalid";

    /** Agent resource not found ({@code resource_id}). */
    public static final String INSTANCE_AGENT_RESOURCE_NOT_FOUND = "instance_agent_resource_not_found";

    /** Runtime (service) resource not found ({@code resource_id}). */
    public static final String INSTANCE_SERVICE_RESOURCE_NOT_FOUND = "instance_service_resource_not_found";

    // -- Templates --

    /** Preset skill template missing or deleted. */
    public static final String SKILL_PREBUILT_TEMPLATE_NOT_FOUND = "skill_prebuilt_template_not_found";

    private ErrorCodes() {
    }
}
