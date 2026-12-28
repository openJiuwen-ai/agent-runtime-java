/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reads the public interface of SwarmSkills Hub: assets of every type, their versions and their packages.
 *
 * @since 2026-12-28
 */
public final class HubAccess {

    private static final long MAX_ANSWER_BYTES = 16L * 1024 * 1024;
    private static final Duration MIN_DOWNLOAD_TIMEOUT = Duration.ofSeconds(30);
    private static final Set<String> TRUE_VALUES = Set.of("1", "true", "yes", "on", "enabled");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Function<String, String> environment;
    private final String baseUrl;

    private HubAccess(Function<String, String> environment, String baseUrl) {
        this.environment = environment;
        this.baseUrl = baseUrl;
    }

    /**
     * Creates the access from the variables {@code TEAM_SKILLS_HUB_*}. They are read at the first request, so a wrong
     * value fails that request and not the start of the server.
     *
     * @param environment environment lookup
     * @return the access
     */
    public static HubAccess of(Function<String, String> environment) {
        return new HubAccess(environment, null);
    }

    /**
     * Returns an access to another hub. The configured credential is sent only when the address has the scheme, host
     * and port of the configured hub, because the other address comes from a request.
     *
     * @param otherBaseUrl base address, null or blank for the configured one
     * @return the access
     */
    public HubAccess withBaseUrl(String otherBaseUrl) {
        return new HubAccess(environment, otherBaseUrl == null || otherBaseUrl.isBlank() ? null : otherBaseUrl.strip());
    }

    /**
     * Returns the base address in use.
     *
     * @return the address without a slash at the end
     * @throws HubFailure when the address is no HTTPS address; plain HTTP is allowed for the local host
     */
    public String baseUrl() {
        return settings().baseUrl();
    }

    /**
     * Reads one resource and takes the {@code data} object out of the answer.
     *
     * @param path path from {@code /api/v1} on, its segments percent-encoded
     * @param query query parameters; null values are left out
     * @return the object under {@code data}
     * @throws HubFailure when the request fails or the answer is malformed
     */
    public Map<String, Object> get(String path, Map<String, ?> query) {
        HubSettings settings = settings();
        URI address = BoundedHttp.address(settings.baseUrl() + (path.startsWith("/") ? path : "/" + path)
                + queryString(query));
        Map<String, String> credential = credential(settings);
        // The certificate is always checked: the switch TEAM_SKILLS_HUB_VERIFY_SSL is for expert packages only.
        BoundedHttp.Request request = new BoundedHttp.Request(address, credential, true,
                BoundedHttp.deadline(settings.timeout()));
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        BoundedHttp.Reply reply;
        try {
            reply = BoundedHttp.get(request, body, MAX_ANSWER_BYTES);
        } catch (TimeoutException error) {
            throw new HubFailure(HubFailure.UNAVAILABLE, "Hub 响应超时，请稍后重试", 0, null);
        } catch (IOException error) {
            // Only the kind of the failure is kept: whoever logs a cause logs its text, too.
            throw new HubFailure(HubFailure.UNAVAILABLE, "无法连接 Team Skills Hub（"
                    + error.getClass().getSimpleName() + "），请检查网络后重试", 0, null);
        }
        if (reply.status() == 404) {
            throw new HubFailure(HubFailure.NOT_FOUND, "SkillHub 资源不存在", reply.status(), null);
        }
        if (!reply.isSuccess()) {
            String text = BoundedHttp.remoteText(reply.errorBody(), secrets(settings));
            throw new HubFailure(HubFailure.REJECTED, "Team Skills Hub API 错误 HTTP " + reply.status()
                    + (text.isEmpty() ? "" : ": " + text), reply.status(), null);
        }
        if (reply.isTooLarge()) {
            throw new HubFailure(HubFailure.TOO_LARGE, "Team Skills Hub API 响应过大", reply.status(), null);
        }
        return data(body.toByteArray(), reply.status(), settings);
    }

    /**
     * Returns what a download from this hub is allowed to do.
     *
     * @param maxBytes most bytes of one package
     * @return the policy with the hosts of {@code TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS}
     */
    public ArtifactDownloads.Policy downloadPolicy(long maxBytes) {
        HubSettings settings = settings();
        List<String> hosts = new ArrayList<>(settings.allowedDownloadHosts());
        if (text(HubSettings.ALLOWED_DOWNLOAD_HOSTS_ENVIRONMENT).isEmpty()
                && BoundedHttp.isLoopback(BoundedHttp.address(settings.baseUrl()))) {
            // Python always allows loopback. Here only a hub on this machine may point to this machine.
            hosts.addAll(List.of("127.0.0.1", "localhost"));
        }
        Duration timeout = settings.timeout().compareTo(MIN_DOWNLOAD_TIMEOUT) < 0 ? MIN_DOWNLOAD_TIMEOUT
                : settings.timeout();
        boolean isInsecureHttpAllowed = TRUE_VALUES.contains(
                text(HubSettings.ALLOW_INSECURE_HTTP_ENVIRONMENT).toLowerCase(Locale.ROOT));
        return new ArtifactDownloads.Policy(hosts, maxBytes, timeout, isInsecureHttpAllowed, true);
    }

    private HubSettings settings() {
        HubSettings settings = settings(baseUrl == null ? environment
                : name -> HubSettings.BASE_URL_ENVIRONMENT.equals(name) ? baseUrl : environment.apply(name));
        URI address = BoundedHttp.address(settings.baseUrl());
        if (address.getRawQuery() != null || address.getRawFragment() != null) {
            // A path appended to such an address would become a part of the query.
            throw new HubFailure(HubFailure.MALFORMED, "Hub base_url must not contain a query", 0, null);
        }
        return settings;
    }

    private static HubSettings settings(Function<String, String> variables) {
        try {
            return HubSettings.fromEnvironment(variables);
        } catch (IllegalArgumentException error) {
            // The cause of a syntax error repeats the address.
            throw new HubFailure(HubFailure.HOST_NOT_ALLOWED, error.getMessage(), 0, null);
        }
    }

    private Map<String, String> credential(HubSettings settings) {
        if (baseUrl != null) {
            String configured = text(HubSettings.BASE_URL_ENVIRONMENT);
            URI own = BoundedHttp.address(configured.isEmpty() ? HubSettings.DEFAULT_BASE_URL : configured);
            if (!origin(own).equals(origin(BoundedHttp.address(settings.baseUrl())))) {
                return Map.of();
            }
        }
        return settings.authHeaders();
    }

    private static String origin(URI address) {
        String scheme = address.getScheme().toLowerCase(Locale.ROOT);
        int port = address.getPort() >= 0 ? address.getPort() : "https".equals(scheme) ? 443 : 80;
        return scheme + "://" + address.getHost().toLowerCase(Locale.ROOT) + ":" + port;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(byte[] body, int status, HubSettings settings) {
        Object answer;
        try {
            answer = JSON.readValue(body, Object.class);
        } catch (IOException error) {
            // The exception quotes the answer, so it is not kept as the cause.
            throw malformed("Team Skills Hub API 响应不是合法 JSON", status);
        }
        if (!(answer instanceof Map<?, ?> envelope)) {
            throw malformed("Team Skills Hub API 响应格式错误", status);
        }
        if (code(envelope, status) != 200) {
            String text = BoundedHttp.remoteText(body, secrets(settings));
            throw new HubFailure(HubFailure.REJECTED, text.isEmpty() ? "Team Skills Hub API 返回失败" : text, status,
                    null);
        }
        if (!(envelope.get("data") instanceof Map<?, ?> data)) {
            throw malformed("Team Skills Hub API 响应 data 格式错误", status);
        }
        return (Map<String, Object>) data;
    }

    private static int code(Map<?, ?> envelope, int status) {
        if (!envelope.containsKey("code")) {
            return 200;
        }
        if (envelope.get("code") instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(envelope.get("code")).strip());
        } catch (NumberFormatException error) {
            throw malformed("Team Skills Hub API 响应 code 格式错误", status);
        }
    }

    private static HubFailure malformed(String message, int status) {
        return new HubFailure(HubFailure.MALFORMED, message, status, null);
    }

    private static List<String> secrets(HubSettings settings) {
        return List.of(settings.systemToken(), settings.userToken()).stream().filter(token -> !token.isEmpty())
                .toList();
    }

    private static String queryString(Map<String, ?> query) {
        if (query == null) {
            return "";
        }
        String parameters = query.entrySet().stream().filter(entry -> entry.getValue() != null)
                .map(entry -> encode(entry.getKey()) + "=" + encode(String.valueOf(entry.getValue())))
                .collect(Collectors.joining("&"));
        return parameters.isEmpty() ? "" : "?" + parameters;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String text(String variable) {
        String value = environment.apply(variable);
        return value == null ? "" : value.strip();
    }
}
