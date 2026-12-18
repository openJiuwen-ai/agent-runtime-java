/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/template/a2a_discovery_settings.py.
 *
 * <p>Manager-owned A2A discovery network settings (a single row with {@code settings_id = "global"}).
 *
 * @since 2026-12-18
 */
@Service
public class A2ADiscoverySettingsService {
    private static final String TABLE = TemplateModels.A2A_DISCOVERY_SETTINGS_TABLE_DEF.tableName();

    private static final String SETTINGS_ID = "global";

    private static final String A2A_OUTBOUND_KIND = "a2a_outbound_templates";

    private final DbHandler handler;

    /** Lazy lookup: Python imports the push module inside {@code sync} to break the import cycle. */
    private final ObjectProvider<PushTemplateToGateway> pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param pushTemplateToGateway lazily resolved gateway push helper (it depends on this service itself)
     */
    @Autowired
    public A2ADiscoverySettingsService(DbHandler handler, ObjectProvider<PushTemplateToGateway> pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    /**
     * Creates a read/update-only service on an explicit handler (Python {@code A2ADiscoverySettingsService(handler)}
     * as used by the push module); {@link #sync} is not available on such an instance.
     *
     * @param handler database handler
     */
    public A2ADiscoverySettingsService(DbHandler handler) {
        this(handler, null);
    }

    /**
     * Reads the settings; all flags default to false when no row exists.
     *
     * @return current settings
     */
    public A2ADiscoverySettingsBody get() {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("settings_id", SETTINGS_ID));
        if (row.isEmpty()) {
            return new A2ADiscoverySettingsBody(false, false, false);
        }
        return new A2ADiscoverySettingsBody(
                truthy(row.get().get("allow_http")),
                truthy(row.get().get("allow_private_network")),
                truthy(row.get().get("allow_public_http")));
    }

    /**
     * Upserts the settings row.
     *
     * @param body new settings
     * @return the stored settings ({@code body})
     */
    public A2ADiscoverySettingsBody update(A2ADiscoverySettingsBody body) {
        Object now = Utils.utcNow();
        Map<String, Object> values = body.modelDump();
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("settings_id", SETTINGS_ID));
        if (existing.isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("settings_id", SETTINGS_ID);
            row.putAll(values);
            row.put("created_at", now);
            row.put("updated_at", now);
            handler.create(TABLE, row);
        } else {
            Map<String, Object> updates = new LinkedHashMap<>(values);
            updates.put("updated_at", now);
            handler.update(TABLE, Map.of("settings_id", SETTINGS_ID), updates);
        }
        return body;
    }

    /**
     * Pushes the network policy to every gateway that references an A2A outbound template.
     *
     * <p>Retryable projection delivery; the settings and the local disabling are committed first. Every outbound
     * template is attempted; the first failure is rethrown at the end.
     *
     * @param body settings to project
     */
    public void sync(A2ADiscoverySettingsBody body) {
        if (pushTemplateToGateway == null) {
            throw new IllegalStateException("A2ADiscoverySettingsService.sync needs the Spring-managed instance");
        }
        PushTemplateToGateway push = pushTemplateToGateway.getObject();
        int offset = 0;
        List<RuntimeException> errors = new ArrayList<>();
        Map<String, Object> networkPolicy = body.modelDump();
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(
                    TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName(), Map.of(),
                    A2aOutboundTemplate.REFERENCE_SCAN_PAGE_SIZE, offset, List.of(Map.entry("id", false)));
            for (Map<String, Object> row : rows) {
                try {
                    push.updateTemplateOnReferencingGateways(
                            handler, A2A_OUTBOUND_KIND, String.valueOf(row.get("template_id")),
                            A2aOutboundTemplate.rowToUpdateSync(row), networkPolicy, true);
                } catch (RuntimeException exc) {
                    // Mirrors Python "except Exception": collect and continue with the next template.
                    errors.add(exc);
                }
            }
            if (rows.size() < A2aOutboundTemplate.REFERENCE_SCAN_PAGE_SIZE) {
                break;
            }
            offset += rows.size();
        }
        if (!errors.isEmpty()) {
            throw errors.get(0);
        }
    }

    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        return true;
    }
}
