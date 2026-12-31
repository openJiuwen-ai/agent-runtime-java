/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

/** Safe, read-only identifiers of an outgoing display event. */
public record DisplayContext(String agentId, String conversationId, String goalId, String runId, String messageId) {
}
