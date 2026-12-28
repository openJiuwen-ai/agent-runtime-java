/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * Routes each request to its handler and owns the in-flight bookkeeping: the accepted chat requests, the
 * pending approvals, and the queue that keeps the frames of one request in order.
 *
 * <p>The dispatcher is the only place where the RPC name is interpreted. Both transports call it, so routing
 * and the session rules are the same for WebSocket and HTTP (design D6).
 */
package com.openjiuwen.service.e2a.dispatch;
