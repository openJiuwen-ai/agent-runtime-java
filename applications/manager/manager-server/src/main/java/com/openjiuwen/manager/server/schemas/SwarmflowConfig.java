/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.openjiuwen.manager.server.schemas.TemplateSchemaParser.Spec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/template_schemas.py.
 *
 * <p>Python model {@code SwarmflowConfig(BaseModel)} with {@code model_config = ConfigDict(extra="forbid")}.
 *
 * Swarmflow enterprise policy (JSON column): key allow-list plus value constraints, shared by create, update and
 * output.
 *
 * <p>Only bool/int fields with {@code extra="forbid"}: any unknown key, string value or out-of-range number is
 * rejected with 422 before storage, without relying on the free-text safety check. The two agent caps are required
 * domains: a missing key or an explicit null (the stored shape of the old schema's {@code model_dump}) falls back
 * to 8/32. The per-workflow cap must not exceed the total hard cap; that relation is checked by the service layer
 * only when those two values are actually changed (see core/quota/team_swarmflow_policy.py), so stored out-of-range
 * rows are echoed unchanged (toggling the switch, editing unrelated fields) and old data never blocks an edit.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param allowed Python field {@code allowed: bool} (default {@code true}).
 * @param defaultEnabled Python field {@code default_enabled: bool} (default {@code false}).
 * @param maxWorkflows Python field {@code max_workflows: int} (default {@code 16}).
 * @param agentsPerRun Python field {@code agents_per_run: int} (default {@code 8}).
 * @param maxAgentsTotal Python field {@code max_agents_total: int} (default {@code 32}).
 * @param swarmflowBudget Python field {@code swarmflow_budget: int | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record SwarmflowConfig(
    boolean allowed,
    boolean defaultEnabled,
    int maxWorkflows,
    int agentsPerRun,
    int maxAgentsTotal,
    Integer swarmflowBudget,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "allowed", "default_enabled", "max_workflows", "agents_per_run", "max_agents_total", "swarmflow_budget");

    private static final Spec S_ALLOWED = Spec.bool();
    private static final Spec S_DEFAULT_ENABLED = Spec.bool();
    private static final Spec S_MAX_WORKFLOWS = Spec.integer().ge(1).le(10000);
    private static final Spec S_AGENTS_PER_RUN = Spec.integer().ge(1).le(10000);
    private static final Spec S_MAX_AGENTS_TOTAL = Spec.integer().ge(1).le(100000);
    private static final Spec S_SWARMFLOW_BUDGET = Spec.integer().ge(1).le(CommonSchemas.INT32_MAX).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public SwarmflowConfig {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param allowed Python {@code allowed}
     * @param defaultEnabled Python {@code default_enabled}
     * @param maxWorkflows Python {@code max_workflows}
     * @param agentsPerRun Python {@code agents_per_run}
     * @param maxAgentsTotal Python {@code max_agents_total}
     * @param swarmflowBudget Python {@code swarmflow_budget}
     */
    public SwarmflowConfig(
        boolean allowed, boolean defaultEnabled, int maxWorkflows, int agentsPerRun, int maxAgentsTotal,
        Integer swarmflowBudget) {
        this(allowed, defaultEnabled, maxWorkflows, agentsPerRun, maxAgentsTotal, swarmflowBudget, null);
    }

    /**
     * Python {@code SwarmflowConfig.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static SwarmflowConfig modelValidate(Object input) {
        // mode="before": a missing or explicit null agent cap falls back to the default (8/32).
        Object source = input;
        if (input instanceof Map<?, ?> map) {
            Map<Object, Object> filtered = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                boolean cap = "agents_per_run".equals(entry.getKey())
                    || "max_agents_total".equals(entry.getKey());
                if (!(cap && entry.getValue() == null)) {
                    filtered.put(entry.getKey(), entry.getValue());
                }
            }
            source = filtered;
        }
        TemplateSchemaParser p = TemplateSchemaParser.start(source, "SwarmflowConfig", FIELDS, false, true);
        Boolean allowed = p.field("allowed", S_ALLOWED, false, () -> true);
        Boolean defaultEnabled = p.field("default_enabled", S_DEFAULT_ENABLED, false, () -> false);
        Integer maxWorkflows = p.field("max_workflows", S_MAX_WORKFLOWS, false, () -> 16);
        Integer agentsPerRun = p.field("agents_per_run", S_AGENTS_PER_RUN, false, () -> 8);
        Integer maxAgentsTotal = p.field("max_agents_total", S_MAX_AGENTS_TOTAL, false, () -> 32);
        Integer swarmflowBudget = p.field("swarmflow_budget", S_SWARMFLOW_BUDGET, false, null);
        p.finish();
        SwarmflowConfig value = new SwarmflowConfig(
            allowed, defaultEnabled, maxWorkflows, agentsPerRun, maxAgentsTotal, swarmflowBudget, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "allowed", allowed, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "default_enabled", defaultEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "max_workflows", maxWorkflows, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "agents_per_run", agentsPerRun, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "max_agents_total", maxAgentsTotal, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "swarmflow_budget", swarmflowBudget, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
