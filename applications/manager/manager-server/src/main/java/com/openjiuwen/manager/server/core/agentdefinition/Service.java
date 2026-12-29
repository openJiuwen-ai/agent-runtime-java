/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.agentdefinition;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.AgentDefinitionModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/agent_definition/service.py (module-level functions and constants).
 *
 * <p>Agent templates ({@code agent_definition}) are maintained by hand: list, create, rename, delete. An
 * administrator creates a row by choosing an agent config template and a runtime template; {@code agent_id} is
 * still derived deterministically from that pair. The name can be changed, the pair cannot.
 *
 * <p>Functions that touch the database are instance methods of this bean; the pure helpers are static.
 *
 * @since 2026-12-18
 */
@Component
public class Service {
    /** Python {@code _TABLE}. */
    static final String TABLE = AgentDefinitionModels.AGENT_DEFINITION_TABLE_DEF.tableName();

    /** Python {@code _CFG}: the agent config template table. */
    static final String CFG = TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _RT}: the runtime (service config) template table. */
    static final String RT = TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _MAX_ROWS}. */
    static final int MAX_ROWS = 100_000;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("agent_name", "agent_id", "created_at", "updated_at");

    private final DbHandler handler;

    /**
     * Creates the bean.
     *
     * @param handler database handler (Python {@code get_db_handler()})
     */
    public Service(DbHandler handler) {
        this.handler = handler;
    }

    /**
     * Python {@code str(value or "")}: falsy values (None, empty string, False, zero, empty collections) become
     * an empty string.
     *
     * @param value any value
     * @return the string form, or {@code ""} for falsy values
     */
    static String text(Object value) {
        if (!truthy(value)) {
            return "";
        }
        return String.valueOf(value);
    }

    /**
     * Python {@code bool(value)} for the values a DB row can hold.
     *
     * @param value any value
     * @return Python truthiness
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof CharSequence s) {
            return !s.isEmpty();
        }
        if (value instanceof BigDecimal d) {
            return d.signum() != 0;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code str.casefold()} approximation: upper- then lower-casing folds e.g. "ß" to "ss".
     *
     * @param value text
     * @return case-folded text
     */
    static String casefold(String value) {
        return value.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    /**
     * Python {@code agent_definition_out}: the API view of an {@code agent_definition} row.
     *
     * @param row database row
     * @param configTemplateName live agent config template name, or null
     * @param runtimeTemplateName live runtime template name, or null
     * @return the API view (insertion-ordered)
     */
    public static Map<String, Object> agentDefinitionOut(Map<String, Object> row, String configTemplateName,
            String runtimeTemplateName) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agent_id", text(row.get("agent_id")));
        out.put("agent_name", text(row.get("agent_name")));
        out.put("agent_config_template_id", text(row.get("agent_config_template_id")));
        out.put("agent_config_template_name", configTemplateName);
        out.put("runtime_template_id", text(row.get("runtime_template_id")));
        out.put("runtime_template_name", runtimeTemplateName);
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return out;
    }

    /**
     * Python {@code agent_definition_out(row)} without template names.
     *
     * @param row database row
     * @return the API view
     */
    public static Map<String, Object> agentDefinitionOut(Map<String, Object> row) {
        return agentDefinitionOut(row, null, null);
    }

    /**
     * Python {@code _matches_search}: case-insensitive substring match on agent name and agent id.
     *
     * @param row database row
     * @param query search text
     * @return whether the row matches (always true for a blank query)
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        return text(row.get("agent_name")).toLowerCase(Locale.ROOT).contains(needle)
                || text(row.get("agent_id")).toLowerCase(Locale.ROOT).contains(needle);
    }

    /**
     * Python {@code _template_name_maps}: reads template names by template id live, so lists never use the
     * name snapshot stored in the table.
     *
     * @return (agent config template id to name, runtime template id to name)
     */
    TemplateNameMaps templateNameMaps() {
        List<Map<String, Object>> cfgRows = handler.listRecords(CFG, Map.of(), MAX_ROWS, 0);
        List<Map<String, Object>> rtRows = handler.listRecords(RT, Map.of(), MAX_ROWS, 0);
        return new TemplateNameMaps(nameMap(cfgRows), nameMap(rtRows));
    }

    private static Map<String, String> nameMap(List<Map<String, Object>> rows) {
        Map<String, String> names = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            names.put(text(row.get("template_id")), text(row.get("template_name")));
        }
        return names;
    }

    /**
     * Python {@code _out_with_names}: the API view with live template names (empty names become null).
     *
     * @param row database row
     * @param names live template names
     * @return the API view
     */
    static Map<String, Object> outWithNames(Map<String, Object> row, TemplateNameMaps names) {
        String cfgId = text(row.get("agent_config_template_id"));
        String rtId = text(row.get("runtime_template_id"));
        return agentDefinitionOut(row, emptyToNull(names.cfgNames().get(cfgId)),
                emptyToNull(names.rtNames().get(rtId)));
    }

    /** Python {@code value or None} for an optional string. */
    static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * Python {@code list_agent_definitions}: all rows, used by the user console to match names by template pair.
     *
     * @return API views of all rows
     */
    public List<Map<String, Object>> listAgentDefinitions() {
        List<Map<String, Object>> rows = handler.listRecords(TABLE, Map.of(), MAX_ROWS, 0);
        TemplateNameMaps names = templateNameMaps();
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            out.add(outWithNames(row, names));
        }
        return out;
    }

    /**
     * Python {@code count_agent_config_template_references}: number of agent template rows that reference the
     * given agent config template.
     *
     * @param templateId agent config template id
     * @return reference count, 0 for a blank id
     */
    public long countAgentConfigTemplateReferences(String templateId) {
        String tid = templateId == null ? "" : templateId.strip();
        if (tid.isEmpty()) {
            return 0;
        }
        return handler.countRecords(TABLE, Map.of("agent_config_template_id", tid));
    }

    /**
     * Python {@code count_runtime_template_references}: number of agent template rows that reference the given
     * runtime template.
     *
     * @param templateId runtime template id
     * @return reference count, 0 for a blank id
     */
    public long countRuntimeTemplateReferences(String templateId) {
        String tid = templateId == null ? "" : templateId.strip();
        if (tid.isEmpty()) {
            return 0;
        }
        return handler.countRecords(TABLE, Map.of("runtime_template_id", tid));
    }

    /**
     * Python tuple returned by {@code _template_name_maps}.
     *
     * @param cfgNames agent config template id to name
     * @param rtNames runtime template id to name
     */
    record TemplateNameMaps(Map<String, String> cfgNames, Map<String, String> rtNames) {
    }
}
