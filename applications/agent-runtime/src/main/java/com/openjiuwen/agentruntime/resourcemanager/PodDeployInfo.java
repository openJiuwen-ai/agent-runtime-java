/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

/**
 * Port of agent_runtime/resource_manager/models.py {@code PodDeployInfo}.
 *
 * <p>Physical information of a successful deploy (K8s is the single source of truth of the physical state).
 *
 * @param podId K8s random Pod name (never use a business id as the instance id)
 * @param namespace namespace
 * @param podIp Pod IP
 * @param hostIp host IP ({@code ""} when unknown)
 * @param nodeName node name ({@code ""} when unknown)
 * @param publishedPort SSE port actually published (with deploy_mode=subprocess the local multi-process port is
 *     allocated dynamically and differs from the template's containerPort; always 0 = not provided in K8s mode,
 *     the caller then falls back to main_sse_port)
 */
public record PodDeployInfo(String podId, String namespace, String podIp, String hostIp, String nodeName,
        int publishedPort) {

    /**
     * Python defaults: {@code host_ip=""}, {@code node_name=""}, {@code published_port=0}.
     *
     * @param podId K8s Pod name
     * @param namespace namespace
     * @param podIp Pod IP
     */
    public PodDeployInfo(String podId, String namespace, String podIp) {
        this(podId, namespace, podIp, "", "", 0);
    }
}
