/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts an inbound E2A request into the {@link ServeRequest} the orchestrator consumes.
 *
 * <p>The mapping follows the private repository's {@code E2AServeBridge}:
 * session id to conversation id, user id to user and tenant, {@code is_stream} to the stream flag, and the
 * message list or the query text to the messages. Routing keys present in {@code params} are copied into the
 * request metadata.
 *
 * @since 2026-12-18
 */
public final class E2AServeBridge {
    private static final Logger log = LoggerFactory.getLogger(E2AServeBridge.class);

    private E2AServeBridge() {
    }

    /**
     * Convert a request context into a serve request.
     *
     * @param request the request context
     * @return the serve request
     */
    public static ServeRequest toServeRequest(E2ARequestContext request) {
        ServeRequest serve = new ServeRequest();
        serve.setConversationId(request.sessionId());
        serve.setUserId(request.userId());
        serve.setTenantId(request.userId());
        serve.setStream(request.isStream());
        serve.setMetadata(new LinkedHashMap<>(request.metadata()));

        Map<String, Object> params = request.params();
        Object messages = params.get("messages");
        if (messages instanceof List<?> list) {
            serve.setMessages(toMessageList(list));
        } else {
            String query = firstText(params, "query", "content");
            if (query != null) {
                Map<String, Object> userMessage = new LinkedHashMap<>();
                userMessage.put("role", "user");
                userMessage.put("content", query);
                serve.setMessages(List.of(userMessage));
            }
        }
        if (serve.getMessages().isEmpty()) {
            serve.setMessages(List.of(userMessage("")));
        }
        return serve;
    }

    private static String firstText(Map<String, Object> params, String... keys) {
        for (String key : keys) {
            Object value = params.get(key);
            if (value instanceof String text && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    private static List<Map<String, Object>> toMessageList(List<?> raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            Object item = raw.get(i);
            if (item instanceof Map<?, ?> map) {
                result.add(copy(map));
            } else {
                log.debug("dropped message at index {} because it is not an object but {}", i,
                        item == null ? "null" : item.getClass().getSimpleName());
            }
        }
        return result;
    }

    private static Map<String, Object> userMessage(String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", content);
        return message;
    }

    private static Map<String, Object> copy(Map<?, ?> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            target.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return target;
    }
}
