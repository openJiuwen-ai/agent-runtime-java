/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * One column of the deployment projection of {@code link_binding_state}; Java replacement for the
 * SQLAlchemy {@code Column} objects returned by link_material_store.py {@code definition()}.
 *
 * @param name column name
 * @param kind logical type: {@code string}, {@code integer}, {@code text}, {@code longtext}
 *     (TEXT, LONGTEXT on MySQL), {@code datetime} or {@code json}
 * @param length VARCHAR length for {@code string}, otherwise 0
 * @param primaryKey primary key flag
 * @param nullable nullability
 * @param unique unique constraint flag
 * @since 2026-12-18
 */
public record LinkBindingColumn(String name, String kind, int length, boolean primaryKey, boolean nullable,
        boolean unique) {
}
