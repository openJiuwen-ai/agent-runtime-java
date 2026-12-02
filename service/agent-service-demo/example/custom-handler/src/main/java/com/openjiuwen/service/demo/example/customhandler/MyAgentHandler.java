/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.customhandler;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自定义 AgentHandler：不依赖执行后端，把用户消息加上实例标识原样返回。
 *
 * @since 2026-12-02
 */
class MyAgentHandler implements AgentHandler {
    private final String agentId;

    MyAgentHandler(String agentId) {
        this.agentId = agentId;
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        return new QueryResponse(result(request), request.getConversationId());
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, result(request)));
        observer.onComplete();
    }

    private Map<String, Object> result(ServeRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("content", agentId + ": " + request.lastUserQuery());
        result.put("conversation_id", request.getConversationId());
        return result;
    }
}
