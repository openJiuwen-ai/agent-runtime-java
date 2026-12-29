/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.A2uiFields;
import com.openjiuwen.manager.server.schemas.A2uiTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2uiTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2uiTemplateOut;
import com.openjiuwen.manager.server.schemas.A2uiTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/a2ui_template.py ({@code A2uiTemplateService}).
 *
 * <p>CRUD business logic of A2UI templates, including the SQL LIKE search push-down and the gateway
 * synchronisation of updates/deletes.
 *
 * @since 2026-12-18
 */
@Service
public class A2uiTemplateService {
    private static final Logger LOG = LoggerFactory.getLogger(A2uiTemplateService.class);

    private static final String TABLE = A2uiTemplate.TABLE;

    private static final String KIND = A2uiTemplate.KIND;

    private static final int SCAN_BATCH_SIZE = 1_000;

    /** Columns that must not be cleared by an explicit null in an update (description/data may be null). */
    private static final List<String> NON_NULLABLE_UPDATE_KEYS = List.of(
            "template_name",
            "enabled",
            "a2ui_enabled",
            "protocol_version",
            "stream_validation_enabled",
            "dev_smoke_tools_enabled");

    private final DbHandler handler;

    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param pushTemplateToGateway gateway template synchronisation
     */
    public A2uiTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    /**
     * Reference counts: number of agent templates whose a2ui slot references each A2UI template.
     */
    private Map<String, Integer> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(handler, Set.of(TemplateSlotSchemas.A2UI_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(A2uiTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("enabled", body.enabled());
        row.put("a2ui_enabled", body.a2uiEnabled());
        row.put("protocol_version", A2uiFields.normalizeA2uiProtocolVersion(body.protocolVersion()));
        row.put("stream_validation_enabled", body.streamValidationEnabled());
        row.put("dev_smoke_tools_enabled", body.devSmokeToolsEnabled());
        row.put("data", A2uiFields.validateA2uiData(body.data()).orElse(null));
        return row;
    }

    /**
     * Creates an A2UI template.
     *
     * @param body create body
     * @return created template
     */
    public A2uiTemplateOut create(A2uiTemplateCreateBody body) {
        String templateUuid = Utils.newUuid4();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        Object now = Utils.utcNow();
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return A2uiTemplate.rowToOut(created);
    }

    /**
     * Reads one A2UI template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<A2uiTemplateOut> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withReferenceCount(row.get()));
    }

    private A2uiTemplateOut withReferenceCount(Map<String, Object> row) {
        Map<String, Integer> counts = referenceCounts();
        return A2uiTemplate.rowToOut(row, counts.getOrDefault(String.valueOf(row.get("template_id")), 0));
    }

    /**
     * Pushes the template_id/name/description fuzzy match down to SQL LIKE, then paginates.
     */
    private SearchPage listWithSqlSearch(Map<String, Object> filters, String searchQuery,
            List<Map.Entry<String, Boolean>> orderBy, int limit, int offset) {
        if (!(handler instanceof SQLAlchemyHandler sql)) {
            throw new IllegalStateException("A2UI SQL search requires a SQLAlchemy database handler");
        }
        sql.getTable(TABLE);
        String escape = "mysql".equals(sql.getDialectName()) ? "'\\\\'" : "'\\'";
        String pattern = "%" + A2uiTemplate.escapeLike(searchQuery.toLowerCase(java.util.Locale.ROOT)) + "%";
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE (")
                .append("lower(").append(sql.quoteIdentifier("template_id")).append(") LIKE ? ESCAPE ").append(escape)
                .append(" OR lower(").append(sql.quoteIdentifier("template_name")).append(") LIKE ? ESCAPE ")
                .append(escape)
                .append(" OR lower(coalesce(").append(sql.quoteIdentifier("description"))
                .append(", '')) LIKE ? ESCAPE ")
                .append(escape)
                .append(")");
        args.add(pattern);
        args.add(pattern);
        args.add(pattern);
        for (Map.Entry<String, Object> filter : filters.entrySet()) {
            where.append(" AND ").append(sql.quoteIdentifier(filter.getKey())).append(" = ?");
            args.add(sql.toDbValue(TABLE, filter.getKey(), filter.getValue()));
        }
        String from = " FROM " + sql.quoteIdentifier(TABLE);
        Long counted = sql.getJdbcTemplate().queryForObject("SELECT count(*)" + from + where, Long.class,
                args.toArray());
        long total = counted == null ? 0L : counted;

        StringBuilder list = new StringBuilder("SELECT *").append(from).append(where);
        if (!orderBy.isEmpty()) {
            List<String> terms = new ArrayList<>();
            for (Map.Entry<String, Boolean> term : orderBy) {
                String direction = Boolean.TRUE.equals(term.getValue()) ? " DESC" : " ASC";
                terms.add(sql.quoteIdentifier(term.getKey()) + direction);
            }
            list.append(" ORDER BY ").append(String.join(", ", terms));
        }
        list.append(" LIMIT ? OFFSET ?");
        List<Object> listArgs = new ArrayList<>(args);
        listArgs.add(limit);
        listArgs.add(offset);
        List<Map<String, Object>> rows = sql.getJdbcTemplate().query(list.toString(), sql.getRowMapper(TABLE),
                listArgs.toArray());
        return new SearchPage(rows, total);
    }

    /** Python {@code isinstance(handler, SQLAlchemyHandler) and handler.session_factory is not None}. */
    private boolean isSqlSearchAvailable() {
        if (!(handler instanceof SQLAlchemyHandler sql)) {
            return false;
        }
        try {
            sql.getJdbcTemplate();
            return true;
        } catch (IllegalStateException notConnected) {
            LOG.debug("SQL search unavailable, database not connected: {}", notConnected.getMessage());
            return false;
        }
    }

    /**
     * Lists A2UI templates with pagination, filter, search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(A2uiTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, Integer> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                A2uiTemplate.ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows;
        long total;
        if (!searchQuery.isEmpty() && isSqlSearchAvailable()) {
            SearchPage result = listWithSqlSearch(filters, searchQuery, orderBy, pageSize, offset);
            rows = result.rows();
            total = result.total();
        } else if (!searchQuery.isEmpty()) {
            // Non-SQL handlers (e.g. in-memory stores in unit tests) fall back to in-process filtering:
            // scan everything in batches, then paginate.
            List<Map<String, Object>> matched = new ArrayList<>();
            int scanOffset = 0;
            while (true) {
                List<Map<String, Object>> batch = handler.listRecords(TABLE, filters, SCAN_BATCH_SIZE, scanOffset,
                        orderBy);
                if (batch.isEmpty()) {
                    break;
                }
                for (Map<String, Object> row : batch) {
                    if (A2uiTemplate.matchesSearch(row, searchQuery)) {
                        matched.add(row);
                    }
                }
                if (batch.size() < SCAN_BATCH_SIZE) {
                    break;
                }
                scanOffset += SCAN_BATCH_SIZE;
            }
            total = matched.size();
            rows = matched.subList(Math.min(offset, matched.size()), Math.min(offset + pageSize, matched.size()));
        } else {
            rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
            total = handler.countRecords(TABLE, filters);
        }

        List<A2uiTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Object templateId = r.get("template_id");
            String key = A2uiTemplate.truthy(templateId) ? String.valueOf(templateId) : "";
            items.add(A2uiTemplate.rowToOut(r, referenceCounts.getOrDefault(key, 0)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Updates an A2UI template from a request body (only the fields set in the request).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when it does not exist
     */
    public Optional<A2uiTemplateOut> update(String templateId, A2uiTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates an A2UI template (Python {@code body.model_dump(exclude_unset=True)} already applied).
     *
     * @param templateId template id
     * @param fieldsSet fields explicitly set in the request (explicit nulls kept)
     * @return the updated template or empty when it does not exist
     */
    public Optional<A2uiTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);
        // exclude_unset keeps explicit nulls; these columns must not be cleared, drop them to avoid DB errors.
        // description / data may be null, so they are not listed here.
        for (String key : NON_NULLABLE_UPDATE_KEYS) {
            if (updates.get(key) == null) {
                updates.remove(key);
            }
        }
        Map<String, Object> boolPatch = new LinkedHashMap<>();
        for (String key : A2uiFields.A2UI_BOOL_FIELDS) {
            if (updates.containsKey(key)) {
                boolPatch.put(key, updates.get(key));
            }
        }
        if (!boolPatch.isEmpty()) {
            updates.putAll(A2uiFields.normalizeA2uiSwitches(boolPatch));
        }
        if (updates.containsKey("protocol_version")) {
            updates.put("protocol_version", A2uiFields.normalizeA2uiProtocolVersion(updates.get("protocol_version")));
        }
        if (updates.containsKey("data")) {
            updates.put("data", A2uiFields.validateA2uiData(updates.get("data")).orElse(null));
        }

        if (updates.isEmpty()) {
            return get(templateId);
        }

        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("template_id", templateId));
        if (existing.isEmpty()) {
            return Optional.empty();
        }

        Map<String, Object> existingRow = existing.get();
        boolean existingEnabled = !existingRow.containsKey("enabled")
                || A2uiTemplate.truthy(existingRow.get("enabled"));
        if (Boolean.FALSE.equals(updates.get("enabled")) && existingEnabled) {
            pushTemplateToGateway.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withReferenceCount(row.get()));
    }

    /**
     * Deletes an A2UI template after the reference check and the gateway delete.
     *
     * @param templateId template id
     * @return whether the template existed and was deleted
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return false;
        }
        pushTemplateToGateway.assertTemplateDeletable(handler, templateId, KIND);
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(TABLE, Map.of("template_id", templateId));
    }

    /**
     * Port of manager_server/core/template/a2ui_template.py.
     *
     * <p>One page of rows plus the total match count (Python {@code tuple[list[Any], int]}).
     *
     * @param rows page rows
     * @param total total number of matches
     */
    private record SearchPage(List<Map<String, Object>> rows, long total) {
    }
}
