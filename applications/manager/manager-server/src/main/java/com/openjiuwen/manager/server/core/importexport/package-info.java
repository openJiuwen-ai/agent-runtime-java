/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/core/import_export/__init__.py.
 *
 * <p>Reusable Manager import/export framework. Business domains register an adapter
 * ({@link com.openjiuwen.manager.server.core.importexport.ImportExportAdapter}) with the
 * {@link com.openjiuwen.manager.server.core.importexport.AdapterRegistry}. The HTTP layer and the
 * workbook transport do not know anything about clusters, templates, or other future resource types.
 */
package com.openjiuwen.manager.server.core.importexport;
