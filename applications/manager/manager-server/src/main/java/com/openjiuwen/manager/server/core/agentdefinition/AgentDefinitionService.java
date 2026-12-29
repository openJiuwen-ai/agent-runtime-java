/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.agentdefinition;

import com.openjiuwen.manager.server.core.userconsole.AgentIdentity;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.AgentDefinitionListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of manager_server/core/agent_definition/service.py (AgentDefinitionService).
 *
 * <p>Hand-maintained agent templates: list, create, rename, delete.
 *
 * @since 2026-12-18
 */
@Component
public class AgentDefinitionService {
    private static final int MAX_PAGE_SIZE = 200;

    /** Python default {@code [("agent_name", False)]}. */
    private static final List<Map.Entry<String, Boolean>> DEFAULT_ORDER_BY = List.of(Map.entry("agent_name", false));

    /**
     * Python {@code _write_lock()}: serialises write operations inside one process. Name uniqueness is checked
     * by the application, so concurrent "check then insert" must be avoided. Python keeps one lock per event
     * loop; production has a single loop, so one process-wide lock is equivalent.
     */
    private static final ReentrantLock WRITE_LOCK = new ReentrantLock();

    private final DbHandler handler;

    private final Service module;

    /**
     * Creates the service.
     *
     * @param handler database handler (Python {@code get_db_handler()})
     * @param module module-level helpers of service.py
     */
    public AgentDefinitionService(DbHandler handler, Service module) {
        this.handler = handler;
        this.module = module;
    }

    /**
     * Lists agent templates: paged, optional substring search on name and id, whitelisted sort.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> list(AgentDefinitionListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), MAX_PAGE_SIZE);
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                Service.ALLOWED_SORT_FIELDS, DEFAULT_ORDER_BY);
        Service.TemplateNameMaps names = module.templateNameMaps();
        String searchQuery = query.search() == null ? "" : query.search().strip();
        List<Map<String, Object>> pageItems = new ArrayList<>();
        long total;
        int offset = (page - 1) * pageSize;
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(Service.TABLE, Map.of(), Service.MAX_ROWS, 0,
                    orderBy);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (Service.matchesSearch(row, searchQuery)) {
                    items.add(Service.outWithNames(row, names));
                }
            }
            total = items.size();
            if (offset < items.size()) {
                pageItems.addAll(items.subList(offset, Math.min(offset + pageSize, items.size())));
            }
        } else {
            List<Map<String, Object>> rows = handler.listRecords(Service.TABLE, Map.of(), pageSize, offset,
                    orderBy);
            for (Map<String, Object> row : rows) {
                pageItems.add(Service.outWithNames(row, names));
            }
            total = handler.countRecords(Service.TABLE, Map.of());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", pageItems);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Creates an agent template for an (agent config template, runtime template) pair.
     *
     * @param agentConfigTemplateId agent config template id
     * @param runtimeTemplateId runtime template id
     * @param agentName agent name
     * @return the API view of the new row
     * @throws TemplateUnavailable when the ids are invalid or a template is missing or disabled
     * @throws IllegalArgumentException when the name is blank (Python {@code ValueError})
     * @throws AgentDefinitionExists when a row for the pair already exists
     * @throws AgentNameDuplicated when another row has the same name (case-insensitive)
     */
    public Map<String, Object> create(String agentConfigTemplateId, String runtimeTemplateId, String agentName) {
        String cfgId = agentConfigTemplateId == null ? "" : agentConfigTemplateId.strip();
        String rtId = runtimeTemplateId == null ? "" : runtimeTemplateId.strip();
        String name = agentName == null ? "" : agentName.strip();
        String agentId = tryBuildAgentId(rtId, cfgId)
                .orElseThrow(() -> new TemplateUnavailable("template ids are invalid"));
        Optional<Map<String, Object>> cfg = handler.get(Service.CFG, Map.of("template_id", cfgId));
        if (cfg.isEmpty() || !Service.truthy(cfg.get().getOrDefault("enabled", false))) {
            throw new TemplateUnavailable("agent config template is unavailable");
        }
        Optional<Map<String, Object>> rt = handler.get(Service.RT, Map.of("template_id", rtId));
        if (rt.isEmpty() || !Service.truthy(rt.get().getOrDefault("enabled", false))) {
            throw new TemplateUnavailable("runtime template is unavailable");
        }
        if (name.isEmpty()) {
            throw new IllegalArgumentException("agent_name must not be empty");
        }

        Map<String, Object> row;
        WRITE_LOCK.lock();
        try {
            if (handler.get(Service.TABLE, Map.of("agent_id", agentId)).isPresent()) {
                throw new AgentDefinitionExists(agentId);
            }
            assertNameFree(name, null);
            Object now = Utils.utcNow();
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("agent_id", agentId);
            values.put("agent_name", name);
            values.put("agent_config_template_id", cfgId);
            values.put("runtime_template_id", rtId);
            values.put("agent_config_template_name", null);
            values.put("runtime_template_name", null);
            values.put("deleted", false);
            values.put("deleted_reason", null);
            values.put("created_at", now);
            values.put("updated_at", now);
            try {
                row = handler.create(Service.TABLE, values);
            } catch (DataIntegrityViolationException exc) {
                // A concurrent insert hit the unique index: treat it as a duplicate pair instead of a 500.
                AgentDefinitionExists exists = new AgentDefinitionExists(agentId);
                exists.initCause(exc);
                throw exists;
            }
        } finally {
            WRITE_LOCK.unlock();
        }
        return Service.agentDefinitionOut(row,
                Service.emptyToNull(Service.text(cfg.get().get("template_name"))),
                Service.emptyToNull(Service.text(rt.get().get("template_name"))));
    }

    /**
     * Renames an agent template.
     *
     * @param agentId agent id
     * @param agentName new name
     * @return the API view, or empty when the row does not exist
     * @throws AgentNameDuplicated when another row has the same name (case-insensitive)
     */
    public Optional<Map<String, Object>> rename(String agentId, String agentName) {
        String name = agentName.strip();
        Optional<Map<String, Object>> updated;
        WRITE_LOCK.lock();
        try {
            if (handler.get(Service.TABLE, Map.of("agent_id", agentId)).isEmpty()) {
                return Optional.empty();
            }
            assertNameFree(name, agentId);
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("agent_name", name);
            values.put("updated_at", Utils.utcNow());
            updated = handler.update(Service.TABLE, Map.of("agent_id", agentId), values);
        } finally {
            WRITE_LOCK.unlock();
        }
        if (updated.isEmpty()) {
            return Optional.empty();
        }
        Service.TemplateNameMaps names = module.templateNameMaps();
        return Optional.of(Service.outWithNames(updated.get(), names));
    }

    /**
     * Deletes an agent template.
     *
     * @param agentId agent id
     * @return false when the row does not exist
     */
    public boolean delete(String agentId) {
        if (handler.get(Service.TABLE, Map.of("agent_id", agentId)).isEmpty()) {
            return false;
        }
        handler.delete(Service.TABLE, Map.of("agent_id", agentId));
        return true;
    }

    /**
     * Python {@code try_build_agent_identity(rt_id, cfg_id)[0]}: the stable agent id of the template pair, or
     * empty when the agent config template id is blank or either id is not a UUID.
     */
    private static Optional<String> tryBuildAgentId(String runtimeTemplateId, String agentTemplateId) {
        if (agentTemplateId.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(AgentIdentity.buildAgentId(runtimeTemplateId, agentTemplateId));
        } catch (IllegalArgumentException exc) {
            return Optional.empty();
        }
    }

    /** Python {@code _assert_name_free}: case-insensitive name uniqueness across all rows. */
    private void assertNameFree(String name, String skipAgentId) {
        String key = Service.casefold(name);
        List<Map<String, Object>> rows = handler.listRecords(Service.TABLE, Map.of(), Service.MAX_ROWS, 0);
        for (Map<String, Object> other : rows) {
            if (skipAgentId != null && !skipAgentId.isEmpty()
                    && Service.text(other.get("agent_id")).equals(skipAgentId)) {
                continue;
            }
            if (Service.casefold(Service.text(other.get("agent_name"))).equals(key)) {
                throw new AgentNameDuplicated(name);
            }
        }
    }
}
