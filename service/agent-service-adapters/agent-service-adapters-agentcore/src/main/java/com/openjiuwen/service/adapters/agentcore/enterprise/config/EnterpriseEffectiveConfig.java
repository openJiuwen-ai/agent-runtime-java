/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import java.util.List;
import java.util.Map;

/**
 * The template rows one instance resolved to (design D7, section 4.3 of the Python enterprise design).
 *
 * <p>The rows are the raw gateway rows — maps with the decoded JSON columns — not yet applied to the agent
 * configuration. The appliers turn them into what the harness consumes.
 *
 * @param resourceId the bot id the rows were resolved for
 * @param agentTemplateId the Agent template the instance resource references
 * @param entities the rows of every requested slot that had references; a slot without references or without
 *                  matching rows is absent
 * @since 2026-12-22
 */
public record EnterpriseEffectiveConfig(String resourceId, String agentTemplateId,
        Map<TemplateSlot, List<Map<String, Object>>> entities) {

    /** The empty answer: the instance carries no enterprise configuration. */
    public static final EnterpriseEffectiveConfig EMPTY = new EnterpriseEffectiveConfig("", "", Map.of());

    /**
     * Returns the rows of the slot, empty when the slot resolved to nothing.
     *
     * @param slot the slot to read
     * @return the rows of the slot, empty when the slot resolved to nothing
     */
    public List<Map<String, Object>> slot(TemplateSlot slot) {
        return entities.getOrDefault(slot, List.of());
    }

    /**
     * Tells whether any row resolved at all.
     *
     * @return whether any row resolved at all
     */
    public boolean isEmpty() {
        return entities.isEmpty();
    }
}
