/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.Map;

/**
 * Port of agent_runtime/session_manager/config_store.py {@code ParsedSync}.
 *
 * <p>Product of {@code _parse_payload} (validated outside the lock, zero DB side effects).
 *
 * @param templates template id to parsed template
 * @param containerSpecs container_id to internal canonical spec
 * @param containerRows container_id to DB row columns
 * @param scopes scope id to scope definition
 * @param wildcard whether an active wildcard scope is present
 */
public record ParsedSync(
        Map<String, TemplateSync> templates,
        Map<String, Map<String, Object>> containerSpecs,
        Map<String, Map<String, Object>> containerRows,
        Map<String, RoutingScopeDef> scopes,
        boolean wildcard) {
}
