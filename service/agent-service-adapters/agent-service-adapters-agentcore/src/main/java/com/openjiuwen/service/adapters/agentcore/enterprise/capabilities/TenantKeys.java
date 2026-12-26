/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities;

import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantIdentity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The tenant key of an identity: the MD5 of {@code group::bot::user} with missing parts normalized to
 * {@code default} (port of the Python {@code build_tenant_key}).
 *
 * @since 2026-12-23
 */
public final class TenantKeys {

    private TenantKeys() {
    }

    /**
     * Derives the tenant key of a request identity from the group, bot and user ids.
     *
     * @param identity the identity of a request
     * @return the tenant key, 32 lower-case hex digits
     */
    public static String of(TenantIdentity identity) {
        String raw = String.join("::", identity.groupId(), identity.botId(), identity.userId());
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("MD5").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("MD5 is unavailable", error);
        }
    }
}
