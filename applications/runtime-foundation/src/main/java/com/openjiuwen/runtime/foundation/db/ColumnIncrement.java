/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

/**
 * Column increment marker for {@link DbHandler#update}: a data value equal to {@link #INSTANCE} compiles to
 * {@code SET col = col + 1}.
 *
 * <p>Python marks such values with an object carrying {@code sql_column_increment = True}
 * (see {@code SQLAlchemyHandler._bind_update_values}). The value is taken from the row's current value when the
 * statement runs, so concurrent updates of one row get different numbers.
 *
 * @since 2026-12-18
 */
public final class ColumnIncrement {
    /** The singleton marker. */
    public static final ColumnIncrement INSTANCE = new ColumnIncrement();

    private ColumnIncrement() {
    }

    /**
     * Python {@code getattr(value, "sql_column_increment", False) is True}.
     *
     * @param value a data value
     * @return true when the value is the increment marker
     */
    public static boolean isIncrement(Object value) {
        return value instanceof ColumnIncrement;
    }

    @Override
    public String toString() {
        return "ColumnIncrement";
    }
}
