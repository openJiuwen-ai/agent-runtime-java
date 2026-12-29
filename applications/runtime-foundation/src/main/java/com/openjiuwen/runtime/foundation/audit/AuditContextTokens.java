/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of foundation/audit/context.py (AuditContextTokens): the tokens returned by
 * {@link Context#bindAuditContext(java.util.Map)}; a component is {@code null} when that variable
 * was not set.
 *
 * @param sessionId token of audit_session_id
 * @param requestId token of audit_request_id
 * @param userId token of audit_user_id
 * @param srcIp token of audit_src_ip
 * @param dstIp token of audit_dst_ip
 * @param groupId token of audit_group_id
 * @param botId token of audit_bot_id
 * @param channelId token of audit_channel_id
 * @since 2026-12-18
 */
public record AuditContextTokens(
    ContextToken sessionId,
    ContextToken requestId,
    ContextToken userId,
    ContextToken srcIp,
    ContextToken dstIp,
    ContextToken groupId,
    ContextToken botId,
    ContextToken channelId) {
}
