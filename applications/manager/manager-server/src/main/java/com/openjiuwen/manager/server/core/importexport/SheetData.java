/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Port of manager_server/core/import_export/registry.py.
 *
 * <p>One worksheet of an import/export workbook (Python dataclass {@code SheetData}).
 * The lists and the set are kept mutable, like the Python dataclass fields.
 *
 * @param name sheet name, e.g. {@code 01_Cluster}
 * @param headers column headers in order
 * @param rows data rows keyed by header
 * @param notes free text note written to the workbook (default {@code ""})
 * @param sensitiveCells cells holding a redacted secret, as {@code (row index, header)} pairs
 *                       ({@code Map.entry(rowIndex, header)} or {@link Cell})
 */
public record SheetData(
        String name,
        List<String> headers,
        List<Map<String, Object>> rows,
        String notes,
        Set<? extends Map.Entry<Integer, String>> sensitiveCells) {

    /**
     * Canonical constructor; replaces {@code null} collections and notes with the Python defaults.
     */
    public SheetData {
        headers = headers == null ? new ArrayList<>() : headers;
        rows = rows == null ? new ArrayList<>() : rows;
        notes = notes == null ? "" : notes;
        sensitiveCells = sensitiveCells == null ? new HashSet<>() : sensitiveCells;
    }

    /**
     * Sheet with no rows, no notes and no sensitive cells.
     *
     * @param name sheet name
     * @param headers headers
     */
    public SheetData(String name, List<String> headers) {
        this(name, headers, new ArrayList<>(), "", new HashSet<>());
    }

    /**
     * Sheet without notes and sensitive cells.
     *
     * @param name sheet name
     * @param headers headers
     * @param rows rows
     */
    public SheetData(String name, List<String> headers, List<Map<String, Object>> rows) {
        this(name, headers, rows, "", new HashSet<>());
    }

    /**
     * Sheet without sensitive cells.
     *
     * @param name sheet name
     * @param headers headers
     * @param rows rows
     * @param notes notes
     */
    public SheetData(String name, List<String> headers, List<Map<String, Object>> rows, String notes) {
        this(name, headers, rows, notes, new HashSet<>());
    }

    /**
     * Port of manager_server/core/import_export/registry.py ({@code sensitive_cells} tuple element).
     *
     * <p>A {@code (row index, header)} pair. It implements {@link Map.Entry} with the
     * {@code Map.entry} equality contract, so it can be mixed with {@code Map.entry(row, header)}.
     *
     * @param row zero-based data row index
     * @param column header name
     */
    public record Cell(int row, String column) implements Map.Entry<Integer, String> {

        @Override
        public Integer getKey() {
            return row;
        }

        @Override
        public String getValue() {
            return column;
        }

        @Override
        public String setValue(String value) {
            throw new UnsupportedOperationException("sensitive cells are immutable");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Map.Entry<?, ?> entry
                    && Integer.valueOf(row).equals(entry.getKey())
                    && Objects.equals(column, entry.getValue());
        }

        @Override
        public int hashCode() {
            return Integer.hashCode(row) ^ Objects.hashCode(column);
        }
    }
}
