/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * Assembly entry points of the enterprise edition, the one adapter package besides the harness roots that the
 * server module may reach.
 *
 * <p>The types here carry no agent-core type: the edition switch, the enterprise directory layout and the
 * request scope facade are plain Java. The implementation lives under
 * {@code com.openjiuwen.service.adapters.agentcore.enterprise}; a type in this package may forward to it, but
 * the server module never sees it.
 *
 * @since 2026-12-22
 */
package com.openjiuwen.service.adapters.agentcore.harness.enterprise;
