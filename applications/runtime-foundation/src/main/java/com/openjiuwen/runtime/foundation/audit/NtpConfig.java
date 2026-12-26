/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Port of foundation/audit/config.py (NtpConfig): reserved NTP configuration. In this phase it may
 * be stored with the body but the SDK does not consume it.
 *
 * @param servers NTP servers
 * @param syncInterval sync interval text (for example {@code 300s})
 * @param maxOffsetMs maximum tolerated offset in milliseconds
 * @param failover whether failover is enabled
 * @since 2026-12-18
 */
public record NtpConfig(List<String> servers, String syncInterval, int maxOffsetMs, boolean failover) {
    /**
     * Canonical constructor; copies the server list.
     */
    public NtpConfig {
        servers = List.copyOf(servers);
    }

    /**
     * Default NTP configuration.
     */
    public NtpConfig() {
        this(List.of(), Constants.NTP_SYNC_INTERVAL_DEFAULT, Constants.NTP_MAX_OFFSET_MS_DEFAULT,
            Constants.NTP_FAILOVER_DEFAULT);
    }

    /**
     * Python {@code NtpConfig.from_dict}: blank servers are dropped.
     *
     * @param data the {@code ntp} block, may be {@code null}
     * @return the parsed configuration
     */
    public static NtpConfig fromDict(Map<String, ?> data) {
        if (data == null || data.isEmpty()) {
            return new NtpConfig();
        }
        Object rawServers = data.get("servers");
        List<String> servers = new ArrayList<>();
        if (PyCoerce.truthy(rawServers)) {
            for (String server : PyCoerce.iterateAsStrings(rawServers)) {
                if (!server.strip().isEmpty()) {
                    servers.add(server);
                }
            }
        }
        return new NtpConfig(
            servers,
            PyCoerce.str(data.containsKey("sync_interval")
                ? data.get("sync_interval") : Constants.NTP_SYNC_INTERVAL_DEFAULT),
            data.containsKey("max_offset_ms")
                ? PyCoerce.toInt(data.get("max_offset_ms")) : Constants.NTP_MAX_OFFSET_MS_DEFAULT,
            data.containsKey("failover") ? PyCoerce.truthy(data.get("failover")) : Constants.NTP_FAILOVER_DEFAULT);
    }
}
