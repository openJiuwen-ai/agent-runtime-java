/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/infrastructure/log_masking/__init__.py.
 *
 * <p>Log masking: built-in rule seeds and CRUD validation (runtime masking happens in the Gateway, not in the
 * Manager). The Python package re-exports {@code DEFAULT_REPLACEMENT}, {@code MAX_PATTERN_LENGTH},
 * {@code MAX_REPLACEMENT_LENGTH}, {@code CompiledMaskingRule}, {@code compiled_default_rules},
 * {@code normalize_replacement}, {@code normalize_rule_id}, {@code validate_pattern},
 * {@code validate_pattern_performance} and {@code validate_pattern_structure}; in Java they live in
 * {@link com.openjiuwen.manager.server.infrastructure.logmasking.Engine} and
 * {@link com.openjiuwen.manager.server.infrastructure.logmasking.CompiledMaskingRule}.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.infrastructure.logmasking;
