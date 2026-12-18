/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.schemas.TemplateSchemaModel;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small helpers shared by the template service tests (Python {@code SimpleNamespace(**base)} rows, list item ids,
 * a temp-file SQLite handler).
 *
 * @since 2026-12-18
 */
final class TemplateTestSupport {
    private TemplateTestSupport() {
    }

    /**
     * Builds an insertion-ordered map that accepts null values: {@code map("a", 1, "b", null)}.
     *
     * @param keyValues alternating keys and values
     * @return the map
     */
    static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /**
     * Copies {@code base} and applies {@code overrides} (Python {@code base.update(overrides)}).
     *
     * @param base base row
     * @param overrides alternating keys and values
     * @return the merged copy
     */
    static Map<String, Object> with(Map<String, Object> base, Object... overrides) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        out.putAll(map(overrides));
        return out;
    }

    /**
     * Returns the {@code template_id} of each list item (output records or JSON-shaped maps).
     *
     * @param items items of a {@code list_templates} page
     * @return template ids in order
     */
    static List<String> templateIds(Object items) {
        List<String> out = new ArrayList<>();
        for (Object item : (List<?>) items) {
            Map<?, ?> dict = item instanceof TemplateSchemaModel model ? model.modelDump() : (Map<?, ?>) item;
            out.add(String.valueOf(dict.get("template_id")));
        }
        return out;
    }

    /**
     * Opens a SQLite database in a temp file and creates the given tables (Python {@code manager_api.handler}
     * on a temp SQLite file).
     *
     * @param dir temp directory
     * @param tables table definitions to create
     * @return the connected handler
     */
    static SQLiteHandler sqlite(Path dir, TableDefinition... tables) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("manager.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition table : tables) {
            handler.initTable(table);
        }
        return handler;
    }
}
