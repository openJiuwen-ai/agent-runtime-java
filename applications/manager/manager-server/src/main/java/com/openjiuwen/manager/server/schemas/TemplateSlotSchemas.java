/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Port of manager_server/schemas/template_slot_schemas.py.
 *
 * <p>{@code template_ref} slot constants (no dependency on template_ref or policy schemas). The Python
 * {@code Literal} type aliases are ported as ordered value lists ({@link #DEFAULT_TEMPLATE_MAPPING_TYPE_LITERAL},
 * {@link #MAPPING_SCOPE_TYPE_LITERAL}); validate wire values with {@code contains}. Sets keep the Python tuple
 * order for deterministic iteration.
 *
 * @since 2026-12-18
 */
public final class TemplateSlotSchemas {
    /** Skill prebuilt slot. */
    public static final String SKILL_PREBUILT_SLOT = "skill_prebuilt";
    /** Extension config slot. */
    public static final String EXTENSION_CONFIG_SLOT = "extension_config";
    /** MCP slot. */
    public static final String MCP_SLOT = "mcp";
    /** Source config slot. */
    public static final String SOURCE_CONFIG_SLOT = "source_config";
    /** Embedding model slot. */
    public static final String EMBEDDING_MODEL_SLOT = "embedding_model";
    /** Permissions slot. */
    public static final String PERMISSIONS_SLOT = "permissions";
    /** Execution guard slot. */
    public static final String EXECUTION_GUARD_SLOT = "execution_guard";
    /** Advanced config slot. */
    public static final String ADVANCED_CONFIG_SLOT = "advanced_config";
    /** A2UI slot. */
    public static final String A2UI_SLOT = "a2ui";
    /** Recommendation slot. */
    public static final String RECOMMENDATION_SLOT = "recommendation";
    /** ReAct slot. */
    public static final String REACT_SLOT = "react";
    /** A2A access policy slot. */
    public static final String A2A_ACCESS_POLICY_SLOT = "a2a_access_policy";
    /**
     * Single-value slot. The stored value is an {@code expert_package_template.template_id}; the {@code packages}
     * of that row are the Hub packages.
     */
    public static final String EXPERT_PACKAGE_SLOT = "expert_package";
    /**
     * Service config never goes into an agent {@code template_ref}; it is only used by
     * {@code jid_template_ref.slot} to tell apart the Runtime mapping.
     */
    public static final String SERVICE_CONFIG_SLOT = "service_config";

    private static final List<String> MODEL_TEMPLATE_SLOT_ORDER = List.of(
        "default_model",
        "video_model",
        "audio_model",
        "vision_model",
        "image_gen_model");

    /** Model template slots. */
    public static final Set<String> MODEL_TEMPLATE_SLOTS = orderedSet(MODEL_TEMPLATE_SLOT_ORDER);

    /** All slots allowed in an agent {@code template_ref}. */
    public static final Set<String> TEMPLATE_REF_SLOTS = orderedSet(concat(MODEL_TEMPLATE_SLOT_ORDER, List.of(
        SKILL_PREBUILT_SLOT,
        EXTENSION_CONFIG_SLOT,
        MCP_SLOT,
        SOURCE_CONFIG_SLOT,
        EMBEDDING_MODEL_SLOT,
        PERMISSIONS_SLOT,
        EXECUTION_GUARD_SLOT,
        ADVANCED_CONFIG_SLOT,
        A2UI_SLOT,
        RECOMMENDATION_SLOT,
        REACT_SLOT,
        A2A_ACCESS_POLICY_SLOT,
        EXPERT_PACKAGE_SLOT)));

    /**
     * Single-value slots. {@code default_model} allows multiple values so users can switch the chat model; the
     * other model slots stay single-valued.
     */
    public static final Set<String> SINGLE_VALUE_TEMPLATE_REF_SLOTS = orderedSet(List.of(
        "video_model",
        "audio_model",
        "vision_model",
        "image_gen_model",
        EMBEDDING_MODEL_SLOT,
        PERMISSIONS_SLOT,
        EXECUTION_GUARD_SLOT,
        ADVANCED_CONFIG_SLOT,
        A2UI_SLOT,
        RECOMMENDATION_SLOT,
        REACT_SLOT,
        A2A_ACCESS_POLICY_SLOT,
        EXPERT_PACKAGE_SLOT));

    /** Values of the Python {@code DefaultTemplateMappingTypeLiteral}, in declaration order. */
    public static final List<String> DEFAULT_TEMPLATE_MAPPING_TYPE_LITERAL = List.of(
        "default_model",
        "video_model",
        "audio_model",
        "vision_model",
        "image_gen_model",
        "skill_prebuilt",
        "extension_config",
        "mcp",
        "source_config",
        "embedding_model",
        "permissions",
        "execution_guard",
        "advanced_config",
        "a2ui",
        "recommendation",
        "react",
        "a2a_access_policy",
        "expert_package");

    /** Values of the Python {@code MappingScopeTypeLiteral}. */
    public static final List<String> MAPPING_SCOPE_TYPE_LITERAL = List.of("user", "group", "bot");

    /** Allowed mapping scope types. */
    public static final Set<String> MAPPING_SCOPE_TYPES = orderedSet(MAPPING_SCOPE_TYPE_LITERAL);

    private TemplateSlotSchemas() {
    }

    private static List<String> concat(List<String> first, List<String> second) {
        List<String> out = new ArrayList<>(first);
        out.addAll(second);
        return out;
    }

    private static Set<String> orderedSet(List<String> values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(values));
    }
}
