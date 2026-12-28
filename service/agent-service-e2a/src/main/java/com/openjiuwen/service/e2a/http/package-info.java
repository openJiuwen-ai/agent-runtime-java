/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * HTTP and SSE ingress of the enterprise edition: the {@code /api/v1} endpoints, the SSE record and unary body
 * encoders, and the health answer.
 *
 * <p>Each path maps to one RPC of phase one or two. The request is rebuilt as a protocol-neutral context and
 * handed to the dispatcher the WebSocket ingress uses. A business failure is answered with status 200 and
 * {@code ok=false}, because the gateway treats other statuses as a pod failure.
 */
package com.openjiuwen.service.e2a.http;
