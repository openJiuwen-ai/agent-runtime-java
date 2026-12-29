/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Fixtures of the agent / A2A / service-config template tests: the database part of the Python
 * {@code manager_api} fixture (tests/unit_tests/manager/conftest.py) on a temp-file SQLite database, plus row
 * helpers for instances and resource bindings.
 *
 * @since 2026-12-18
 */
final class ServiceTemplateFixture {
    private ServiceTemplateFixture() {
    }

    /**
     * Opens a SQLite file database under {@code dir} and creates every manager table.
     *
     * @param dir temporary directory
     * @return connected handler
     */
    static SQLiteHandler newHandler(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("manager_ut.db").toString());
        handler.initDatabase();
        handler.connect();
        for (TableDefinition tableDef : TableInit.ALL_TABLE_DEFINITIONS) {
            handler.initTable(tableDef);
        }
        return handler;
    }

    /**
     * Provider that always yields {@code bean}.
     *
     * @param type bean type
     * @param bean bean instance
     * @param <T> bean type
     * @return object provider
     */
    static <T> ObjectProvider<T> provider(Class<T> type, T bean) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("bean", bean);
        return factory.getBeanProvider(type);
    }

    /**
     * Provider without a bean (the {@code getIfAvailable(default)} path).
     *
     * @param type bean type
     * @param <T> bean type
     * @return empty object provider
     */
    static <T> ObjectProvider<T> emptyProvider(Class<T> type) {
        return new StaticListableBeanFactory().getBeanProvider(type);
    }

    /**
     * Inserts an {@code instance_info} row (Python {@code manager_api.create_instance()} + status update).
     *
     * @param handler database handler
     * @param clusterId cluster id
     * @param clusterName cluster name
     * @param runtimeStatus runtime status
     * @param gatewayStatus gateway status
     */
    static void createInstance(DbHandler handler, String clusterId, String clusterName, String runtimeStatus,
            String gatewayStatus) {
        OffsetDateTime now = Utils.utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", clusterId);
        row.put("cluster_name", clusterName);
        row.put("namespace", "default");
        row.put("gateway_host", "http://127.0.0.1:18080/" + clusterId);
        row.put("gateway_status", gatewayStatus);
        row.put("runtime_host", "http://127.0.0.1:18081/" + clusterId);
        row.put("runtime_status", runtimeStatus);
        row.put("space_id", "default");
        row.put("created_at", now);
        row.put("created_by", "ut-tester");
        row.put("updated_at", now);
        handler.create("instance_info", row);
    }

    /**
     * Inserts an {@code instance_service_resource} row binding a runtime template to an instance.
     *
     * @param handler database handler
     * @param clusterId cluster id
     * @param templateId service config template id
     */
    static void bindServiceTemplate(DbHandler handler, String clusterId, String templateId) {
        OffsetDateTime now = Utils.utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("resource_id", "binding-" + clusterId);
        row.put("cluster_id", clusterId);
        row.put("ref_template_id", templateId);
        row.put("resource_name", "runtime");
        row.put("priority", 0);
        row.put("enabled", true);
        row.put("granted_by", "admin");
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create("instance_service_resource", row);
    }

    /**
     * Inserts an {@code instance_agent_resource} row referencing an agent template.
     *
     * @param handler database handler
     * @param clusterId cluster id
     * @param templateId agent template id
     * @param resourceId resource id
     */
    static void bindAgentTemplate(DbHandler handler, String clusterId, String templateId, String resourceId) {
        OffsetDateTime now = Utils.utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", clusterId);
        row.put("resource_id", resourceId);
        row.put("resource_name", resourceId);
        row.put("ref_template_id", templateId);
        row.put("enabled", true);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create("instance_agent_resource", row);
    }

    /**
     * Builds an insertion-ordered map (null values allowed) from alternating keys and values.
     *
     * @param kv keys and values
     * @return map
     */
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }
}
