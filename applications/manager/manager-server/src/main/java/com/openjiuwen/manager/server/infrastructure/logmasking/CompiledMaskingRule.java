/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.logmasking;

import java.util.regex.Pattern;

/**
 * Port of manager_server/infrastructure/log_masking/engine.py.
 *
 * <p>One compiled masking rule ({@code @dataclass(frozen=True) CompiledMaskingRule}).
 *
 * <p>Python keeps a {@code re.Pattern}; its {@code .pattern} source is what gets seeded into the DB and pushed
 * to the Gateway (which compiles it with Python {@code re}). This record therefore keeps the <b>Python</b>
 * regex source in {@link #pattern()} unchanged, plus a Java translation in {@link #compiled()} used only for
 * local checks.
 *
 * @param ruleId rule id
 * @param pattern the Python regex source (same text as Python {@code rule.pattern.pattern})
 * @param compiled the Java compilation of {@code pattern} (see {@link Engine#compilePythonRegex(String)})
 * @param replacement static replacement (may contain Python {@code \g<name>} back references)
 * @param name display name
 * @param priority execution order; smaller runs first
 * @param withFingerprint true: a hit is replaced with a fingerprint; false: the static {@code replacement}
 * @since 2026-12-18
 */
public record CompiledMaskingRule(
        String ruleId,
        String pattern,
        Pattern compiled,
        String replacement,
        String name,
        int priority,
        boolean withFingerprint) {
}
