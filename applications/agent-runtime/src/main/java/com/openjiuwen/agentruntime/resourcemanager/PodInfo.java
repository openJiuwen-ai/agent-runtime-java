/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.util.Map;

/**
 * Port of agent_runtime/resource_manager/models.py {@code PodInfo}.
 *
 * <p>Pod status view returned by get/list (normalised phase + container waiting reason).
 *
 * @param podId K8s Pod name
 * @param namespace namespace
 * @param phase normalised status (Running/Pending/Terminating/CrashLoopBackOff/...)
 * @param ready whether the Pod is Ready
 * @param podIp Pod IP ({@code ""} when unknown)
 * @param labels Pod labels, may be {@code null} (Python {@code None} default)
 * @param reason container waiting reason (dead-Pod aid / logging)
 */
public record PodInfo(String podId, String namespace, String phase, boolean ready, String podIp,
        Map<String, String> labels, String reason) {

    /**
     * Python defaults: {@code pod_ip=""}, {@code labels=None}, {@code reason=""}.
     *
     * @param podId K8s Pod name
     * @param namespace namespace
     * @param phase normalised status
     * @param ready whether the Pod is Ready
     */
    public PodInfo(String podId, String namespace, String phase, boolean ready) {
        this(podId, namespace, phase, ready, "", null, "");
    }
}
