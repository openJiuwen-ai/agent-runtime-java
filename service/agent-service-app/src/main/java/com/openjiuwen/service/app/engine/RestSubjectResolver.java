/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import com.openjiuwen.service.spec.engine.TrustedSubject;

import java.util.Map;
import java.util.TreeMap;

/** Resolves the caller of both Custom REST inputs and event subscriptions before asynchronous dispatch. */
@FunctionalInterface
public interface RestSubjectResolver {
    /** Return a verified subject or reject the request. Never return null. */
    TrustedSubject resolve(Map<String, String> headers);

    /** Compatibility for local use or a gateway that strips and replaces client-supplied identity headers. */
    static TrustedSubject fromGatewayHeaders(Map<String, String> headers) {
        Map<String, String> values = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        values.putAll(headers);
        return new TrustedSubject(values.get("x-tenant-id"), values.getOrDefault("x-user-id", "anonymous"),
                values.getOrDefault("x-space-id", "default"));
    }
}
