/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.refCount;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.truthy;
import static com.openjiuwen.manager.server.core.template.RecommendationTemplate.ALLOWED_SORT_FIELDS;
import static com.openjiuwen.manager.server.core.template.RecommendationTemplate.KIND;
import static com.openjiuwen.manager.server.core.template.RecommendationTemplate.TABLE;
import static com.openjiuwen.manager.server.core.template.RecommendationTemplate.rowToOut;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.RecommendationFields;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateListQuery;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateOut;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/template/recommendation_template.py {@code RecommendationTemplateService}.
 *
 * <p>CRUD of recommendation templates. With a connected SQL handler the list search is pushed down to SQL
 * {@code LIKE}; otherwise rows are scanned in batches and matched in memory.
 *
 * @since 2026-12-18
 */
@Service
public class RecommendationTemplateService {
    /** Batch size of the in-memory search scan. */
    private static final int SCAN_BATCH_SIZE = 1_000;

    /** Keys whose explicit {@code null} in a PATCH body means "leave unchanged". */
    private static final List<String> NULL_MEANS_UNSET_KEYS = List.of(
            "template_name",
            "enabled",
            "topic_enabled",
            "prompt_enabled",
            "model");

    private final DbHandler handler;
    private final PushTemplateToGateway gatewayPush;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param gatewayPush gateway template push / reference checks
     */
    @Autowired
    public RecommendationTemplateService(DbHandler handler, PushTemplateToGateway gatewayPush) {
        this(handler, gatewayPush, Clock.systemUTC());
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler database handler
     * @param gatewayPush gateway template push / reference checks
     * @param clock clock for timestamps
     */
    RecommendationTemplateService(DbHandler handler, PushTemplateToGateway gatewayPush, Clock clock) {
        this.handler = handler;
        this.gatewayPush = gatewayPush;
        this.clock = clock;
    }

    /** Reference count: number of agent templates whose recommendation slot references each template. */
    private Map<String, ? extends Number> referenceCounts() {
        return gatewayPush.countAgentTemplateReferenceCounts(handler,
                Set.of(TemplateSlotSchemas.RECOMMENDATION_SLOT));
    }

    private static Map<String, Object> buildRowForCreate(RecommendationTemplateCreateBody body, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", body.templateName());
        row.put("description", body.description());
        row.put("enabled", body.enabled());
        row.put("topic_enabled", body.topicEnabled());
        row.put("prompt_enabled", body.promptEnabled());
        row.put("model", RecommendationFields.normalizeRecommendationModel(body.model()));
        row.put("data", RecommendationFields.validateRecommendationData(body.data()).orElse(null));
        return row;
    }

    /**
     * Creates a template.
     *
     * @param body create body
     * @return the created template
     * @throws IllegalArgumentException when model or data is invalid
     */
    public RecommendationTemplateOut create(RecommendationTemplateCreateBody body) {
        String templateUuid = UUID.randomUUID().toString();
        Map<String, Object> payload = buildRowForCreate(body, templateUuid);
        OffsetDateTime now = Utils.utcNow(clock);
        payload.putIfAbsent("created_at", now);
        payload.putIfAbsent("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, payload);
        return rowToOut(created);
    }

    /**
     * Reads one template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<RecommendationTemplateOut> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, ? extends Number> counts = referenceCounts();
        return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
    }

    /** Rows of one page plus the total match count. */
    private record SearchPage(List<Map<String, Object>> rows, long total) {
    }

    /**
     * Pushes the template_id/name/description fuzzy match down to SQL {@code LIKE}, then pages.
     */
    private SearchPage listWithSqlSearch(SQLAlchemyHandler sql, Map<String, Object> filters, String searchQuery,
            List<Map.Entry<String, Boolean>> orderBy, int limit, int offset) {
        TableDefinition table = sql.getTable(TABLE);
        String pattern = "%" + RecommendationTemplate.escapeLike(searchQuery.toLowerCase(Locale.ROOT)) + "%";
        // SQLAlchemy renders escape="\\" as a one-character backslash literal; MySQL needs it doubled in a literal.
        String escape = "mysql".equals(sql.getDialectName()) ? "'\\\\'" : "'\\'";
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE (")
                .append("lower(").append(sql.quoteIdentifier(column(table, "template_id"))).append(") LIKE ? ESCAPE ")
                .append(escape)
                .append(" OR lower(").append(sql.quoteIdentifier(column(table, "template_name")))
                .append(") LIKE ? ESCAPE ").append(escape)
                .append(" OR lower(coalesce(").append(sql.quoteIdentifier(column(table, "description")))
                .append(", '')) LIKE ? ESCAPE ").append(escape)
                .append(")");
        args.add(pattern);
        args.add(pattern);
        args.add(pattern);
        for (Map.Entry<String, Object> entry : filters.entrySet()) {
            where.append(" AND ").append(sql.quoteIdentifier(column(table, entry.getKey()))).append(" = ?");
            args.add(sql.toDbValue(TABLE, entry.getKey(), entry.getValue()));
        }

        String from = " FROM " + sql.quoteIdentifier(TABLE);
        String countSql = "SELECT count(*)" + from + where;
        List<String> selectCols = new ArrayList<>();
        for (ColumnDefinition col : table.columns()) {
            selectCols.add(sql.quoteIdentifier(col.getName()));
        }
        StringBuilder listSql = new StringBuilder("SELECT ").append(String.join(", ", selectCols)).append(from)
                .append(where);
        if (orderBy != null && !orderBy.isEmpty()) {
            List<String> terms = new ArrayList<>();
            for (Map.Entry<String, Boolean> term : orderBy) {
                String quoted = sql.quoteIdentifier(column(table, term.getKey()));
                terms.add(quoted + (Boolean.TRUE.equals(term.getValue()) ? " DESC" : " ASC"));
            }
            listSql.append(" ORDER BY ").append(String.join(", ", terms));
        }
        listSql.append(" LIMIT ? OFFSET ?");
        List<Object> listArgs = new ArrayList<>(args);
        listArgs.add(limit);
        listArgs.add(offset);

        Long count = sql.getJdbcTemplate().queryForObject(countSql, Long.class, args.toArray());
        List<Map<String, Object>> rows = sql.getJdbcTemplate().query(listSql.toString(), sql.getRowMapper(TABLE),
                listArgs.toArray());
        return new SearchPage(rows, count == null ? 0L : count);
    }

    /** Python {@code table.c[key]}: the column must exist. */
    private static String column(TableDefinition table, String name) {
        return table.getColumn(name)
                .orElseThrow(() -> new IllegalArgumentException("Unknown column " + name + " in " + TABLE))
                .getName();
    }

    /** Python {@code handler.session_factory is not None}: the SQL handler is connected. */
    private static boolean hasSessionFactory(SQLAlchemyHandler sql) {
        try {
            sql.getJdbcTemplate();
            return true;
        } catch (IllegalStateException notConnected) {
            // getJdbcTemplate() throws before connect(); Python sees session_factory = None in that state.
            return false;
        }
    }

    /**
     * Lists templates with filters, search, sorting and paging.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(RecommendationTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), 200);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }

        Map<String, ? extends Number> referenceCounts = referenceCounts();
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                ALLOWED_SORT_FIELDS);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows;
        long total;
        if (!searchQuery.isEmpty() && handler instanceof SQLAlchemyHandler
                && hasSessionFactory((SQLAlchemyHandler) handler)) {
            SearchPage result = listWithSqlSearch((SQLAlchemyHandler) handler, filters, searchQuery, orderBy,
                    pageSize, offset);
            rows = result.rows();
            total = result.total();
        } else if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> matched = new ArrayList<>();
            int scanOffset = 0;
            while (true) {
                List<Map<String, Object>> batch = handler.listRecords(TABLE, filters, SCAN_BATCH_SIZE, scanOffset,
                        orderBy);
                if (batch.isEmpty()) {
                    break;
                }
                for (Map<String, Object> row : batch) {
                    if (RecommendationTemplate.matchesSearch(row, searchQuery)) {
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

        List<RecommendationTemplateOut> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Object templateId = r.get("template_id");
            items.add(rowToOut(r, refCount(referenceCounts, templateId == null ? "" : templateId)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Updates a template from a PATCH body (only the fields the client sent).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when not found
     */
    public Optional<RecommendationTemplateOut> update(String templateId, RecommendationTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates a template.
     *
     * @param templateId template id
     * @param fieldsSet the fields the client sent (Python {@code body.model_dump(exclude_unset=True)}), keyed by
     *     wire (snake_case) name
     * @return the updated template or empty when not found
     * @throws IllegalArgumentException when a switch, model or data value is invalid
     */
    public Optional<RecommendationTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);
        for (String key : NULL_MEANS_UNSET_KEYS) {
            if (updates.get(key) == null) {
                updates.remove(key);
            }
        }
        Map<String, Object> boolPatch = new LinkedHashMap<>();
        for (String key : RecommendationFields.RECOMMENDATION_BOOL_FIELDS) {
            if (updates.containsKey(key)) {
                boolPatch.put(key, updates.get(key));
            }
        }
        if (!boolPatch.isEmpty()) {
            updates.putAll(RecommendationFields.normalizeRecommendationSwitches(boolPatch, false));
        }
        if (updates.containsKey("model")) {
            updates.put("model", RecommendationFields.normalizeRecommendationModel(updates.get("model")));
        }
        if (updates.containsKey("data")) {
            updates.put("data", RecommendationFields.validateRecommendationData(updates.get("data")).orElse(null));
        }

        if (updates.isEmpty()) {
            Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
            if (row.isEmpty()) {
                return Optional.empty();
            }
            Map<String, ? extends Number> counts = referenceCounts();
            return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
        }

        Optional<Map<String, Object>> existingRow = handler.get(TABLE, Map.of("template_id", templateId));
        if (existingRow.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = existingRow.get();

        if (Boolean.FALSE.equals(updates.get("enabled")) && truthy(existing.getOrDefault("enabled", Boolean.TRUE))) {
            gatewayPush.assertTemplateNotReferenced(handler, templateId, KIND, "disable");
        }

        gatewayPush.updateTemplateOnReferencingGateways(handler, KIND, templateId, updates);
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        payload.put("updated_at", Utils.utcNow(clock));
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), payload);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, ? extends Number> counts = referenceCounts();
        return Optional.of(rowToOut(row.get(), refCount(counts, row.get().get("template_id"))));
    }

    /**
     * Deletes a template after checking that it is not referenced, removing it from referencing gateways first.
     *
     * @param templateId template id
     * @return whether a row was deleted
     */
    public boolean delete(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return false;
        }
        gatewayPush.assertTemplateDeletable(handler, templateId, KIND);
        gatewayPush.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(TABLE, Map.of("template_id", templateId));
    }
}
