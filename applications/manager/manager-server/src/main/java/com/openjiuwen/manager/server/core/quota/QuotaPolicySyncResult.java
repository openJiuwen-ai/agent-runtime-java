/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Port of manager_server/core/quota/cluster_sync.py (TypedDict {@code QuotaPolicySyncResult}).
 *
 * <p>Replay outcome of one policy table: the number of policies written to the Gateway and the ids that failed.
 * Serialises as {@code {"synced": n, "failed_policy_ids": [...]}}.
 *
 * @param synced number of policies the Gateway accepted
 * @param failedPolicyIds ids of the policies whose replay failed
 * @since 2026-12-18
 */
public record QuotaPolicySyncResult(int synced, List<String> failedPolicyIds) {
    /** Defensive copy so the result is immutable (null ids are kept, as in Python). */
    public QuotaPolicySyncResult {
        failedPolicyIds = failedPolicyIds == null
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(failedPolicyIds));
    }
}
