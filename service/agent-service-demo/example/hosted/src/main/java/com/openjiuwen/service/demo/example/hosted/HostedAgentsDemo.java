/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.hosted;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 启动 {@link MyAgentApplication}，依次调用默认实例、data 实例和两个选择失败的 Query 请求，实例清单、data 实例的
 * Agent Card 和 A2A 入口，打印响应后退出。
 * <p>
 * 带参数 {@code serve} 启动时常驻在 8090 端口。
 * </p>
 *
 * @since 2026-12-02
 */
public final class HostedAgentsDemo {

    private static final Logger log = LoggerFactory.getLogger(HostedAgentsDemo.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final DefaultPrettyPrinter PRINTER = new DefaultPrettyPrinter()
        .withSeparators(Separators.createDefaultInstance()
            .withObjectFieldValueSpacing(Separators.Spacing.AFTER))
        .withObjectIndenter(new DefaultIndenter("  ", "\n"));

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    private static final String SERVE_ARG = "serve";

    private static final String QUERY = "/v1/query";

    private static final String AGENTS = "/a2a/agents";

    private static final String DATA_CARD = "/a2a/agents/data/.well-known/agent-card.json";

    private static final String DATA_A2A = "/a2a/agents/data";

    private HostedAgentsDemo() {
    }

    /**
     * 启动服务并调用示例接口。
     *
     * @param args 为 {@code serve} 时服务常驻在 8090 端口
     * @throws IOException 请求失败
     * @throws InterruptedException 等待响应时被中断
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        boolean serve = args.length > 0 && SERVE_ARG.equals(args[0]);
        String[] runArgs = serve
            ? new String[0]
            : new String[] {"--server.port=0", "--spring.main.log-startup-info=false"};
        ConfigurableApplicationContext context = new SpringApplicationBuilder(MyAgentApplication.class)
            .bannerMode(Banner.Mode.OFF)
            .run(runArgs);
        String port = context.getEnvironment().getProperty("local.server.port");
        String base = "http://127.0.0.1:" + port;
        log.info("MyAgentApplication started on port {}", port);
        if (serve) {
            return;
        }
        try {
            call("POST", base + QUERY, queryBody(null, "c1", "hello"));
            call("POST", base + QUERY, queryBody("data", "c2", "query"));
            call("POST", base + QUERY, queryBody("unknown", "c3", "query"));
            call("POST", base + QUERY, "{\"agent_id\":7,\"conversation_id\":\"c4\",\"message\":\"query\","
                + "\"stream\":false}");
            call("GET", base + AGENTS, null);
            call("GET", base + DATA_CARD, null);
            call("POST", base + DATA_A2A, sendMessage());
        } finally {
            context.close();
        }
    }

    private static String queryBody(String agentId, String conversationId, String message) {
        return "{" + (agentId == null ? "" : "\"agent_id\":\"" + agentId + "\",") + "\"conversation_id\":\""
            + conversationId + "\",\"message\":\"" + message + "\",\"stream\":false}";
    }

    private static String sendMessage() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\",\"params\":{\"message\":"
            + "{\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hello\"}],\"messageId\":\"m1\"}}}";
    }

    private static void call(String method, String url, String body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        HttpResponse<String> response = HTTP.send(request.build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        log.info("{} {}{}\n{}\n{}", method, URI.create(url).getPath(), body == null ? "" : " " + body,
            response.statusCode(), pretty(response.body()));
    }

    private static String pretty(String body) {
        try {
            return MAPPER.writer(PRINTER).writeValueAsString(MAPPER.readTree(body));
        } catch (JsonProcessingException e) {
            return body;
        }
    }
}
