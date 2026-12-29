/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Port of foundation/security/link_mtls_config.py {@code MTLSDeploymentIdentity}.
 *
 * <p>Deployment-owned identity loaded from the installed mTLS profile.
 *
 * @param mtlsDeploymentId deployment id
 * @param mtlsBindingId binding id
 * @param mtlsBindingEpoch binding epoch
 * @since 2026-12-18
 */
public record MTLSDeploymentIdentity(String mtlsDeploymentId, String mtlsBindingId, int mtlsBindingEpoch) {
    /**
     * Binding headers sent on every link request.
     *
     * @return header map
     */
    public Map<String, String> headers() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put(LinkMtlsConfig.MTLS_BINDING_ID_HEADER, mtlsBindingId);
        out.put(LinkMtlsConfig.MTLS_BINDING_EPOCH_HEADER, String.valueOf(mtlsBindingEpoch));
        return out;
    }

    /**
     * Verifies received binding headers (exact header names, as Python reads them from a mapping).
     *
     * @param headers received headers
     * @throws LinkProfileError when a header is missing or differs
     */
    public void validateHeaders(Map<String, String> headers) {
        Map<String, String> actual = new LinkedHashMap<>();
        actual.put(LinkMtlsConfig.MTLS_BINDING_ID_HEADER,
                headers.getOrDefault(LinkMtlsConfig.MTLS_BINDING_ID_HEADER, ""));
        actual.put(LinkMtlsConfig.MTLS_BINDING_EPOCH_HEADER,
                headers.getOrDefault(LinkMtlsConfig.MTLS_BINDING_EPOCH_HEADER, ""));
        for (Map.Entry<String, String> entry : headers().entrySet()) {
            if (!Objects.equals(actual.get(entry.getKey()), entry.getValue())) {
                throw new LinkProfileError("link binding mismatch for " + entry.getKey() + ": expected '"
                        + entry.getValue() + "'");
            }
        }
    }
}
