/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

/**
 * The {@code template_ref} slots of an Agent template (design D7).
 *
 * <p>The wire name is the JSON key inside {@code agent_template.template_ref} and must match the e2a protocol
 * package's {@code template_slots.py} verbatim: the gateway writes it, the instance reads it. Each slot maps
 * to the entity table the references point at and to the column that carries the referenced template ids.
 *
 * <p>The slots read here are the model, MCP, permissions, embedding and skill ones, the in-repository
 * string slots React, execution guard, advanced config, source config and extension config, and the A2A
 * access policy. A2UI and recommendation stay out (they belong to the separate agent work item).
 *
 * @since 2026-12-22
 */
public enum TemplateSlot {

    /** The default chat model; also carries the video, audio, vision and image-gen rows of one instance. */
    DEFAULT_MODEL("default_model", "model_template", "template_id"),

    /** The embedding model row. */
    EMBEDDING_MODEL("embedding_model", "embedding_template", "template_id"),

    /** The prebuilt skill rows; loaded for the skill subsystem, not applied by the config merger yet. */
    SKILL_PREBUILT("skill_prebuilt", "skill_prebuilt_template", "template_id"),

    /** The MCP servers; replaces the local MCP configuration wholesale. */
    MCP("mcp", "mcp_template", "template_id"),

    /** The permission policy; replaces the local policy body when a template applies. */
    PERMISSIONS("permissions", "permissions_template", "template_id"),

    /** The react policy; its data merges into the harness iteration and task-loop settings. */
    REACT("react", "react_template", "template_id"),

    /** The execution guard; loaded for later use, not applied by the Java harness yet. */
    EXECUTION_GUARD("execution_guard", "execution_guard_template", "template_id"),

    /** The advanced switches; the single-value slot keeps only the first reference, like the Python loader. */
    ADVANCED_CONFIG("advanced_config", "advanced_config_template", "template_id"),

    /** The data source configuration; loaded for later use, no Java consumer yet. */
    SOURCE_CONFIG("source_config", "source_config_template", "template_id"),

    /** The extension configuration; loaded for later use, no Java consumer yet. */
    EXTENSION_CONFIG("extension_config", "extension_config_template", "template_id"),

    /** The A2A access policy; a single literal policy id only, as in the Python loader. */
    A2A_ACCESS_POLICY("a2a_access_policy", "a2a_access_policy_template", "policy_id");

    private final String wireName;
    private final String table;
    private final String idColumn;

    TemplateSlot(String wireName, String table, String idColumn) {
        this.wireName = wireName;
        this.table = table;
        this.idColumn = idColumn;
    }

    /**
     * Returns the JSON key inside {@code agent_template.template_ref}.
     *
     * @return the JSON key inside {@code agent_template.template_ref}
     */
    public String wireName() {
        return wireName;
    }

    /**
     * Returns the entity table the slot references point at.
     *
     * @return the entity table the slot references point at
     */
    public String table() {
        return table;
    }

    /**
     * Returns the column that carries the referenced template ids.
     *
     * @return the column that carries the referenced template ids
     */
    public String idColumn() {
        return idColumn;
    }

    /**
     * Resolves a {@code template_ref} key to its slot.
     *
     * @param wireName the JSON key, never null
     * @return the slot
     * @throws IllegalArgumentException when the key names no known slot
     */
    public static TemplateSlot fromWire(String wireName) {
        for (TemplateSlot slot : values()) {
            if (slot.wireName.equals(wireName)) {
                return slot;
            }
        }
        throw new IllegalArgumentException("unknown template_ref slot: " + wireName);
    }
}
