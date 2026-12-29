/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Port of manager_server/core/import_export/registry.py.
 *
 * <p>Registry of import/export adapters. The Python module-level singleton {@code adapter_registry}
 * is this Spring bean; adapters register themselves (e.g. from {@code @PostConstruct}) the way the
 * Python modules call {@code adapter_registry.register(...)} at import time.
 */
@Component
public class AdapterRegistry {

    private final Map<String, ImportExportAdapter> adapters = new ConcurrentHashMap<>();

    /**
     * Registers an adapter under its normalised resource type.
     *
     * @param adapter adapter
     * @throws IllegalArgumentException when the resource type is blank or already registered
     */
    public synchronized void register(ImportExportAdapter adapter) {
        String key = normalize(adapter.resourceType());
        if (key.isEmpty()) {
            throw new IllegalArgumentException("resource_type is required");
        }
        if (adapters.containsKey(key)) {
            throw new IllegalArgumentException("import/export adapter already registered: " + key);
        }
        adapters.put(key, adapter);
    }

    /**
     * Looks up an adapter.
     *
     * @param resourceType resource type (case-insensitive, trimmed)
     * @return adapter
     * @throws NoSuchElementException (Python {@code KeyError}) when no adapter is registered; the router maps
     *                                it to 404 with the message as detail
     */
    public ImportExportAdapter get(String resourceType) {
        String key = normalize(resourceType);
        ImportExportAdapter adapter = adapters.get(key);
        if (adapter == null) {
            // Python str(KeyError(msg)) renders the message quoted.
            throw new NoSuchElementException("'unsupported import/export resource type: " + key + "'");
        }
        return adapter;
    }

    /**
     * Returns the registered resource types in sorted order.
     *
     * @return sorted resource types
     */
    public List<String> formats() {
        List<String> keys = new ArrayList<>(adapters.keySet());
        keys.sort(null);
        return keys;
    }

    private static String normalize(String resourceType) {
        return (resourceType == null ? "" : resourceType).strip().toLowerCase(Locale.ROOT);
    }
}
