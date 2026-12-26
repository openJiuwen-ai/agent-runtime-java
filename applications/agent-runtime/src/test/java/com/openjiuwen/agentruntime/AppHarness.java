/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.resourcemanager.K8sPodClient;

/**
 * Boots the whole agent-runtime application (every bean, every background job, a real HTTP listener on a random
 * port) for the HTTP-level suites: Python {@code TestClient(create_app(...).asgi)} with the lifespan entered
 * (tests/integration/test_http_smoke.py, test_visualization_api.py) and the two-replica harness of
 * tests/integration/_dual_harness.py.
 *
 * <p>Two factories:
 * <ul>
 * <li>{@link #local}: {@code AGENT_RUNTIME_MODE=local} (in-process Redis, SQLite file, fake K8s) like
 * {@code create_app(settings, AgentRuntimeConfig(mode="local"))};</li>
 * <li>{@link #shared}: a replica pointing at a shared Redis ({@code OPENJIUWEN_SERVICE_REDIS_URL}), a shared
 * SQLite file and a shared pod client - the Java form of {@code create_app(..., resources=(redis, db, k8s))}.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public final class AppHarness implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final ConfigurableApplicationContext context;

    private final int port;

    private AppHarness(Map<String, Object> properties, K8sPodClient sharedK8s) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.port", "0");
        props.put("OPENJIUWEN_SERVICE_HOST", "127.0.0.1");
        props.putAll(properties);
        this.context = new SpringApplicationBuilder(AgentRuntimeApplication.class)
            .initializers(ctx -> {
                ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("app-harness", props));
                if (sharedK8s != null) {
                    ctx.getBeanFactory().registerSingleton("k8sPodClient", sharedK8s);
                }
            })
            .run();
        this.port = ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    /**
     * Local mode application (Python {@code AgentRuntimeConfig(mode="local", ...)}).
     *
     * @param sqlitePath SQLite file ({@code AGENT_RUNTIME_SQLITE_PATH})
     * @param extra extra environment ({@code AGENT_RUNTIME_*} overrides)
     * @return the started application
     */
    public static AppHarness local(Path sqlitePath, Map<String, String> extra) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("AGENT_RUNTIME_MODE", "local");
        props.put("AGENT_RUNTIME_SQLITE_PATH", sqlitePath.toString());
        props.putAll(extra);
        return new AppHarness(props, null);
    }

    /**
     * One replica of the dual harness: shared Redis, shared SQLite file, shared pod client.
     *
     * @param redisUrl shared Redis URL
     * @param sqlitePath shared SQLite file
     * @param k8s shared pod client
     * @param extra extra environment
     * @return the started application
     */
    public static AppHarness shared(String redisUrl, Path sqlitePath, K8sPodClient k8s, Map<String, String> extra) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("AGENT_RUNTIME_MODE", "server");
        props.put("OPENJIUWEN_SERVICE_REDIS_URL", redisUrl);
        props.put("OPENJIUWEN_SERVICE_DB_TYPE", "sqlite");
        props.put("OPENJIUWEN_SERVICE_DB_NAME", sqlitePath.toString());
        props.putAll(extra);
        return new AppHarness(props, k8s);
    }

    /**
     * A bean of the running application.
     *
     * @param type bean type
     * @param <T> bean type
     * @return the bean
     */
    public <T> T bean(Class<T> type) {
        return context.getBean(type);
    }

    /**
     * The SM system context ({@code app.asgi.state.sysctx}).
     *
     * @return the context
     */
    public OrchestratorSystemContext sysctx() {
        return bean(OrchestratorSystemContext.class);
    }

    /**
     * Python {@code _envelope(msg_type, session_id=..., group_id="grp", bot_id="bot", user_id="user",
     * rawdata=...)} with a random request id.
     *
     * @param type message type
     * @param sessionId session id (nullable)
     * @param rawdata rawdata (nullable = {})
     * @return the envelope
     */
    public static Map<String, Object> envelope(String type, String sessionId, Map<String, Object> rawdata) {
        return envelope(type, sessionId, "grp", "bot", "user", rawdata, null);
    }

    /**
     * Full {@code _envelope}.
     *
     * @param type message type
     * @param sessionId session id (nullable)
     * @param groupId group id
     * @param botId bot id
     * @param userId user id (nullable)
     * @param rawdata rawdata (nullable = {})
     * @param requestId request id (nullable = random {@code req-xxxxxxxx})
     * @return the envelope
     */
    public static Map<String, Object> envelope(String type, String sessionId, String groupId, String botId,
        String userId, Map<String, Object> rawdata, String requestId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", requestId != null ? requestId
            : "req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        metadata.put("session_id", sessionId);
        metadata.put("user_id", userId);
        metadata.put("bot_id", botId);
        metadata.put("extra", Map.of("group_id", groupId));
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("type", type);
        env.put("metadata", metadata);
        env.put("rawdata", rawdata == null ? Map.of() : rawdata);
        return env;
    }

    /**
     * {@code POST /api/session/<type>} with the given envelope.
     *
     * @param type message type
     * @param envelope request body
     * @return the response
     */
    public Response post(String type, Map<String, Object> envelope) {
        return postPath("/api/session/" + type, envelope);
    }

    /**
     * {@code POST <path>} with a JSON body.
     *
     * @param path request path
     * @param body request body (serialized as JSON)
     * @return the response
     */
    public Response postPath(String path, Object body) {
        String text;
        try {
            text = JSON.writeValueAsString(body);
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException(exc);
        }
        return send(HttpRequest.newBuilder(uri(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(text)));
    }

    /**
     * {@code GET <path>} (path plus query string).
     *
     * @param pathAndQuery path with optional query string
     * @return the response
     */
    public Response get(String pathAndQuery) {
        return send(HttpRequest.newBuilder(uri(pathAndQuery)).GET());
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port + pathAndQuery);
    }

    private static Response send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = HTTP.send(request.timeout(Duration.ofSeconds(60)).build(),
                HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException exc) {
            throw new IllegalStateException("HTTP call failed", exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HTTP call interrupted", exc);
        }
    }

    @Override
    public void close() {
        context.close();
    }

    /**
     * HTTP response with lazy JSON access.
     *
     * @param status status code
     * @param text body text
     * @since 2026-12-18
     */
    public record Response(int status, String text) {
        /**
         * Body as a JSON object.
         *
         * @return the parsed body
         */
        public Map<String, Object> json() {
            try {
                return JSON.readValue(text, MAP_TYPE);
            } catch (JsonProcessingException exc) {
                throw new IllegalStateException("not a JSON object: " + text, exc);
            }
        }

        /**
         * {@code body["rawdata"]} of an envelope response ({@code {}} when absent).
         *
         * @return the rawdata
         */
        @SuppressWarnings("unchecked")
        public Map<String, Object> rawdata() {
            Object raw = json().get("rawdata");
            return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        }

        /**
         * {@code body.get("error_code")}.
         *
         * @return the error code or null
         */
        public Object errorCode() {
            return json().get("error_code");
        }
    }
}
