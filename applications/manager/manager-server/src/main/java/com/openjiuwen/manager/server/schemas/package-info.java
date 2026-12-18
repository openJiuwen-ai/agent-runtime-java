/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/schemas/__init__.py.
 *
 * <p>Request/response schemas of the manager REST API (Pydantic models in Python, records here). The Python package
 * only re-exports {@code ResponseModel} from {@code common_schemas}; import concrete types directly to avoid loading
 * every schema at package initialisation.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.schemas;
