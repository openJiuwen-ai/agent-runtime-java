/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.util.Set;

/**
 * Port of agent_runtime/resource_manager/models.py.
 *
 * <p>Module-level constants of the Resource Manager data model: Pod deploy/status views and the dead-Pod status
 * set. The data classes live in {@link PodDeployInfo} and {@link PodInfo}.
 */
public final class Models {

    /**
     * Dead-Pod status set (inherited from the old SDK FAILED_POD_STATUSES, a list learned the hard way).
     * Pending is NOT dead: the deploy path is covered by ready_timeout, and a pool Pod stuck in Pending is
     * followed up by polling.
     */
    public static final Set<String> DEAD_POD_STATUSES = Set.of(
            // Being deleted / evicted from the node
            "Terminating",
            "Failed",
            // Includes repeated OOM restarts
            "CrashLoopBackOff",
            "ImagePullBackOff",
            "ErrImagePull",
            "InvalidImageName");

    /** Pod label key (same as the old SDK; default cleanup selector). */
    public static final String POD_LABEL_KEY = "jiuwenswarm-component";

    /** Pod label value. */
    public static final String POD_LABEL_VALUE = "agentserver";

    /** Pod label selector {@code key=value}. */
    public static final String POD_LABEL_SELECTOR = POD_LABEL_KEY + "=" + POD_LABEL_VALUE;

    private Models() {
    }
}
