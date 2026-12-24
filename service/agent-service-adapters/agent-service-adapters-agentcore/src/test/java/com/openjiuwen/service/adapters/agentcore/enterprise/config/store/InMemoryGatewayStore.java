/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.TemplateSlot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-memory {@link GatewayStore} for tests: rows are plain maps, only enabled rows are answered, and the
 * lookup counts let a test assert how often the cache missed.
 */
public final class InMemoryGatewayStore implements GatewayStore {

    private final Map<String, Map<String, Object>> instanceResources = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> agentTemplates = new LinkedHashMap<>();
    private final Map<TemplateSlot, Map<String, Map<String, Object>>> templates = new LinkedHashMap<>();
    private final AtomicInteger instanceResourceLookups = new AtomicInteger();
    private final AtomicInteger agentTemplateLookups = new AtomicInteger();
    private final AtomicInteger templateEntityLookups = new AtomicInteger();

    public void putInstanceResource(String resourceId, Map<String, Object> row) {
        instanceResources.put(resourceId, new LinkedHashMap<>(row));
    }

    public void putAgentTemplate(String templateId, Map<String, Object> row) {
        agentTemplates.put(templateId, new LinkedHashMap<>(row));
    }

    public void removeAgentTemplate(String templateId) {
        agentTemplates.remove(templateId);
    }

    public void putTemplate(TemplateSlot slot, String templateId, Map<String, Object> row) {
        templates.computeIfAbsent(slot, ignored -> new LinkedHashMap<>())
                .put(templateId, new LinkedHashMap<>(row));
    }

    public int instanceResourceLookups() {
        return instanceResourceLookups.get();
    }

    public int agentTemplateLookups() {
        return agentTemplateLookups.get();
    }

    public int templateEntityLookups() {
        return templateEntityLookups.get();
    }

    @Override
    public Optional<Map<String, Object>> findInstanceAgentResource(String resourceId) {
        instanceResourceLookups.incrementAndGet();
        return Optional.ofNullable(instanceResources.get(resourceId))
                .filter(row -> Boolean.TRUE.equals(row.get("enabled")));
    }

    @Override
    public Optional<Map<String, Object>> findAgentTemplate(String templateId) {
        agentTemplateLookups.incrementAndGet();
        return Optional.ofNullable(agentTemplates.get(templateId))
                .filter(row -> Boolean.TRUE.equals(row.get("enabled")));
    }

    @Override
    public List<Map<String, Object>> findEnabledTemplates(TemplateSlot slot, Collection<String> templateIds) {
        templateEntityLookups.incrementAndGet();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String id : templateIds) {
            Map<String, Object> row = templates.getOrDefault(slot, Map.of()).get(id);
            if (row != null && Boolean.TRUE.equals(row.get("enabled"))) {
                rows.add(row);
            }
        }
        return rows;
    }

    @Override
    public void close() {
        // Nothing to release.
    }
}
