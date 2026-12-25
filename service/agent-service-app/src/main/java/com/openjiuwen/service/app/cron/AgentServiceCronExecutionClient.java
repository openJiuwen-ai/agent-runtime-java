/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.cron;

import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.CronExecutionException;
import com.openjiuwen.runtime.cron.CronExecutionRequest;
import com.openjiuwen.runtime.cron.CronExecutionResult;
import com.openjiuwen.runtime.cron.CronExecutionSession;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Bridges the Java cron scheduler to the in-process Agent Service
 * {@link ServeOrchestrator}, so enterprise pods run scheduled prompts through
 * the same query path as interactive requests.
 *
 * @since 0.1.5
 */
public class AgentServiceCronExecutionClient implements CronExecutionClient {

    private final ServeOrchestrator orchestrator;

    /**
     * Creates the adapter.
     *
     * @param orchestrator agent service orchestrator
     */
    public AgentServiceCronExecutionClient(ServeOrchestrator orchestrator) {
        this.orchestrator = Objects.requireNonNull(orchestrator, "orchestrator");
    }

    @Override
    public CronExecutionSession openSession(CronExecutionRequest request) {
        String sessionId = "cron-" + request.runId().replace(':', '-');
        return new CronExecutionSession(sessionId, false, false);
    }

    @Override
    public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
        try {
            ServeRequest serveRequest = buildServeRequest(session, request);
            QueryResponse response = orchestrator.query(serveRequest);
            return CronExecutionResult.success(extractText(response));
        } catch (IllegalStateException | IllegalArgumentException exception) {
            throw new CronExecutionException("agent service cron execution failed", exception);
        }
    }

    private static ServeRequest buildServeRequest(CronExecutionSession session, CronExecutionRequest request) {
        ServeRequest serveRequest = new ServeRequest();
        serveRequest.setConversationId(session.sessionId());
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", request.prompt());
        serveRequest.setMessages(List.of(message));
        serveRequest.setUserId(request.tenant().userId());
        serveRequest.setTenantId(request.tenant().groupId() + ":" + request.tenant().botId());
        if (request.projectId() != null && !request.projectId().isBlank()) {
            serveRequest.setSpaceId(request.projectId());
        }
        if (request.modelName() != null && !request.modelName().isBlank()) {
            serveRequest.setModelName(request.modelName());
        }
        serveRequest.setStream(false);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("cron_id", request.jobId());
        metadata.put("run_id", request.runId());
        metadata.put("mode", request.mode());
        metadata.put("work_mode", request.workMode());
        metadata.put("group_id", request.tenant().groupId());
        metadata.put("bot_id", request.tenant().botId());
        metadata.put("targets", request.targets());
        serveRequest.setMetadata(metadata);
        return serveRequest;
    }

    private static String extractText(QueryResponse response) {
        if (response == null || response.getResult() == null) {
            return "";
        }
        Object result = response.getResult();
        if (result instanceof Map<?, ?> map) {
            Object content = map.get("content");
            if (content != null) {
                return String.valueOf(content);
            }
            Object text = map.get("text");
            if (text != null) {
                return String.valueOf(text);
            }
        }
        return String.valueOf(result);
    }
}
