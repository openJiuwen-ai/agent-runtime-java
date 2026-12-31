/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.internal.CallbackInvoker;
import com.openjiuwen.service.spec.output.OutputPublisher;
import com.openjiuwen.service.spec.output.PublishReceipt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * One display capability per invocation. Detaching the emitter also drops the reference
 * to the goal if a tool keeps a publisher beyond the end of its invocation.
 */
final class DefaultOutputPublisher implements OutputPublisher, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(DefaultOutputPublisher.class);

    private final String messageId;
    private AgentRunner.Emitter emitter;

    DefaultOutputPublisher(AgentRunner.Emitter emitter, String messageId) {
        this.emitter = emitter;
        this.messageId = messageId;
    }

    @Override
    public synchronized CompletionStage<PublishReceipt> publish(EventType type, Object publicPayload) {
        if (emitter == null) {
            return CompletableFuture.completedFuture(PublishReceipt.UNAVAILABLE);
        }
        if (!allowed(type, publicPayload)) {
            return CompletableFuture.completedFuture(PublishReceipt.REJECTED);
        }
        return CallbackInvoker.call(() -> {
            Object content = switch (type) {
                case MESSAGE -> Map.of("event", "message", "content", publicPayload);
                case CUSTOM -> Map.copyOf((Map<?, ?>) publicPayload);
                default -> publicPayload;
            };
            emitter.emit(type, content, messageId);
            return CompletableFuture.completedFuture(PublishReceipt.ACCEPTED);
        }, error -> {
            log.warn("Optional display output unavailable: {}", error.getClass().getSimpleName());
            return CompletableFuture.completedFuture(PublishReceipt.UNAVAILABLE);
        });
    }

    private static boolean allowed(EventType type, Object payload) {
        if (type == EventType.MESSAGE || type == EventType.PROGRESS) {
            return payload instanceof String text && !text.isBlank();
        }
        // Only the registered, display-only shape is accepted. No free-form metadata.
        return type == EventType.CUSTOM && payload instanceof Map<?, ?> notice && notice.size() == 2
                && "service_recommendation".equals(notice.get("event"))
                && notice.get("content") instanceof String text && !text.isBlank();
    }

    @Override
    public synchronized void close() {
        emitter = null;
    }
}
