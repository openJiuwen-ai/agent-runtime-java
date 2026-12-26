/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.Map;

/**
 * Port of manager_server/schemas/application_config_schemas.py (LogMaskingRuleOut).
 *
 * <p>Response view of a log masking rule; nullable fields are serialized as {@code null}.
 *
 * @param id row id
 * @param clusterId cluster id
 * @param ruleId rule id
 * @param ruleName rule name
 * @param description description, may be null
 * @param pattern regular expression
 * @param replacement replacement text
 * @param priority priority
 * @param withFingerprint whether a fingerprint is appended
 * @param source builtin or custom
 * @param enabled enabled flag
 * @param data free-form data, may be null
 * @param createdAt creation timestamp (ISO string), may be null
 * @param updatedAt update timestamp (ISO string), may be null
 * @since 2026-12-18
 */
public record LogMaskingRuleOut(
    long id,
    String clusterId,
    String ruleId,
    String ruleName,
    String description,
    String pattern,
    String replacement,
    long priority,
    boolean withFingerprint,
    String source,
    boolean enabled,
    Map<String, Object> data,
    String createdAt,
    String updatedAt) {
}
