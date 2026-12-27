/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

/**
 * Outcome of a session creation.
 *
 * @param metadata the session, whether newly created or recovered through the token
 * @param isCreated whether this call created the session
 * @since 2026-12-18
 */
public record SessionCreateResult(SessionMetadata metadata, boolean isCreated) {
}
