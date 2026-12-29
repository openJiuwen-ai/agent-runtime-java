/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of foundation/audit/models.py (RuntimeIdentity): deployment identity written to the header
 * fields data_center / system_code / node.
 *
 * @param dataCenter data center
 * @param systemCode system code
 * @param node node
 * @since 2026-12-18
 */
public record RuntimeIdentity(String dataCenter, String systemCode, String node) {
    /**
     * Default identity ({@code "-"} everywhere).
     */
    public RuntimeIdentity() {
        this("-", "-", "-");
    }
}
