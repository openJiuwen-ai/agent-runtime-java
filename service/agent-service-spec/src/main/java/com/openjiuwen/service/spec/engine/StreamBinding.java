/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.function.Consumer;

/**
 * Optional in-process binding for a protocol that maintains a snapshot. Passed in Reactor
 * Context, never in input metadata. Admission runs once before scheduling. The goal projection
 * is scoped to that record and can outlive the sending connection. It must never wait for a
 * client or start another execution. Standalone runs use only the normal turn stream.
 */
public record StreamBinding(Consumer<Receipt> accepted, Consumer<OutputEvent> projection) {
}
