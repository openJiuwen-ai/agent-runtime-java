/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * The contract between the protocol layer and the agent: the request handler, the answer channel, and the
 * types that need agent-core and are therefore implemented in the agent adapter.
 *
 * <p>This package is the only place where the protocol layer names agent-core related concepts. It does so
 * without importing agent-core: {@code ChunkEventMapper} and {@code TokenEstimator} are interfaces whose
 * implementations live in {@code agent-service-adapters-agentcore} (design D3).
 */
package com.openjiuwen.service.e2a.bridge;
