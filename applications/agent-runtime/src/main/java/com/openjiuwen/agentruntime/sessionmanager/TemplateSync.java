/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.List;
import java.util.Map;

/**
 * Port of agent_runtime/session_manager/config_store.py {@code TemplateSync}.
 *
 * <p>Parse result of one synced template: the business object plus its shape attachments (null for the legacy
 * shape).
 *
 * @param template business object
 * @param mainContainerId main container reference
 * @param sidecarContainerIds sidecar container references, or null when there are none
 * @param volumesColumn value of the volumes column
 * @param initSidecarContainerIds ordered init sidecar subset, or null when there are none
 */
public record TemplateSync(
        Template template,
        String mainContainerId,
        List<String> sidecarContainerIds,
        List<Map<String, Object>> volumesColumn,
        List<String> initSidecarContainerIds) {

    /**
     * Creates a sync item without init sidecars.
     *
     * @param template business object
     * @param mainContainerId main container reference
     * @param sidecarContainerIds sidecar container references or null
     * @param volumesColumn value of the volumes column
     */
    public TemplateSync(Template template, String mainContainerId, List<String> sidecarContainerIds,
            List<Map<String, Object>> volumesColumn) {
        this(template, mainContainerId, sidecarContainerIds, volumesColumn, null);
    }
}
