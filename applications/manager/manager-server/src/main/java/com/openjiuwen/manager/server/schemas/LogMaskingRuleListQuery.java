/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import org.springframework.web.bind.annotation.BindParam;

/**
 * Port of manager_server/schemas/application_config_schemas.py (LogMaskingRuleListQuery).
 *
 * @param enabled filter by enabled flag
 * @param source filter by source: builtin, custom
 * @param search search rule ID, name, description, pattern, replacement, priority, source
 * @param sortBy sort field: rule_name, description, pattern, replacement, priority, updated_at
 * @param sortOrder sort direction: asc, desc
 * @since 2026-12-18
 */
public record LogMaskingRuleListQuery(
    Boolean enabled,
    String source,
    String search,
    @BindParam("sort_by") String sortBy,
    @BindParam("sort_order") String sortOrder) {
}
