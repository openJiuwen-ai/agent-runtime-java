/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo.example.corehandler;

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
import java.util.List;

/**
 * 启动 {@link MyAgentApplication}，依次调用 health、Query（非流式、流式）和 reset 接口，打印响应后退出。
 * <p>
 * 带参数 {@code serve} 启动时常驻在 8090 端口。
 * </p>
 *
 * @since 2026-12-02
 */
public final class CoreHandlerDemo {

    private static final Logger log = LoggerFactory.getLogger(CoreHandlerDemo.class);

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

    private static final String HEALTH = "/health";

    private static final String QUERY = "/v1/query";

    private static final String RESET = "/v1/reset_conversation";

    private static final String QUESTION = "What is the capital of France? Answer in one short sentence.";

    private CoreHandlerDemo() {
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
            call("GET", base + HEALTH, null);
            call("POST", base + QUERY, queryBody("demo-c1", false));
            call("POST", base + QUERY, queryBody("demo-c2", true));
            call("POST", base + RESET, "{\"conversation_id\":\"demo-c1\"}");
        } finally {
            context.close();
        }
    }

    private static String queryBody(String conversationId, boolean stream) {
        return "{\"conversation_id\":\"" + conversationId + "\",\"message\":\"" + QUESTION + "\",\"stream\":"
            + stream + "}";
    }

    private static void call(String method, String url, String body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        HttpResponse<String> response = HTTP.send(request.build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        log.info("{} {}{}\n{}\n{}", method, URI.create(url).getPath(), body == null ? "" : " " + body,
            response.statusCode(), format(response.body()));
    }

    /**
     * JSON 响应缩进输出；SSE 流超过 4 个事件时只保留首尾两个事件。
     */
    private static String format(String body) {
        if (body.startsWith("data:")) {
            List<String> events = body.lines().filter(line -> line.startsWith("data:")).toList();
            if (events.size() > 4) {
                return events.get(0) + "\n... " + (events.size() - 2) + " events omitted ...\n"
                    + events.get(events.size() - 1);
            }
            return body;
        }
        try {
            return MAPPER.writer(PRINTER).writeValueAsString(MAPPER.readTree(body));
        } catch (JsonProcessingException e) {
            return body;
        }
    }
}
