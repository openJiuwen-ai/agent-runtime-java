/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;

/**
 * Port of foundation/audit/config.py (RuntimeIdentityConfig): deployment identity configuration.
 *
 * @param dataCenter data center written to the header
 * @param systemCode system code written to the header
 * @param node node written to the header
 * @since 2026-12-18
 */
public record RuntimeIdentityConfig(String dataCenter, String systemCode, String node) {
    /**
     * Default identity ({@code "-"} for every field).
     */
    public RuntimeIdentityConfig() {
        this("-", "-", "-");
    }

    /**
     * Python {@code RuntimeIdentityConfig.from_dict}.
     *
     * @param data mapping with data_center / system_code / node, may be {@code null}
     * @return the identity
     */
    public static RuntimeIdentityConfig fromDict(Map<String, ?> data) {
        if (data == null || data.isEmpty()) {
            return new RuntimeIdentityConfig();
        }
        return new RuntimeIdentityConfig(
            PyCoerce.str(data.containsKey("data_center") ? data.get("data_center") : "-"),
            PyCoerce.str(data.containsKey("system_code") ? data.get("system_code") : "-"),
            PyCoerce.str(data.containsKey("node") ? data.get("node") : "-"));
    }
}
