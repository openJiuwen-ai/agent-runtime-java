/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.cron.CronApiException;
import com.openjiuwen.runtime.cron.CronModelResolver;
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

/**
 * Resolves enterprise cron model names through the local Gateway bridge that
 * invokes Python {@code resolve_enterprise_cron_model}.
 *
 * @since 0.1.6
 */
public class HttpGatewayCronModelResolver implements CronModelResolver {
    private static final Logger LOG = LoggerFactory.getLogger(HttpGatewayCronModelResolver.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_GATEWAY_URL = "http://127.0.0.1:19000";

    private final URI gatewayBase;
    private final HttpClient httpClient;

    /**
     * Creates the resolver.
     *
     * @param gatewayUrl local Gateway base URL
     */
    public HttpGatewayCronModelResolver(String gatewayUrl) {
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
    public String resolve(String rawModelName, CronTenantIdentity identity) {
        if (rawModelName == null || rawModelName.isBlank()) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model_name", rawModelName.trim());
        body.put("group_id", identity.groupId());
        body.put("bot_id", identity.botId());
        body.put("user_id", identity.userId());
        try {
            HttpRequest request = HttpRequest.newBuilder(gatewayBase.resolve("/api/v1/cron/internal/resolve-model"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body),
                            StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = MAPPER.readTree(response.body());
            if (response.statusCode() >= 400 || root == null || !root.path("ok").asBoolean(false)) {
                String message = root == null ? "" : root.path("error").asText("");
                if (message.isBlank()) {
                    message = "Unknown model '" + rawModelName.trim() + "'";
                }
                throw CronApiException.badRequest(message);
            }
            String resolved = root.path("model_name").asText("");
            return resolved.isBlank() ? null : resolved;
        } catch (InterruptedException exception) {
            LOG.debug("cron model resolver bridge interrupted model={}", rawModelName, exception);
            throw CronApiException.badRequest("model resolution interrupted");
        } catch (IOException | IllegalArgumentException exception) {
            LOG.warn("cron model resolver bridge failed, pass-through model={}", rawModelName, exception);
            return rawModelName.trim();
        }
    }
}
