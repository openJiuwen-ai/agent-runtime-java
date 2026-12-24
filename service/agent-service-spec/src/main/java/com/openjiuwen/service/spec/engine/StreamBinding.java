/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.function.Consumer;

/**
 * Optional in-process binding for a protocol that maintains a snapshot. Passed in Reactor
 * Context, never in input metadata. Before enqueueing a resolved goal, call beforeAdmission
 * with its ID. A rejection must leave the input unconsumed. Invoke accepted only after
 * admission and before scheduling. The goal projection
 * is scoped to that record and can outlive the sending connection. It must never wait for a
 * client or start another execution. Standalone runs use only the normal turn stream.
 */
public record StreamBinding(Consumer<String> beforeAdmission, Consumer<Receipt> accepted,
        Consumer<OutputEvent> projection) {
}
