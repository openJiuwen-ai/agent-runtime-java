/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.cron.CronProjectGate;
import com.openjiuwen.runtime.cron.CronTenantIdentity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Checks project execution admission through the local Gateway bridge,
 * mirroring Python {@code scheduler.project_execution_allowed}.
 *
 * @since 0.1.6
 */
public class HttpGatewayCronProjectGate implements CronProjectGate {
    private static final Logger LOG = LoggerFactory.getLogger(HttpGatewayCronProjectGate.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_GATEWAY_URL = "http://127.0.0.1:19000";
    private static final Set<String> DEFAULT_PROJECTS = Set.of("", "default", "default_code");

    private final URI gatewayBase;
    private final HttpClient httpClient;

    /**
     * Creates the project gate.
     *
     * @param gatewayUrl local Gateway base URL
     */
    public HttpGatewayCronProjectGate(String gatewayUrl) {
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
    public boolean isAllowed(String projectId, CronTenantIdentity identity) {
        String project = projectId == null ? "" : projectId.trim();
        if (DEFAULT_PROJECTS.contains(project)) {
            return true;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("project_id", project);
        body.put("user_id", identity.userId());
        body.put("group_id", identity.groupId());
        body.put("bot_id", identity.botId());
        try {
            HttpRequest request = HttpRequest.newBuilder(gatewayBase.resolve("/api/v1/cron/internal/project-allowed"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body),
                            StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = MAPPER.readTree(response.body());
            return response.statusCode() < 400 && root != null && root.path("ok").asBoolean(false)
                    && root.path("allowed").asBoolean(false);
        } catch (InterruptedException exception) {
            LOG.debug("cron project gate bridge interrupted projectId={}", project, exception);
            return false;
        } catch (IOException | IllegalArgumentException exception) {
            LOG.warn("cron project gate bridge failed projectId={}", project, exception);
            return false;
        }
    }
}
