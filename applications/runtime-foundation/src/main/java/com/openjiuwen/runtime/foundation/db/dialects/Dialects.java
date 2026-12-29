/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db.dialects;

/**
 * Port of foundation/db/dialects/__init__.py (lazy entry points of the GaussDB dialect module).
 *
 * @since 2026-12-18
 */
public final class Dialects {
    private Dialects() {
    }

    /**
     * Ensures a GaussDB/openGauss driver is available.
     *
     * @throws IllegalStateException with an installation hint when it is missing
     */
    public static void ensureAsyncGaussdbInstalled() {
        GaussdbAsyncgaussdb.ensureAsyncGaussdbInstalled();
    }

    /**
     * Registers the GaussDB dialect (a no-op for JDBC, see {@link GaussdbAsyncgaussdb}).
     */
    public static void ensureGaussdbDialectRegistered() {
        GaussdbAsyncgaussdb.ensureGaussdbDialectRegistered();
    }
}
