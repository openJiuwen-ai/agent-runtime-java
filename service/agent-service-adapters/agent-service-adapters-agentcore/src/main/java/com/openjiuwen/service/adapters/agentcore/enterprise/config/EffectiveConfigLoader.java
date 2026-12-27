/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.store.GatewayStore;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Loads the effective enterprise configuration of one instance (design D7; port of the Python
 * {@code load_effective_enterprise_config}).
 *
 * <p>The flow follows the Python loader: the bot id of the request is the resource id of an enabled
 * {@code instance_agent_resource} row; its {@code ref_template_id} names the enabled {@code agent_template};
 * the template's {@code template_ref} JSON maps slots to template ids, and the referenced rows are loaded per
 * slot. A missing or disabled row anywhere answers empty, because such an instance simply carries no
 * enterprise configuration.
 *
 * <p>Three caches mirror the Python values: template entities live 3600 seconds, the instance resource row
 * and the Agent template row 600 seconds. A request that carries an agent identity bypasses the Agent
 * template cache, so credentials revoked on the management side take effect on the next request.
 *
 * @since 2026-12-22
 */
public final class EffectiveConfigLoader {

    /** Lifetime of the cached template entity rows. */
    public static final Duration TEMPLATE_TTL = Duration.ofSeconds(3600);
    /** Lifetime of the cached instance resource and Agent template rows. */
    public static final Duration ROW_TTL = Duration.ofSeconds(600);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GatewayStore store;
    private final Clock clock;
    private final TtlCache instanceResources;
    private final TtlCache agentTemplates;
    private final TtlCache templateEntities;

    /**
     * Creates a loader over a store.
     *
     * @param store the store the configuration is read from
     */
    public EffectiveConfigLoader(GatewayStore store) {
        this(store, Clock.systemUTC());
    }

    /**
     * Creates a loader with a caller-supplied clock, for tests.
     *
     * @param store the store the configuration is   read from
     * @param clock the clock the cache expiry is measured with
     */
    public EffectiveConfigLoader(GatewayStore store, Clock clock) {
        this.store = java.util.Objects.requireNonNull(store, "store is required");
        this.clock = java.util.Objects.requireNonNull(clock, "clock is required");
        this.instanceResources = new TtlCache(ROW_TTL, clock);
        this.agentTemplates = new TtlCache(ROW_TTL, clock);
        this.templateEntities = new TtlCache(TEMPLATE_TTL, clock);
    }

    /**
     * Loads the rows one instance resolved to for the requested slots.
     *
     * @param botId the bot id of the request, the instance resource id; blank answers empty
     * @param slots the slots to read; the loader reads nothing else
     * @param shouldRefreshAgentTemplate whether the Agent template row bypasses its cache, which a request with an
     *                             agent identity sets
     * @return the resolved rows, empty when the instance carries no enterprise configuration
     */
    public Optional<EnterpriseEffectiveConfig> load(String botId, Set<TemplateSlot> slots,
            boolean shouldRefreshAgentTemplate) {
        if (slots == null || slots.isEmpty()) {
            throw new IllegalArgumentException("slots must not be empty");
        }
        String resourceId = text(botId);
        if (resourceId.isEmpty()) {
            return Optional.empty();
        }
        Optional<Map<String, Object>> resource = instanceResources.getOrLoad("iar:" + resourceId,
                () -> store.findInstanceAgentResource(resourceId));
        if (resource.isEmpty()) {
            return Optional.empty();
        }
        String refTemplateId = text(resource.get().get("ref_template_id"));
        if (refTemplateId.isEmpty()) {
            return Optional.empty();
        }
        Optional<Map<String, Object>> agentTemplate = shouldRefreshAgentTemplate
                ? refreshAgentTemplate(refTemplateId)
                : agentTemplates.getOrLoad("at:" + refTemplateId, () -> store.findAgentTemplate(refTemplateId));
        if (agentTemplate.isEmpty()) {
            return Optional.empty();
        }
        Map<String, List<String>> references = normalizeTemplateRef(agentTemplate.get().get("template_ref"));
        Map<TemplateSlot, List<String>> wanted = new LinkedHashMap<>();
        for (TemplateSlot slot : slots) {
            List<String> ids = references.get(slot.wireName());
            if (ids != null && !ids.isEmpty()) {
                wanted.put(slot, ids);
            }
        }
        // Port of the Python literal slot map: single-value slots keep only the first reference, and the A2A
        // access policy accepts one literal policy id only.
        List<String> advanced = wanted.get(TemplateSlot.ADVANCED_CONFIG);
        if (advanced != null && advanced.size() > 1) {
            wanted.put(TemplateSlot.ADVANCED_CONFIG, List.of(advanced.get(0)));
        }
        List<String> policy = wanted.get(TemplateSlot.A2A_ACCESS_POLICY);
        if (policy != null && (policy.size() != 1 || policy.get(0).startsWith("${")
                || policy.get(0).toLowerCase(java.util.Locale.ROOT).contains(" or "))) {
            wanted.remove(TemplateSlot.A2A_ACCESS_POLICY);
        }
        // Like the Python loader: an Agent template that references none of the requested slots carries no
        // configuration for this request, while a referenced slot whose rows are missing stays present and empty.
        if (wanted.isEmpty()) {
            return Optional.empty();
        }
        Map<TemplateSlot, List<Map<String, Object>>> entities = new LinkedHashMap<>();
        for (Map.Entry<TemplateSlot, List<String>> entry : wanted.entrySet()) {
            entities.put(entry.getKey(), fetchSlotEntities(entry.getKey(), entry.getValue()));
        }
        return Optional.of(new EnterpriseEffectiveConfig(resourceId, refTemplateId, Map.copyOf(entities)));
    }

    /**
     * Reads the Agent template row past its cache and keeps the cache in step with what was read: a row
     * that came back replaces the cached copy and a row that is gone removes it, so a later request without
     * an agent identity does not fall back to the row cached before.
     *
     * @param refTemplateId the id of the Agent template to read
     * @return the template row, empty when the row is gone
     */
    private Optional<Map<String, Object>> refreshAgentTemplate(String refTemplateId) {
        String key = "at:" + refTemplateId;
        Optional<Map<String, Object>> row = store.findAgentTemplate(refTemplateId);
        if (row.isPresent()) {
            agentTemplates.put(key, row.get());
        } else {
            agentTemplates.remove(key);
        }
        return row;
    }

    /**
     * Drops every cache; the next load reads the database again.
     */
    public void invalidate() {
        instanceResources.invalidate();
        agentTemplates.invalidate();
        templateEntities.invalidate();
    }

    private List<Map<String, Object>> fetchSlotEntities(TemplateSlot slot, List<String> templateIds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String templateId : templateIds) {
            Optional<Map<String, Object>> row = templateEntities.getOrLoad(slot.table() + ":" + templateId,
                    () -> store.findEnabledTemplates(slot, List.of(templateId)).stream().findFirst());
            row.ifPresent(rows::add);
        }
        return rows;
    }

    /**
     * Ports the protocol package's {@code normalize_template_ref}: the value must be a JSON object of
     * {@code slot: [id, ...]}, empty and blank ids are dropped, duplicates keep their first position.
     *
     * @param raw the value to normalize
     * @return the slot to its list of ids, with blank and duplicate ids removed
     * @throws IllegalStateException when the value is a string that is not valid JSON
     */
    private Map<String, List<String>> normalizeTemplateRef(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        Map<?, ?> map;
        if (raw instanceof Map<?, ?> direct) {
            map = direct;
        } else if (raw instanceof String text && !text.isBlank()) {
            try {
                map = JSON.readValue(text, Map.class);
            } catch (Exception error) {
                throw new IllegalStateException("agent_template.template_ref is not valid JSON", error);
            }
        } else {
            return Map.of();
        }
        Map<String, List<String>> normalized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String slot = String.valueOf(entry.getKey()).strip();
            Object refs = entry.getValue();
            if (slot.isEmpty() || refs == null) {
                continue;
            }
            if (!(refs instanceof List<?> list)) {
                throw new IllegalStateException("template_ref[" + slot + "] must be a list");
            }
            List<String> ids = new ArrayList<>();
            for (Object item : list) {
                String id = item == null ? "" : String.valueOf(item).strip();
                if (!id.isEmpty() && !ids.contains(id)) {
                    ids.add(id);
                }
            }
            if (!ids.isEmpty()) {
                normalized.put(slot, ids);
            }
        }
        return normalized;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
