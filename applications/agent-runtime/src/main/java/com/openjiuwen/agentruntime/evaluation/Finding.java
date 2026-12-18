/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of agent_runtime/evaluation/rules.py (dataclass Finding).
 *
 * <p>One evaluation conclusion (the atomic unit of the report and of the LLM prompt).
 *
 * @param id finding id (for example {@code S-CEIL-WASTE})
 * @param severity info | warn | critical
 * @param source rule | llm
 * @param target {@code {scope_id?, template_id?}}
 * @param field config field the suggestion applies to ("" = not field related)
 * @param current description of the current value
 * @param suggested description of the suggested value ("" = hint only, no value)
 * @param rationale rationale
 * @param evidence evidence lines
 * @param changeClass A | B | "" (not field related)
 * @param rebuildCost description of the change cost
 * @since 2026-12-18
 */
public record Finding(
        String id,
        String severity,
        String source,
        Map<String, String> target,
        String field,
        String current,
        String suggested,
        String rationale,
        List<String> evidence,
        String changeClass,
        String rebuildCost) {

    /**
     * Canonical constructor: defensive immutable copies (frozen dataclass).
     */
    public Finding {
        target = target == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(target));
        evidence = evidence == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(evidence));
        changeClass = changeClass == null ? "" : changeClass;
        rebuildCost = rebuildCost == null ? "" : rebuildCost;
    }

    /**
     * Constructor with the Python defaults {@code change_class=""} and {@code rebuild_cost=""}.
     *
     * @param id finding id
     * @param severity severity
     * @param source source
     * @param target target
     * @param field field
     * @param current current value
     * @param suggested suggested value
     * @param rationale rationale
     * @param evidence evidence lines
     */
    public Finding(String id, String severity, String source, Map<String, String> target, String field,
            String current, String suggested, String rationale, List<String> evidence) {
        this(id, severity, source, target, field, current, suggested, rationale, evidence, "", "");
    }

    /**
     * Report payload (same keys and order as Python {@code to_payload}).
     *
     * @return the payload map
     */
    public Map<String, Object> toPayload() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("severity", severity);
        out.put("source", source);
        out.put("target", new LinkedHashMap<>(target));
        out.put("field", field);
        out.put("current", current);
        out.put("suggested", suggested);
        out.put("rationale", rationale);
        out.put("evidence", new ArrayList<>(evidence));
        out.put("change_class", changeClass);
        out.put("rebuild_cost", rebuildCost);
        return out;
    }
}
