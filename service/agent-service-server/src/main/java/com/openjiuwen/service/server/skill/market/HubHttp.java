/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.hub.InterruptibleWaits;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The hub over HTTP. {@link HubAccess} reads; the recommendations are the one resource that needs a {@code POST}.
 *
 * @since 2026-12-28
 */
final class HubHttp implements HubApi {
    private static final long MAX_PACKAGE_BYTES = 50L * 1024 * 1024;

    /** 500 recommendations were 3 MB on 2026-12-28, because each carries its full description. */
    private static final int MAX_ANSWER_BYTES = 32 * 1024 * 1024;
    private static final double DEFAULT_TIMEOUT_SECONDS = 60;
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
    private static final Set<String> TRUE_TEXTS = Set.of("1", "true", "yes", "on", "enabled");
    private static final Pattern CHECKSUM = Pattern.compile("[0-9a-fA-F]{64}");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(15)).build();

    private final HubAccess configured;
    private final HubAccess hub;
    private final ArtifactDownloads downloads;
    private final Function<String, String> environment;

    /**
     * Creates the access to the configured hub.
     *
     * @param hub access to the hub
     * @param downloads downloads packages
     * @param environment environment lookup for the credentials
     */
    HubHttp(HubAccess hub, ArtifactDownloads downloads, Function<String, String> environment) {
        this(hub, hub, downloads, environment);
    }

    private HubHttp(HubAccess configured, HubAccess hub, ArtifactDownloads downloads,
            Function<String, String> environment) {
        this.configured = configured;
        this.hub = hub;
        this.downloads = downloads;
        this.environment = environment;
    }

    @Override
    public HubApi at(String baseUrl) {
        return baseUrl.isBlank() ? this
                : new HubHttp(configured, configured.withBaseUrl(baseUrl), downloads, environment);
    }

    @Override
    public String baseUrl() {
        return hub.baseUrl();
    }

    @Override
    public Map<String, Object> get(String path, Map<String, ?> query) {
        try {
            return hub.get(path, query);
        } catch (HubFailure failure) {
            throw HubFailure.NOT_FOUND.equals(failure.code())
                    ? new HubFailure(HubFailure.NOT_FOUND, rejection(404), 404, failure) : failure;
        }
    }

    /** {@inheritDoc} A package without a usable checksum is refused, because nothing would prove what it is. */
    @Override
    public Path download(String url, String sha256, Path directory) {
        if (!CHECKSUM.matcher(sha256).matches()) {
            throw new HubFailure(HubFailure.CHECKSUM_MISMATCH,
                    "Hub SHA-256 checksum must be a 64-character hexadecimal value", 0, null);
        }
        return downloads.download(url, Map.of(), sha256, hub.downloadPolicy(MAX_PACKAGE_BYTES), directory);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Python sends the credentials of the server also to a hub the request names. Here they go to the configured
     * hub only, so that nobody can collect them with an address of his own.
     */
    @Override
    public Map<String, String> credentials(String token, String systemToken) {
        if (!token.isEmpty() || !systemToken.isEmpty()) {
            // Two credentials are a mistake of the caller. Python then asks anonymously.
            return token.isEmpty() || systemToken.isEmpty() ? headers(token, systemToken) : Map.of();
        }
        if (hub != configured && !hub.baseUrl().equals(configured.baseUrl())) {
            return Map.of();
        }
        String serverToken = variable("TEAM_SKILLS_HUB_SYSTEM_TOKEN");
        return headers(serverToken.isEmpty() ? variable("TEAM_SKILLS_HUB_USER_TOKEN") : "", serverToken);
    }

    private static Map<String, String> headers(String token, String systemToken) {
        if (!systemToken.isEmpty()) {
            return Map.of("X-System-Token", systemToken);
        }
        return token.isEmpty() ? Map.of() : Map.of("Authorization", "Bearer " + token);
    }

    @Override
    public Map<String, Object> recommend(Map<String, Object> body, Map<String, String> credentials) {
        return post(hub.baseUrl(), "/api/v1/recommend", body, credentials);
    }

    /**
     * Sends a JSON document and takes the {@code data} object out of the answer.
     *
     * @param baseUrl base address of the hub
     * @param path path of the resource
     * @param body request body
     * @param headers further request headers
     * @return the object under {@code data}
     * @throws HubFailure when the request fails or the answer is malformed
     */
    Map<String, Object> post(String baseUrl, String path, Map<String, Object> body, Map<String, String> headers) {
        HttpResponse<byte[]> response = send(request(baseUrl + path, body, headers));
        int status = response.statusCode();
        if (status < 200 || status > 299) {
            throw new HubFailure(status == 404 ? HubFailure.NOT_FOUND : HubFailure.REJECTED, rejection(status), status,
                    null);
        }
        JsonNode answer;
        try {
            answer = MAPPER.readTree(response.body());
        } catch (IOException error) {
            // Without the cause: a parser message quotes the answer.
            throw malformed("Team Skills Hub API 响应不是合法 JSON", status);
        }
        if (!answer.isObject()) {
            throw malformed("Team Skills Hub API 响应格式错误", status);
        }
        if (answer.path("code").asInt(200) != 200) {
            throw new HubFailure(HubFailure.REJECTED, "Team Skills Hub API 返回失败", status, null);
        }
        if (!answer.path("data").isObject()) {
            throw malformed("Team Skills Hub API 响应 data 格式错误", status);
        }
        return MAPPER.convertValue(answer.get("data"), new TypeReference<LinkedHashMap<String, Object>>() {
        });
    }

    private HttpRequest request(String address, Map<String, Object> body, Map<String, String> headers) {
        try {
            URI uri = URI.create(address);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean isPlainAllowed = uri.getHost() != null && LOOPBACK.contains(uri.getHost().toLowerCase(Locale.ROOT))
                    || TRUE_TEXTS.contains(variable("TEAM_SKILLS_HUB_ALLOW_INSECURE_HTTP").toLowerCase(Locale.ROOT));
            if (uri.getHost() == null || !"https".equals(scheme) && !("http".equals(scheme) && isPlainAllowed)) {
                throw malformed("Hub base_url must use HTTPS outside loopback development", 0);
            }
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(body)));
            headers.forEach(request::header);
            return request.build();
        } catch (IllegalArgumentException | JsonProcessingException error) {
            // Without the cause, which may quote a header with a credential.
            throw malformed("Hub base_url must be an absolute HTTP(S) URL", 0);
        }
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        CompletableFuture<HttpResponse<byte[]>> pending = CLIENT.sendAsync(request, info -> new BoundedBody());
        try {
            Duration timeout = Duration.ofNanos(TimeUnit.MILLISECONDS.toNanos((long) (timeoutSeconds() * 1000)));
            if (!InterruptibleWaits.isDone(pending, timeout)) {
                throw new HubFailure(HubFailure.UNAVAILABLE, Thread.currentThread().isInterrupted()
                        ? "The request to the hub was interrupted" : "Hub 响应超时，请稍后重试", 0, null);
            }
            return pending.join();
        } catch (CompletionException error) {
            throw new HubFailure(HubFailure.UNAVAILABLE, "无法连接 Team Skills Hub（"
                    + error.getCause().getClass().getSimpleName() + "），请检查网络后重试", 0, error);
        } finally {
            pending.cancel(true);
        }
    }

    private double timeoutSeconds() {
        try {
            double seconds = Double.parseDouble(variable("TEAM_SKILLS_HUB_TIMEOUT"));
            return seconds > 0 ? seconds : DEFAULT_TIMEOUT_SECONDS;
        } catch (NumberFormatException ignored) {
            // Not set, or not a number.
            return DEFAULT_TIMEOUT_SECONDS;
        }
    }

    private String variable(String name) {
        String value = environment.apply(name);
        return value == null ? "" : value.strip();
    }

    private static String rejection(int status) {
        return "Team Skills Hub API 错误 HTTP " + status;
    }

    private static HubFailure malformed(String message, int status) {
        return new HubFailure(HubFailure.MALFORMED, message, status, null);
    }

    /** Collects an answer and gives up when it is larger than any real one. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription started) {
            subscription = started;
            started.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> parts) {
            for (ByteBuffer part : parts) {
                if (content.size() + part.remaining() > MAX_ANSWER_BYTES) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("The answer is too large"));
                    return;
                }
                byte[] bytes = new byte[part.remaining()];
                part.get(bytes);
                content.write(bytes, 0, bytes.length);
            }
        }

        @Override
        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(content.toByteArray());
        }
    }
}
