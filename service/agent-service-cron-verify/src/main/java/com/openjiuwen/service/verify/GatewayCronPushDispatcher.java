/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.cron.CronPushDispatcher;
import com.openjiuwen.runtime.cron.CronPushMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pushes Java cron results to the local Gateway live bridge as the Python
 * {@code chat.final} payload with a {@code cron} block.
 *
 * @since 0.1.6
 */
public class GatewayCronPushDispatcher implements CronPushDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayCronPushDispatcher.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_GATEWAY_URL = "http://127.0.0.1:19000";
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final URI gatewayBase;
    private final HttpClient httpClient;

    /**
     * Creates the push dispatcher.
     *
     * @param gatewayUrl local Gateway base URL
     */
    public GatewayCronPushDispatcher(String gatewayUrl) {
        String base = gatewayUrl == null || gatewayUrl.isBlank() ? DEFAULT_GATEWAY_URL : gatewayUrl.trim();
        while (base.endsWith("/") && base.length() > 1) {
            base = base.substring(0, base.length() - 1);
        }
        this.gatewayBase = URI.create(base);
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public void dispatch(CronPushMessage message) {
        if (message == null) {
            return;
        }
        if (message.placeholder()) {
            LOG.info("cron push skipped placeholder runId={} jobId={}", message.runId(), message.jobId());
            return;
        }
        if (message.sessionId() == null || message.sessionId().isBlank()) {
            LOG.warn("cron push skipped without sessionId runId={} jobId={}", message.runId(), message.jobId());
            return;
        }
        sendPush(message, buildPushBody(message));
    }

    private static Map<String, Object> buildPushBody(CronPushMessage message) {
        Map<String, Object> payload = new LinkedHashMap<>(
                com.openjiuwen.runtime.cron.CronPushFrames.finalPayload(message));
        payload.put("session_id", message.sessionId());
        payload.put("request_id", message.runId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session_id", message.sessionId());
        body.put("event", "chat.final");
        body.put("payload", payload);
        body.put("targets", message.targets());
        body.put("user_id", message.tenant().userId());
        if (message.routingSessionId() != null) {
            body.put("routing_session_id", message.routingSessionId());
        }
        if (message.chatType() != null) {
            body.put("chat_type", message.chatType());
        }
        if (message.appId() != null) {
            body.put("app_id", message.appId());
        }
        if (message.mode() != null) {
            body.put("mode", message.mode());
        }
        body.put("manual", message.manuallyTriggered());
        return body;
    }

    private void sendPush(CronPushMessage message, Map<String, Object> body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            gatewayBase.resolve("/api/v1/cron/internal/push"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body),
                            StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 400) {
                LOG.warn("cron push bridge failed runId={} status={} body={}",
                        message.runId(), response.statusCode(), response.body());
            } else {
                LOG.info("cron push dispatched runId={} jobId={} sessionId={} failed={}",
                        message.runId(), message.jobId(), message.sessionId(), message.failed());
            }
        } catch (InterruptedException exception) {
            LOG.warn("cron push bridge interrupted runId={}", message.runId(), exception);
        } catch (IOException | IllegalArgumentException exception) {
            LOG.warn("cron push bridge failed runId={}", message.runId(), exception);
        }
    }

    private static String formatInstant(java.time.Instant instant, String timezone) {
        return ZonedDateTime.ofInstant(instant, resolveZone(timezone)).format(ISO_OFFSET);
    }

    private static ZoneId resolveZone(String timezone) {
        try {
            return timezone == null || timezone.isBlank() ? ZoneId.of("Asia/Shanghai") : ZoneId.of(timezone);
        } catch (java.time.DateTimeException exception) {
            return ZoneId.of("Asia/Shanghai");
        }
    }
}
