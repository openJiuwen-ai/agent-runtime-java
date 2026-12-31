/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.spi;

import java.util.function.Consumer;

/** Server-controlled scope. Register owned resources during creation, including partial initialization. */
public record TaskStoreContext(String applicationName, String agentId, Consumer<Runnable> onClose) {
}
