/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of foundation/audit/emitter.py (MemoryEmitter): records every emit, for unit tests. Each
 * record is a map with keys {@code severity}, {@code body} and {@code attributes}.
 *
 * @since 2026-12-18
 */
public class MemoryEmitter implements AuditEmitter {
    private final List<Map<String, Object>> records = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void emit(String severity, String body, Map<String, String> attributes) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("severity", severity);
        record.put("body", body);
        record.put("attributes", new LinkedHashMap<>(attributes));
        records.add(record);
    }

    @Override
    public void shutdown() {
        // Nothing to release: records stay readable after shutdown, as in Python.
    }

    /**
     * Recorded emits in order (live view).
     *
     * @return the records
     */
    public List<Map<String, Object>> records() {
        return records;
    }

    /**
     * Convenience accessor for the attributes of one record.
     *
     * @param index record index
     * @return the attributes of that record
     */
    @SuppressWarnings("unchecked")
    public Map<String, String> attributes(int index) {
        return (Map<String, String>) records.get(index).get("attributes");
    }

    /**
     * Drops all recorded emits.
     */
    public void clear() {
        records.clear();
    }
}
