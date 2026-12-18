/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/core/import_export/standalone.py {@code StandaloneCatalogImportService}.
 *
 * <p>Validated snapshot creator used only by XLSX restore workflows. Rows whose business key already exists are
 * skipped; the missing rows are created in one transaction when the handler supports transactions.
 *
 * @since 2026-12-18
 */
public final class StandaloneCatalogImportService {
    private final DbHandler handler;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     */
    public StandaloneCatalogImportService(DbHandler handler) {
        this.handler = handler;
    }

    /**
     * Creates every decoded row whose business key is not present yet, in import order.
     *
     * @param rows decoded and validated rows by table
     * @return number of created rows
     */
    public int createMissing(Map<String, List<Map<String, Object>>> rows) {
        List<Map.Entry<String, Map<String, Object>>> createRows = new ArrayList<>();
        for (String table : Cluster.IMPORT_ORDER) {
            for (Map<String, Object> row : rows.getOrDefault(table, List.of())) {
                if (handler.get(table, ClusterPart2.uniqueFilters(table, row)).isEmpty()) {
                    createRows.add(Map.entry(table, ClusterPart2.prepareInsert(Cluster.DEF_BY_TABLE.get(table), row)));
                }
            }
        }
        if (handler instanceof SQLAlchemyHandler sqlHandler) {
            // All inserts share one transaction, as Python's session.begin() block does.
            return sqlHandler.inTransaction(status -> {
                for (Map.Entry<String, Map<String, Object>> entry : createRows) {
                    sqlHandler.create(entry.getKey(), entry.getValue());
                }
                return createRows.size();
            });
        }
        for (Map.Entry<String, Map<String, Object>> entry : createRows) {
            handler.create(entry.getKey(), entry.getValue());
        }
        return createRows.size();
    }
}
