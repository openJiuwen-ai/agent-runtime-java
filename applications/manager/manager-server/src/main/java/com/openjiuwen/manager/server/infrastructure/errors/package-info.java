/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/infrastructure/errors/__init__.py.
 *
 * <p>Manager business error codes and localization. Usage:
 * <pre>
 *     throw new AppError(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, Map.of("resource_id", rid));
 * </pre>
 * The frontend passes the language in {@code Accept-Language} / {@code X-Language}; the global handler
 * ({@link com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule}) renders
 * {@code {"detail": {"code": "...", "message": "..."}}}.
 * <ul>
 * <li>{@link com.openjiuwen.manager.server.infrastructure.errors.Catalog} /
 * {@link com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes}: error code and message catalog
 * (extended over time);</li>
 * <li>{@link com.openjiuwen.manager.server.infrastructure.errors.AppError} and
 * {@link com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule}: AppError, language resolution and
 * the exception handlers;</li>
 * <li>{@link com.openjiuwen.manager.server.infrastructure.errors.PydanticErrors}: FastAPI / pydantic v2 request
 * validation error items (types, messages, {@code ctx}) built from Bean Validation, Spring binding and Jackson
 * failures.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.infrastructure.errors;
