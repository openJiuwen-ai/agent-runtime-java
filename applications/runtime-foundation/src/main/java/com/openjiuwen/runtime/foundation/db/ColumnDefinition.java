/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Port of foundation/db/table_def.py {@code ColumnDefinition} (column definition).
 *
 * <p>Immutable. The Python dataclass has keyword defaults ({@code primary_key=False, nullable=True,
 * default=None, unique=False, autoincrement=False, length=None}); Java callers start from
 * {@link #of(String, String)} and chain the "wither" methods named after the Python keywords, e.g.
 * {@code ColumnDefinition.of("cluster_id", "string").length(64).nullable(false).defaultValue("")}.
 *
 * <p>{@code defaultValue} is a client-side default applied on insert when the column is not given (SQLAlchemy
 * {@code Column(default=...)} semantics). A {@link Supplier} default is evaluated per insert (Python callable
 * defaults such as {@code default=list}).
 *
 * @since 2026-12-18
 */
public final class ColumnDefinition {
    private final String name;
    private final String dataType;
    private final boolean primaryKey;
    private final boolean nullable;
    private final Object defaultValue;
    private final boolean unique;
    private final boolean autoincrement;
    private final Integer length;

    private ColumnDefinition(Builder b) {
        this.name = Objects.requireNonNull(b.name, "name");
        this.dataType = Objects.requireNonNull(b.dataType, "dataType");
        this.primaryKey = b.primaryKey;
        this.nullable = b.nullable;
        this.defaultValue = b.defaultValue;
        this.unique = b.unique;
        this.autoincrement = b.autoincrement;
        this.length = b.length;
    }

    /**
     * Creates a column with the Python defaults (nullable, no default, not unique, no autoincrement, no length).
     *
     * @param name column name
     * @param dataType data type string (integer/bigint/string/text/mediumtext/longtext/datetime/datetime3/json/
     *     boolean/float/double/...)
     * @return column definition
     */
    public static ColumnDefinition of(String name, String dataType) {
        Builder b = new Builder();
        b.name = name;
        b.dataType = dataType;
        return new ColumnDefinition(b);
    }

    private Builder toBuilder() {
        Builder b = new Builder();
        b.name = name;
        b.dataType = dataType;
        b.primaryKey = primaryKey;
        b.nullable = nullable;
        b.defaultValue = defaultValue;
        b.unique = unique;
        b.autoincrement = autoincrement;
        b.length = length;
        return b;
    }

    /**
     * Returns a copy with {@code primary_key} set.
     *
     * @param value primary key flag
     * @return new definition
     */
    public ColumnDefinition primaryKey(boolean value) {
        Builder b = toBuilder();
        b.primaryKey = value;
        return new ColumnDefinition(b);
    }

    /**
     * Returns a copy with {@code nullable} set.
     *
     * @param value nullable flag
     * @return new definition
     */
    public ColumnDefinition nullable(boolean value) {
        Builder b = toBuilder();
        b.nullable = value;
        return new ColumnDefinition(b);
    }

    /**
     * Returns a copy with {@code default} set (a {@link Supplier} is evaluated per insert).
     *
     * @param value default value or supplier; null = no default
     * @return new definition
     */
    public ColumnDefinition defaultValue(Object value) {
        Builder b = toBuilder();
        b.defaultValue = value;
        return new ColumnDefinition(b);
    }

    /**
     * Returns a copy with {@code unique} set.
     *
     * @param value unique flag
     * @return new definition
     */
    public ColumnDefinition unique(boolean value) {
        Builder b = toBuilder();
        b.unique = value;
        return new ColumnDefinition(b);
    }

    /**
     * Returns a copy with {@code autoincrement} set.
     *
     * @param value autoincrement flag
     * @return new definition
     */
    public ColumnDefinition autoincrement(boolean value) {
        Builder b = toBuilder();
        b.autoincrement = value;
        return new ColumnDefinition(b);
    }

    /**
     * Returns a copy with {@code length} set.
     *
     * @param value string length, or null for none
     * @return new definition
     */
    public ColumnDefinition length(Integer value) {
        Builder b = toBuilder();
        b.length = value;
        return new ColumnDefinition(b);
    }

    /**
     * Column name.
     *
     * @return name
     */
    public String getName() {
        return name;
    }

    /**
     * Data type string as declared.
     *
     * @return data type
     */
    public String getDataType() {
        return dataType;
    }

    /**
     * Primary key flag.
     *
     * @return true for a primary key column
     */
    public boolean isPrimaryKey() {
        return primaryKey;
    }

    /**
     * Nullable flag.
     *
     * @return true when NULL is allowed
     */
    public boolean isNullable() {
        return nullable;
    }

    /**
     * Declared default (a value or a {@link Supplier}).
     *
     * @return default or empty
     */
    public Optional<Object> getDefault() {
        return Optional.ofNullable(defaultValue);
    }

    /**
     * Unique flag.
     *
     * @return true for a unique column
     */
    public boolean isUnique() {
        return unique;
    }

    /**
     * Autoincrement flag.
     *
     * @return true when autoincrement is requested
     */
    public boolean isAutoincrement() {
        return autoincrement;
    }

    /**
     * String length.
     *
     * @return length or empty
     */
    public Optional<Integer> getLength() {
        return Optional.ofNullable(length);
    }

    /**
     * Resolves the default for one insert (evaluates a {@link Supplier}).
     *
     * @return default value or empty
     */
    public Optional<Object> resolveDefault() {
        if (defaultValue instanceof Supplier) {
            return Optional.ofNullable(((Supplier<?>) defaultValue).get());
        }
        return Optional.ofNullable(defaultValue);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ColumnDefinition)) {
            return false;
        }
        ColumnDefinition that = (ColumnDefinition) o;
        return primaryKey == that.primaryKey && nullable == that.nullable && unique == that.unique
                && autoincrement == that.autoincrement && name.equals(that.name) && dataType.equals(that.dataType)
                && Objects.equals(defaultValue, that.defaultValue) && Objects.equals(length, that.length);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, dataType, primaryKey, nullable, defaultValue, unique, autoincrement, length);
    }

    @Override
    public String toString() {
        return "ColumnDefinition(name=" + name + ", data_type=" + dataType + ", primary_key=" + primaryKey
                + ", nullable=" + nullable + ", default=" + defaultValue + ", unique=" + unique
                + ", autoincrement=" + autoincrement + ", length=" + length + ")";
    }

    private static final class Builder {
        private String name;
        private String dataType;
        private boolean primaryKey;
        private boolean nullable = true;
        private Object defaultValue;
        private boolean unique;
        private boolean autoincrement;
        private Integer length;
    }
}
