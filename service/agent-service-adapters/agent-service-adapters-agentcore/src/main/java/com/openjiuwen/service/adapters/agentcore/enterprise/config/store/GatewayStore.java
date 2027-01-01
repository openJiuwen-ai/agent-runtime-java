/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.TemplateSlot;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The read side of the gateway main database for the enterprise configuration (design D1).
 *
 * <p>Every gateway instance has its own database, so the queries carry no instance isolation column; the rows
 * are shared between the gateway process and the pod, and the pod only reads. Rows come back as plain maps —
 * the shape the Python kernel's {@code list_records} produces — with the JSON columns of a table already
 * decoded into maps or lists. Only enabled rows are answered: a disabled template reads as missing.
 *
 * @since 2026-12-22
 */
public interface GatewayStore extends AutoCloseable {
    /**
     * Finds the enabled instance Agent resource of one bot.
     *
     * @param resourceId the bot id, which is the resource id of the instance
     * @return the row, empty when it is missing or disabled
     */
    Optional<Map<String, Object>> findInstanceAgentResource(String resourceId);

    /**
     * Finds the enabled Agent template of one id.
     *
     * @param templateId the referenced template id
     * @return the row, empty when it is missing or disabled
     */
    Optional<Map<String, Object>> findAgentTemplate(String templateId);

    /**
     * Finds the enabled template rows of one slot. The answer keeps the caller's order (duplicates removed),
     * and ids that match no row are skipped, mirroring the Python {@code fetch_templates_by_slot}.
     *
     * @param slot        the slot whose entity table is queried
     * @param templateIds the referenced template ids, may be empty
     * @return the rows in input order
     */
    List<Map<String, Object>> findEnabledTemplates(TemplateSlot slot, Collection<String> templateIds);

    /**
     * Releases the underlying connections; the store is unusable afterwards.
     */
    @Override
    void close();
}
