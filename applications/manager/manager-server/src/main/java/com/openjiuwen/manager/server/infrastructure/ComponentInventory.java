/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.util.ArrayList;
import java.util.List;

/**
 * Port of manager_server/infrastructure/k8s_inventory.py.
 *
 * <p>Inventory of one component type ({@code @dataclass ComponentInventory}); mutable like the Python
 * dataclass because pods and errors are filled in after construction.
 *
 * @since 2026-12-18
 */
public final class ComponentInventory {
    private final String type;

    private final List<PodInventoryItem> pods = new ArrayList<>();

    private String podsError;

    private String metricsError;

    /**
     * Creates an empty inventory.
     *
     * @param type component type: {@code gateway}, {@code runtime} or {@code agentserver}
     * @param podsError pod listing error, may be null
     * @param metricsError usage (kubelet summary) error, may be null
     */
    public ComponentInventory(String type, String podsError, String metricsError) {
        this.type = type;
        this.podsError = podsError;
        this.metricsError = metricsError;
    }

    /**
     * Returns the component type.
     *
     * @return {@code gateway}, {@code runtime} or {@code agentserver}
     */
    public String type() {
        return type;
    }

    /**
     * Returns the pods (mutable list).
     *
     * @return the pods
     */
    public List<PodInventoryItem> pods() {
        return pods;
    }

    /**
     * Returns the pod listing error.
     *
     * @return the error, may be null
     */
    public String podsError() {
        return podsError;
    }

    /**
     * Sets the pod listing error.
     *
     * @param podsError the error
     */
    public void setPodsError(String podsError) {
        this.podsError = podsError;
    }

    /**
     * Returns the usage error.
     *
     * @return the error, may be null
     */
    public String metricsError() {
        return metricsError;
    }

    /**
     * Sets the usage error.
     *
     * @param metricsError the error
     */
    public void setMetricsError(String metricsError) {
        this.metricsError = metricsError;
    }
}
