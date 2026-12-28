/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * WebSocket ingress of the personal edition: the {@code /ws} endpoint, the connection handshake, and the pools
 * the protocol layer uses.
 *
 * <p>Ingress code decodes frames and hands requests to the dispatcher. It does not interpret RPC names or
 * business parameters.
 */
package com.openjiuwen.service.e2a.ingress;
