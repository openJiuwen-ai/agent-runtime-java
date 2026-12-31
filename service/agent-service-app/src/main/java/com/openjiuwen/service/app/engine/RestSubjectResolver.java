/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import com.openjiuwen.service.spec.engine.TrustedSubject;

import java.util.Map;

/**
 * Resolves the caller of both REST inputs and event subscriptions before asynchronous dispatch.
 *
 * @since 0.1.6
 */
@FunctionalInterface
public interface RestSubjectResolver {
    /**
     * Return a verified subject or reject the request. Never return null.
     *
     * @param headers request headers supplied to the host resolver
     * @return verified identity for the REST call
     */
    TrustedSubject resolve(Map<String, String> headers);
}
