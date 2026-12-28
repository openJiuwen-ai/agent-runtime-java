/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Answers.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnectException;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.invocation.InvocationOnMock;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.function.Function;

/**
 * Covers the {@code mcp.*} RPCs over a fake connection owner: answer shapes the WebUI reads, stored states, races
 * between a running connect and the other operations, and the secrecy of tokens.
 *
 * @since 2026-12-23
 */
@Timeout(30)
class McpRequestHandlerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "tok-9f8e7d6c5b4a";
    private static final List<McpToolInfo> TOOLS = List.of(new McpToolInfo("search", "Searches"));

    @TempDir
    private Path dataRoot;

    private final Map<String, String> environment = new HashMap<>();
    private final FakeConnector connector = new FakeConnector();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Path directory;
    private McpRequestHandler handler;

    @BeforeEach
    void setUp() {
        directory = ExtensionPaths.personal(dataRoot).mcpDirectory();
        handler = newHandler();
        logs.start();
        logger().addAppender(logs);
        logger().setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        logger().detachAppender(logs);
        logger().setLevel(null);
    }

    @Test
    void handle_unknownMethod_isNotFound() {
        assertThat(call("mcp.install", Map.of()).getCode()).isEqualTo("METHOD_NOT_FOUND");
    }

    @Test
    void register_remoteServer_storesDefinitionWithoutConnecting() throws IOException {
        // When
        Map<String, Object> answer = ok("mcp.register_custom", Map.of("name", " web ", "transport", "http",
                "url", "https://h/mcp", "headers", Map.of("Authorization", "Bearer literal-1234", "X", "${VAR}")));

        // Then
        assertThat(answer).containsEntry("type", "registered").containsEntry("name", "web");
        assertThat(answer.get("item").toString()).doesNotContain("literal-1234");
        JsonNode server = record("web");
        assertThat(server.path("transport").asText()).isEqualTo("streamable-http");
        assertThat(server.path("integration_type").asText()).isEqualTo("remote-mcp");
        assertThat(server.path("state").asText()).isEqualTo("registered");
        assertThat(server.path("enabled").isBoolean()).isTrue();
        assertThat(server.path("server_id_scope").asText()).isEqualTo("mcp:web");
        assertThat(server.at("/headers/X").asText()).isEqualTo("${VAR}");
        assertThat(server.path("update_time").asLong()).isPositive();
        assertThat(connector.connected).isEmpty();
    }

    /**
     * The rule of the Python kernel: the name or the content of a value decides.
     */
    @Test
    void register_answer_masksOnlyWhatLooksLikeASecret() {
        Map<String, Object> answer = ok("mcp.register_custom", Map.of("name", "web", "transport", "http",
                "url", "https://example.com/mcp", "headers", Map.of("X-Client", "demo", "X_API_KEY", "k1",
                        "X-Auth", "Bearer abc", "Authorization", "${T}")));

        assertThat(answer.get("item")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("url", "https://example.com/mcp")
                .containsEntry("headers", Map.of("X-Client", "demo", "X_API_KEY", "***", "X-Auth", "***",
                        "Authorization", "***"));
    }

    @Test
    void register_stdioCommandLine_isSplitOnlyWithoutArguments() throws IOException {
        ok("mcp.register_custom", Map.of("name", "a", "transport", "stdio", "command", "npx  -y pkg"));
        ok("mcp.register_custom", Map.of("name", "b", "transport", "stdio", "command", "my tool", "args",
                List.of("x", 1), "env", Map.of("PORT", 8080)));
        ok("mcp.register_custom", Map.of("name", "c", "transport", "stdio", "command", "run", "args", "one two"));

        assertThat(record("a").path("command").asText()).isEqualTo("npx");
        assertThat(record("a").path("args").toString()).isEqualTo("[\"-y\",\"pkg\"]");
        assertThat(record("b").path("command").asText()).isEqualTo("my tool");
        assertThat(record("b").path("args").toString()).isEqualTo("[\"x\",\"1\"]");
        assertThat(record("b").at("/env/PORT").toString()).isEqualTo("\"8080\"");
        assertThat(record("c").path("args").toString()).isEqualTo("[\"one two\"]");
    }

    @Test
    void register_invalidParameters_areRefused() {
        assertThat(failure("mcp.register_custom", Map.of("transport", "sse", "url", "u")))
                .isEqualTo("MCP_BAD_REQUEST: mcp name is required");
        assertThat(failure("mcp.register_custom", Map.of("name", "a", "transport", "ws", "url", "u")))
                .contains("transport must be one of");
        assertThat(failure("mcp.register_custom", Map.of("name", "a", "transport", "stdio")))
                .contains("stdio transport requires command");
        assertThat(failure("mcp.register_custom", Map.of("name", "a", "transport", "sse", "url", " ")))
                .contains("remote transport requires url");
        for (String name : List.of("..", "a/b", "a\\b", "a:b", "a\u0000b",
                "x".repeat(251))) {
            assertThat(failure("mcp.register_custom", Map.of("name", name, "transport", "sse", "url", "u")))
                    .as(name).startsWith("MCP_BAD_REQUEST: mcp name");
        }
        assertThat(directory.resolve("state.json")).doesNotExist();
    }

    @Test
    void register_nameUnfitForAFunction_isAccepted() {
        // The adapter maps such names for the model; the form of the WebUI allows them.
        for (String name : List.of("Bing Search", "foo.bar", "\u5fc5\u5e94\u641c\u7d22", "x".repeat(64))) {
            connected(name);

            assertThat(shownState(name)).as(name).isEqualTo("connected");
        }
    }

    @Test
    void register_optionalFieldsNotSent_areKept() throws IOException {
        // Given: an edit of the personal WebUI names neither of the optional fields.
        write("{\"mcp\":{\"web\":{\"transport\":\"http\",\"url\":\"u\",\"timeout_s\":5,\"cwd\":\"/x\","
                + "\"dynamic_token_url\":\"d\",\"ssl_verify\":false,\"server_tls_verify\":true}}}");

        // When
        ok("mcp.register_custom", Map.of("name", "web", "transport", "streamable-http", "url", "https://new"));

        // Then
        JsonNode server = record("web");
        assertThat(server.path("url").asText()).isEqualTo("https://new");
        assertThat(server.path("timeout_s").asInt()).isEqualTo(5);
        assertThat(server.path("cwd").asText()).isEqualTo("/x");
        assertThat(server.path("dynamic_token_url").asText()).isEqualTo("d");
        assertThat(server.path("ssl_verify").toString()).isEqualTo("false");
        assertThat(server.path("server_tls_verify").toString()).isEqualTo("true");

        // And: the enterprise form sends them empty to clear them.
        Map<String, Object> cleared = new HashMap<>(Map.of("name", "web", "transport", "http", "url", "u", "cwd", ""));
        for (String key : List.of("timeout_s", "dynamic_token_url", "ssl_verify", "server_tls_verify")) {
            cleared.put(key, null);
        }
        ok("mcp.register_custom", cleared);
        assertThat(record("web").fieldNames()).toIterable().doesNotContain("timeout_s", "cwd", "dynamic_token_url",
                "ssl_verify", "server_tls_verify");
    }

    @Test
    void connect_stdioServerWithWorkingDirectory_isRefused() throws IOException {
        write("{\"mcp\":{\"tool\":{\"transport\":\"stdio\",\"command\":\"c\",\"cwd\":\"/x\","
                + "\"state\":\"connected\"}}}");

        HandlerResult result = call("mcp.connect", Map.of("name", "tool"));

        assertThat(result.getCode()).isEqualTo("MCP_BAD_REQUEST");
        assertThat(result.getMessage()).contains("working directory");
        assertThat(shownState("tool")).isEqualTo("disconnected");
        assertThat(connector.connected).isEmpty();
    }

    @Test
    void refusal_referenceInHostOrPath_neitherRegisteredNorConnected() throws IOException {
        for (String url : List.of("https://h/${KEY}/mcp", "https://${KEY}.h/mcp", "https://h/${KEY}?a=b")) {
            // Given: a record of the Python kernel, which allows such an address.
            write("{\"mcp\":{\"web\":{\"transport\":\"http\",\"url\":\"" + url + "\",\"state\":\"connected\"}}}");
            ok("mcp.save_credentials", Map.of("name", "web", "tokens", Map.of("KEY", SECRET)));

            // When
            HandlerResult registered = call("mcp.register_custom",
                    Map.of("name", "new", "transport", "http", "url", url));
            HandlerResult connected = call("mcp.connect", Map.of("name", "web"));

            // Then: agent-core would log the resolved address.
            for (HandlerResult result : List.of(registered, connected)) {
                assertThat(result.getCode()).as(url).isEqualTo("MCP_BAD_REQUEST");
                assertThat(result.getMessage()).contains("query parameter").doesNotContain(SECRET);
            }
        }
        assertThat(connector.connected).isEmpty();
    }

    @Test
    void register_nameOfPackage_isConflict() throws IOException {
        Files.createDirectories(directory.resolve("mcp_builtins/pack"));

        HandlerResult result = call("mcp.register_custom", Map.of("name", "pack", "transport", "sse", "url", "u"));

        assertThat(result.getCode()).isEqualTo("MCP_NAME_CONFLICT");
        assertThat(result.getDetails()).containsEntry("type", "bad_request").containsEntry("name", "pack");
    }

    @Test
    void register_existingName_replacesDefinitionAndDisconnects() throws IOException {
        // Given: a connected stdio server with settings of the Python kernel.
        write("{\"mcp\":{\"my server\":{\"transport\":\"stdio\",\"command\":\"c\",\"args\":[\"${OLD}\"],"
                + "\"env\":{\"A\":\"b\"},\"timeout_s\":5,\"cwd\":\"/x\",\"enabled\":true,\"is_default\":true,"
                + "\"future\":1,\"state\":\"connected\",\"integration_type\":\"stdio-mcp\"}}}");

        // When
        ok("mcp.register_custom", Map.of("name", "my server", "transport", "sse", "url", "https://h"));

        // Then
        JsonNode server = record("my server");
        assertThat(server.fieldNames()).toIterable().containsExactlyInAnyOrder("transport", "url", "enabled",
                "is_default", "future", "state", "integration_type", "server_id_scope", "update_time");
        assertThat(server.path("is_default").asBoolean()).isTrue();
        assertThat(server.path("state").asText()).isEqualTo("registered");
        assertThat(connector.disconnected).containsExactly("/my server");
    }

    @Test
    void list_views_showOnlyCustomServersUnderMine() throws IOException {
        register("web", Map.of());
        write(Files.readString(directory.resolve("state.json")).replaceFirst("\"mcp\" : \\{",
                "\"mcp\" : { \"pack\" : {\"url\":\"u\",\"state\":\"connected\"},"));
        Files.createDirectories(directory.resolve("mcp_hub/pack"));

        for (String filter : List.of("mine", "local")) {
            Map<String, Object> answer = ok("mcp.list", Map.of("filter", filter, "cache_mode", "prefer_cache"));
            assertThat(answer).containsEntry("total", 1).containsEntry("page", 1).containsEntry("has_more", false);
            assertThat(items(answer).get(0)).containsEntry("id", "web").containsEntry("name", "web")
                    .containsEntry("display_name", "web").containsEntry("source", "local")
                    .containsEntry("editable", true).containsEntry("installed", true)
                    .containsEntry("integration_type", "remote-mcp")
                    .containsEntry("connection_state", "disconnected").containsKeys("description", "category",
                            "has_bundled_skills", "icon", "tags", "update_time");
        }
        for (Map<String, Object> params : List.<Map<String, Object>>of(Map.of(), Map.of("filter", "builtin"),
                Map.of("filter", "plaza", "source", List.of("hub"), "installed", true, "category", "finance-wealth",
                        "query", "x", "sort_by", "hot_score", "order", "desc", "page", 1, "page_size", 24))) {
            assertThat(ok("mcp.list", params)).containsEntry("type", "list").containsEntry("items", List.of())
                    .containsEntry("total", 0).containsEntry("has_more", false).containsEntry("degraded", false);
        }
    }

    @Test
    void list_pagingSortingAndFilters_followTheWebUi() throws IOException {
        write("{\"mcp\":{\"Beta\":{\"url\":\"u\",\"update_time\":300},\"alpha\":{\"url\":\"u\",\"update_time\":100},"
                + "\"gamma\":{\"url\":\"u\",\"update_time\":200},\"delta\":{\"url\":\"u\"}}}");

        assertThat(listed("sort_by", "update_time")).containsExactly("Beta", "gamma", "alpha", "delta");
        assertThat(listed("sort_by", "update_time", "order", "asc"))
                .containsExactly("delta", "alpha", "gamma", "Beta");
        assertThat(listed("sort_by", "name", "order", "asc")).containsExactly("alpha", "Beta", "delta", "gamma");
        assertThat(listed("sort_by", "name", "order", "desc")).containsExactly("gamma", "delta", "Beta", "alpha");
        assertThat(listed("query", "AL ph")).containsExactly("alpha");
        assertThat(listed("query", "alpha beta")).isEmpty();
        assertThat(listed("source", List.of("local"))).hasSize(4);
        assertThat(listed("source", List.of("hub"))).isEmpty();

        Map<String, Object> second = ok("mcp.list", Map.of("filter", "mine", "sort_by", "name", "order", "asc",
                "page", 2, "page_size", 3));
        assertThat(items(second)).extracting(card -> card.get("name")).containsExactly("gamma");
        assertThat(second).containsEntry("total", 4).containsEntry("page", 2).containsEntry("page_size", 3)
                .containsEntry("has_more", false);
        assertThat(ok("mcp.list", Map.of("filter", "mine", "page", 1, "page_size", 3)))
                .containsEntry("has_more", true);
        assertThat(items(ok("mcp.list", Map.of("filter", "mine", "page", Integer.MAX_VALUE)))).isEmpty();
    }

    @Test
    void list_connectedServerWithoutToken_isShownDisconnected() throws IOException {
        write("{\"mcp\":{\"web\":{\"url\":\"u\",\"headers\":{\"A\":\"${T}\"},\"state\":\"connected\"}}}");

        assertThat(shownState("web")).isEqualTo("disconnected");
        environment.put("T", "x");
        assertThat(shownState("web")).isEqualTo("connected");
    }

    @Test
    void show_server_returnsUnmaskedEditFieldsAndLiteralReferences() {
        ok("mcp.register_custom", Map.of("name", "web", "transport", "sse", "url", "https://h", "headers",
                Map.of("Authorization", "Bearer ${T}", "X-Key", "literal"), "timeout_s", 9));
        ok("mcp.save_credentials", Map.of("name", "web", "tokens", Map.of("T", SECRET)));

        Map<String, Object> answer = ok("mcp.show", Map.of("id", "web"));

        Map<String, Object> item = map(answer.get("item"));
        assertThat(item).containsEntry("transport", "sse").containsEntry("url", "https://h")
                .containsEntry("headers", Map.of("Authorization", "Bearer ${T}", "X-Key", "literal"))
                .containsEntry("env", Map.of()).containsEntry("args", List.of()).containsEntry("timeout_s", 9)
                .containsEntry("tools", List.of()).containsEntry("skills", List.of())
                .containsEntry("bundled_skills", List.of()).containsEntry("editable", true);
        assertThat(failure("mcp.show", Map.of("id", "other"))).startsWith("MCP_NOT_FOUND");
        assertThat(failure("mcp.show", Map.of())).startsWith("MCP_BAD_REQUEST");
    }

    @Test
    void show_connectedServer_opensConnectionForTheTools() {
        connected("web");
        connector.open.clear(); // as after a restart

        assertThat(map(ok("mcp.show", Map.of("name", "web")).get("item")).get("tools"))
                .isEqualTo(List.of(Map.of("name", "search", "description", "Searches")));

        connector.open.clear();
        connector.behaviour = spec -> {
            throw new McpConnectException("MCP_UNREACHABLE", "x", null, null);
        };
        assertThat(map(ok("mcp.show", Map.of("id", "web")).get("item"))).containsEntry("tools", List.of())
                .containsEntry("connection_state", "connected");
    }

    @Test
    void show_disconnectedWhileToolsAreRead_leavesNoConnection() throws Exception {
        connected("web");
        connector.open.clear();
        connector.block();
        FutureTask<HandlerResult> show = start("mcp.show", Map.of("id", "web"));
        connector.entered.await();

        ok("mcp.disconnect", Map.of("name", "web"));
        connector.release.countDown();

        assertThat(show.get().isSuccess()).isTrue();
        assertThat(connector.open).isEmpty();
    }

    @Test
    void connect_server_storesStateAndPassesResolvedDefinition() throws IOException {
        ok("mcp.register_custom", Map.of("name", "web", "transport", "sse", "url",
                "https://h/mcp?part=${PART}", "headers", Map.of("Authorization", "Bearer ${T}")));
        ok("mcp.save_credentials", Map.of("name", "web", "tokens", Map.of("T", SECRET)));
        environment.put("PART", "p");

        Map<String, Object> answer = ok("mcp.connect", Map.of("name", "web"));

        assertThat(answer).containsEntry("type", "connected").containsEntry("name", "web")
                .containsEntry("applied", true);
        assertThat(answer.get("item").toString()).doesNotContain(SECRET);
        assertThat(connector.connected).singleElement().satisfies(spec -> {
            assertThat(spec.url()).isEqualTo("https://h/mcp?part=p");
            assertThat(spec.headers()).containsEntry("Authorization", "Bearer " + SECRET);
        });
        assertThat(connector.statesDuringConnect).containsExactly("connecting");
        assertThat(record("web").path("state").asText()).isEqualTo("connected");
        assertThat(new McpServerCatalog(ExtensionPaths.personal(dataRoot), environment::get).resolve(List.of("web")))
                .isEqualTo(connector.connected);
    }

    @Test
    void connect_missingValues_asksForCredentials() throws IOException {
        ok("mcp.register_custom", Map.of("name", "tool", "transport", "stdio", "command", "c", "args",
                List.of("${ZED}"), "env", Map.of("K", "${ALPHA}", "E", "${GIVEN}")));
        environment.put("GIVEN", "g");
        environment.put("ALPHA", " ");

        Map<String, Object> answer = ok("mcp.connect", Map.of("name", "tool"));

        assertThat(answer).containsEntry("type", "credentials_required").containsEntry("credentials_required", true)
                .containsEntry("required_tokens", List.of("ALPHA", "ZED")).containsEntry("credential_kind", "token")
                .containsEntry("integration_type", "stdio-mcp").containsEntry("name", "tool");
        assertThat(record("tool").path("state").asText()).isEqualTo("registered");
        assertThat(connector.connected).isEmpty();

        assertThat(ok("mcp.save_credentials", Map.of("name", "tool", "tokens", Map.of("ZED", "z", "ALPHA", "a"))))
                .containsEntry("type", "credentials_saved").containsEntry("saved_keys", List.of("ALPHA", "ZED"));
        assertThat(ok("mcp.connect", Map.of("name", "tool"))).containsEntry("type", "connected");
    }

    @Test
    void connect_failure_passesDetailsAndKeepsToken() throws IOException {
        tokenServer("web");
        connector.behaviour = spec -> {
            throw new McpConnectException("MCP_HTTP_ERROR", "Server returned HTTP 503", Map.of("status", "503"), null);
        };

        HandlerResult result = call("mcp.connect", Map.of("name", "web"));

        assertThat(result.getCode()).isEqualTo("MCP_HTTP_ERROR");
        assertThat(result.getMessage()).isEqualTo("Server returned HTTP 503");
        assertThat(result.getDetails()).isEqualTo(Map.of("type", "connect_failed", "name", "web", "status", "503"));
        assertThat(record("web").path("state").asText()).isEqualTo("registered");
        assertThat(new McpCredentialStore(directory).load("web")).containsEntry("T", SECRET);
    }

    @Test
    void connect_rejectedToken_isForgotten() {
        tokenServer("web");
        connector.behaviour = spec -> {
            throw new McpConnectException("MCP_AUTH_REJECTED", "Authentication rejected", null, null);
        };

        assertThat(call("mcp.connect", Map.of("name", "web")).getCode()).isEqualTo("MCP_AUTH_REJECTED");
        assertThat(ok("mcp.connect", Map.of("name", "web"))).containsEntry("type", "credentials_required");
    }

    @Test
    void connect_unknownOrPackagedOrDamagedServer_fails() throws IOException {
        write("{\"mcp\":{\"bad\":{\"transport\":\"stdio\"},\"pack\":{\"url\":\"u\"}}}");
        Files.createDirectories(directory.resolve("mcp_local/pack"));

        HandlerResult unknown = call("mcp.connect", Map.of("name", "other"));
        assertThat(unknown.getCode()).isEqualTo("MCP_NOT_FOUND");
        assertThat(unknown.getDetails()).containsEntry("type", "connect_failed");
        assertThat(call("mcp.connect", Map.of("name", "pack")).getCode()).isEqualTo("MCP_NOT_FOUND");
        assertThat(call("mcp.connect", Map.of("name", "bad")).getCode()).isEqualTo("MCP_INVALID_CONFIG");
        assertThat(call("mcp.connect", Map.of()).getCode()).isEqualTo("MCP_BAD_REQUEST");
    }

    @Test
    void cancel_runningConnect_answersCancelledAndClosesConnection() throws Exception {
        // Given
        register("web", Map.of());
        connector.block();
        FutureTask<HandlerResult> connect = start("mcp.connect", Map.of("name", "web"));
        connector.entered.await();
        assertThat(shownState("web")).isEqualTo("connecting");

        // When
        assertThat(ok("mcp.cancel_connect", Map.of("name", "web")))
                .isEqualTo(Map.of("type", "cancelled", "name", "web"));
        assertThat(shownState("web")).isEqualTo("disconnected");
        connector.release.countDown();

        // Then
        assertThat(connect.get().isSuccess()).isTrue();
        assertThat(connect.get().getResult()).containsEntry("type", "cancelled").containsEntry("name", "web");
        assertThat(record("web").path("state").asText()).isEqualTo("registered");
        assertThat(connector.open).isEmpty();
    }

    @Test
    void cancel_connectThatFailsLater_answersCancelledAndKeepsToken() throws Exception {
        tokenServer("web");
        connector.block();
        connector.behaviour = spec -> {
            throw new McpConnectException("MCP_AUTH_REJECTED", "x", null, null);
        };
        FutureTask<HandlerResult> connect = start("mcp.connect", Map.of("name", "web"));
        connector.entered.await();

        ok("mcp.cancel_connect", Map.of("name", "web"));
        connector.release.countDown();

        assertThat(connect.get().getResult()).containsEntry("type", "cancelled");
        assertThat(new McpCredentialStore(directory).load("web")).containsEntry("T", SECRET);
    }

    @Test
    void saveCredentials_duringConnect_withdrawsItAndKeepsTheNewToken() throws Exception {
        // Given: a connect with a token the server is about to refuse.
        tokenServer("web");
        connector.block();
        connector.behaviour = spec -> {
            if (spec.headers().containsValue("Bearer " + SECRET)) {
                throw new McpConnectException("MCP_AUTH_REJECTED", "x", null, null);
            }
            return TOOLS;
        };
        FutureTask<HandlerResult> old = start("mcp.connect", Map.of("name", "web"));
        connector.entered.await();

        // When: the user corrects the token and connects again.
        ok("mcp.save_credentials", Map.of("name", "web", "tokens", Map.of("T", "corrected")));
        assertThat(shownState("web")).isEqualTo("disconnected");
        CountDownLatch oldRelease = connector.release;
        connector.release = new CountDownLatch(0);
        Map<String, Object> second = ok("mcp.connect", Map.of("name", "web"));
        oldRelease.countDown();

        // Then
        assertThat(second).containsEntry("type", "connected");
        assertThat(old.get().getResult()).containsEntry("type", "cancelled");
        assertThat(new McpCredentialStore(directory).load("web")).containsEntry("T", "corrected");
        assertThat(record("web").path("state").asText()).isEqualTo("connected");
    }

    @Test
    void connect_unexpectedFailure_doesNotLeaveTheServerConnecting() throws IOException {
        register("web", Map.of());
        connector.behaviour = spec -> {
            throw new IllegalStateException("unexpected");
        };

        assertThat(call("mcp.connect", Map.of("name", "web")).getCode()).isEqualTo("MCP_INTERNAL");

        assertThat(record("web").path("state").asText()).isEqualTo("registered");
        connector.behaviour = spec -> TOOLS;
        assertThat(ok("mcp.connect", Map.of("name", "web"))).containsEntry("type", "connected");
    }

    @Test
    void cancel_noConnectSeenYet_doesNotStopALaterConnect() throws IOException {
        // Given: the token dialog is closed, or the connect still waits for a thread.
        register("web", Map.of());
        ok("mcp.cancel_connect", Map.of("name", "web"));
        ok("mcp.cancel_connect", Map.of("name", "unknown"));

        // When, then: the connect that arrives afterwards is a normal one.
        assertThat(ok("mcp.connect", Map.of("name", "web"))).containsEntry("type", "connected");

        // And a cancel that arrives after the success does not take the server away.
        ok("mcp.cancel_connect", Map.of("name", "web"));
        assertThat(record("web").path("state").asText()).isEqualTo("connected");
    }

    @Test
    void connect_afterCancel_isNotDisturbedByTheOldAttempt() throws Exception {
        // Given: a cancelled connect that has not ended yet.
        register("web", Map.of());
        connector.block();
        CountDownLatch oldRelease = connector.release;
        FutureTask<HandlerResult> old = start("mcp.connect", Map.of("name", "web"));
        connector.entered.await();
        ok("mcp.cancel_connect", Map.of("name", "web"));

        // When: a second one runs while the first one ends.
        connector.block();
        FutureTask<HandlerResult> second = start("mcp.connect", Map.of("name", "web"));
        connector.entered.await();
        oldRelease.countDown();
        assertThat(old.get().getResult()).containsEntry("type", "cancelled");
        connector.release.countDown();

        // Then
        assertThat(second.get().getResult()).containsEntry("type", "connected");
        assertThat(record("web").path("state").asText()).isEqualTo("connected");
        assertThat(connector.open).containsOnlyKeys("/web");
    }

    @Test
    void connect_twiceAtOnce_sharesOneAttempt() throws Exception {
        register("web", Map.of());
        connector.block();
        FutureTask<HandlerResult> first = start("mcp.connect", Map.of("name", "web"));
        connector.entered.await();
        FutureTask<HandlerResult> second = new FutureTask<>(() -> call("mcp.connect", Map.of("name", "web")));
        Thread joining = new Thread(second, "second-connect");
        joining.start();
        await().until(() -> joining.getState() == Thread.State.WAITING);

        connector.release.countDown();

        assertThat(first.get().getResult()).containsEntry("type", "connected");
        assertThat(second.get().getResult()).containsEntry("type", "connected");
        assertThat(connector.connected).hasSize(1);
        assertThat(record("web").path("state").asText()).isEqualTo("connected");
    }

    @Test
    void editOrDelete_duringConnect_wins() throws Exception {
        for (String method : List.of("mcp.register_custom", "mcp.disconnect", "mcp.delete_custom")) {
            register("web", Map.of());
            connector.block();
            FutureTask<HandlerResult> connect = start("mcp.connect", Map.of("name", "web"));
            connector.entered.await();

            ok(method, Map.of("name", "web", "transport", "sse", "url", "https://other"));
            connector.release.countDown();

            assertThat(connect.get().getResult()).as(method).containsEntry("type", "cancelled");
            assertThat(record("web").path("state").asText("none")).as(method).isNotIn("connected", "connecting");
            assertThat(connector.open).as(method).isEmpty();
        }
    }

    @Test
    void firstRequest_serverLeftConnecting_isSettled() throws IOException {
        String packaged = "{\"url\":\"u\",\"state\":\"connecting\"}";
        write("{\"mcp\":{\"web\":{\"url\":\"u\",\"state\":\"connecting\"},\"pack\":" + packaged + "}}");
        Files.createDirectories(directory.resolve("mcp_hub/pack"));

        assertThat(shownState("web")).isEqualTo("disconnected");

        assertThat(record("web").path("state").asText()).isEqualTo("registered");
        assertThat(record("pack")).isEqualTo(MAPPER.readTree(packaged));
    }

    @Test
    void disconnect_server_keepsDefinitionAndForgetsTokens() throws IOException {
        tokenServer("web");
        ok("mcp.connect", Map.of("name", "web"));

        assertThat(ok("mcp.disconnect", Map.of("name", "web"))).containsEntry("type", "disconnected")
                .containsEntry("applied", true)
                .containsEntry("item", Map.of("name", "web", "removed", true, "state", "registered"));

        assertThat(record("web").path("state").asText()).isEqualTo("registered");
        assertThat(connector.open).isEmpty();
        assertThat(new McpCredentialStore(directory).load("web")).isEmpty();
        assertThat(ok("mcp.disconnect", Map.of("name", "unknown")))
                .containsEntry("item", Map.of("name", "unknown", "removed", false));
    }

    @Test
    void delete_server_removesEverything() {
        tokenServer("web");
        ok("mcp.connect", Map.of("name", "web"));

        assertThat(ok("mcp.delete_custom", Map.of("name", "web"))).containsEntry("type", "deleted")
                .containsEntry("applied", true)
                .containsEntry("item", Map.of("name", "web", "removed", true, "was_connected", true));

        assertThat(listed()).isEmpty();
        assertThat(connector.open).isEmpty();
        assertThat(new McpCredentialStore(directory).load("web")).isEmpty();
        HandlerResult again = call("mcp.delete_custom", Map.of("name", "web"));
        assertThat(again.getCode()).isEqualTo("MCP_NOT_FOUND");
        assertThat(again.getDetails()).containsEntry("type", "delete_failed");
    }

    @Test
    void uninstall_severalServers_reportsEachOne() throws IOException {
        register("a", Map.of());
        register("b", Map.of());
        Files.createDirectories(directory.resolve("mcp_builtins/pack"));

        Map<String, Object> answer = ok("mcp.uninstall", Map.of("ids", List.of("a", "none", "pack", " ")));

        assertThat(answer).containsEntry("type", "uninstalled").containsEntry("applied", false)
                .doesNotContainKey("result");
        assertThat(((List<?>) answer.get("results")).stream().map(McpRequestHandlerTest::map)
                .map(result -> result.get("ok") + " " + result.get("code")))
                .containsExactly("true null", "false MCP_NOT_FOUND", "false MCP_BUILTIN_NOT_REMOVABLE",
                        "false MCP_BAD_REQUEST");
        assertThat(listed()).containsExactly("b");
        assertThat(ok("mcp.uninstall", Map.of("id", "b"))).containsEntry("applied", true);
        assertThat(failure("mcp.uninstall", Map.of("ids", List.of()))).isEqualTo("MCP_BAD_REQUEST: ids is required");
    }

    @Test
    void saveCredentials_invalidTokens_areRefused() {
        assertThat(call("mcp.save_credentials", Map.of("name", "a")).getCode()).isEqualTo("MCP_BAD_REQUEST");
        assertThat(call("mcp.save_credentials", Map.of("name", "a", "tokens", Map.of())).getCode())
                .isEqualTo("MCP_BAD_REQUEST");
        Map<String, Object> nothing = new HashMap<>();
        nothing.put("K", null);
        assertThat(ok("mcp.save_credentials", Map.of("name", "a", "tokens", nothing)))
                .containsEntry("saved_keys", List.of());
    }

    @Test
    void handle_damagedState_isReportedAndKept() throws IOException {
        write("{ damaged");

        HandlerResult result = call("mcp.register_custom", Map.of("name", "a", "transport", "sse", "url", "u"));

        assertThat(result.getCode()).isEqualTo("MCP_INTERNAL");
        assertThat(result.getMessage()).contains("state.json").doesNotContain(dataRoot.toString());
        assertThat(Files.readString(directory.resolve("state.json"))).isEqualTo("{ damaged");
    }

    @Test
    void handle_tenants_areSeparate() {
        register("web", Map.of());

        assertThat(callAsTenant("mcp.list", Map.of("filter", "mine")).getResult()).containsEntry("total", 0);
    }

    @Test
    void connect_tenantNamesEnvironmentVariable_doesNotReceiveItsValue() {
        // Given
        directory = ExtensionPaths.enterprise(dataRoot, TenantKey.of("g", "b", "u")).mcpDirectory();
        environment.put("OPERATOR_KEY", SECRET);
        callAsTenant("mcp.register_custom", Map.of("name", "web", "transport", "sse", "url", "https://h", "headers",
                Map.of("X", "${OPERATOR_KEY}")));

        // When, then: the value is asked for, as for any variable without one.
        assertThat(callAsTenant("mcp.connect", Map.of("name", "web")).getResult())
                .containsEntry("type", "credentials_required")
                .containsEntry("required_tokens", List.of("OPERATOR_KEY"));
        assertThat(connector.connected).isEmpty();

        callAsTenant("mcp.save_credentials", Map.of("name", "web", "tokens", Map.of("OPERATOR_KEY", "own")));
        assertThat(callAsTenant("mcp.connect", Map.of("name", "web")).getResult()).containsEntry("type", "connected");
        assertThat(connector.connected).singleElement()
                .satisfies(spec -> assertThat(spec.headers()).isEqualTo(Map.of("X", "own")));
    }

    @Test
    void registerAndConnect_stdioServerOfTenant_areRefused() throws IOException {
        // Given: a record that reached the tenant's file in another way, with a reference that has no value.
        directory = ExtensionPaths.enterprise(dataRoot, TenantKey.of("g", "b", "u")).mcpDirectory();
        String content = "{\"mcp\":{\"tool\":{\"transport\":\"stdio\",\"command\":\"c\",\"args\":[\"${A}\"],"
                + "\"state\":\"connected\"}}}";
        write(content);

        // When
        HandlerResult register = callAsTenant("mcp.register_custom",
                Map.of("name", "new", "transport", "stdio", "command", "c"));
        HandlerResult connect = callAsTenant("mcp.connect", Map.of("name", "tool"));

        // Then
        assertThat(register.getCode()).isEqualTo("MCP_BAD_REQUEST");
        assertThat(register.getMessage()).contains("stdio");
        assertThat(connect.getCode()).isEqualTo("MCP_BAD_REQUEST");
        assertThat(connect.getDetails()).isEqualTo(Map.of("type", "connect_failed", "name", "tool"));
        assertThat(map(callAsTenant("mcp.show", Map.of("id", "tool")).getResult().get("item")))
                .containsEntry("connection_state", "disconnected");
        assertThat(connector.connected).isEmpty();
        assertThat(Files.readString(directory.resolve("state.json"))).isEqualTo(content);
    }

    @Test
    void handle_anyOperation_neverRevealsATokenOrTheTenantKey() {
        // Given: a transport that quotes the token in every failure, as an HTTP client does with an invalid header.
        tokenServer("web");
        List<HandlerResult> answers = new ArrayList<>();
        connector.behaviour = spec -> {
            throw new IllegalArgumentException("invalid header value: " + spec.headers());
        };
        connector.disconnectFailure = new IllegalStateException(SECRET);

        // When
        answers.add(call("mcp.connect", Map.of("name", "web")));
        connector.behaviour = spec -> {
            throw new McpConnectException("MCP_UNREACHABLE", "Cannot reach the server", null,
                    new IOException("https://h?key=" + SECRET));
        };
        answers.add(call("mcp.connect", Map.of("name", "web")));
        connector.behaviour = spec -> TOOLS;
        answers.add(call("mcp.connect", Map.of("name", "web")));
        answers.add(call("mcp.show", Map.of("id", "web")));
        answers.add(call("mcp.list", Map.of("filter", "mine")));
        answers.add(call("mcp.save_credentials", Map.of("name", "web", "tokens", Map.of("T", SECRET))));
        connector.toolsFailure = new IllegalStateException(SECRET);
        answers.add(call("mcp.show", Map.of("id", "web")));
        answers.add(call("mcp.disconnect", Map.of("name", "web")));

        // Then
        assertThat(answers.get(0).getCode()).isEqualTo("MCP_INTERNAL");
        assertThat(answers.get(6).getCode()).isEqualTo("MCP_INTERNAL");
        for (HandlerResult answer : answers) {
            assertThat(answer.getResult() + " " + answer.getMessage() + " " + answer.getDetails())
                    .doesNotContain(SECRET);
        }
        assertThat(logs.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(SECRET).doesNotContain(dataRoot.toString());
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    private McpRequestHandler newHandler() {
        return new McpRequestHandler(new ExtensionPathResolver(dataRoot), environment::get, connector.connections);
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(McpRequestHandler.class.getPackageName());
    }

    private static E2ARequestContext request(String method, Map<String, Object> params) {
        return new E2ARequestContext(method, params, null, "r", "u", "web", false, Map.of());
    }

    private HandlerResult call(String method, Map<String, Object> params) {
        return handler.handle(request(method, params));
    }

    private HandlerResult callAsTenant(String method, Map<String, Object> params) {
        return handler.handle(new E2ARequestContext(method, params, null, "r", "u", "web", false, Map.of(),
                new E2ARequestContext.TenantIdentity("g", "b", "u")));
    }

    private Map<String, Object> ok(String method, Map<String, Object> params) {
        HandlerResult result = call(method, params);
        assertThat(result.isSuccess()).as(method + " " + result.getCode() + " " + result.getMessage()).isTrue();
        return result.getResult();
    }

    private String failure(String method, Map<String, Object> params) {
        HandlerResult result = call(method, params);
        return result.getCode() + ": " + result.getMessage();
    }

    private FutureTask<HandlerResult> start(String method, Map<String, Object> params) {
        FutureTask<HandlerResult> task = new FutureTask<>(() -> call(method, params));
        new Thread(task, "test-" + method).start();
        return task;
    }

    private void register(String name, Map<String, Object> headers) {
        ok("mcp.register_custom", Map.of("name", name, "transport", "sse", "url", "https://h", "headers", headers));
    }

    private void tokenServer(String name) {
        register(name, Map.of("Authorization", "Bearer ${T}"));
        ok("mcp.save_credentials", Map.of("name", name, "tokens", Map.of("T", SECRET)));
    }

    private void connected(String name) {
        register(name, Map.of());
        assertThat(ok("mcp.connect", Map.of("name", name))).containsEntry("type", "connected");
    }

    private List<Object> listed(Object... params) {
        Map<String, Object> request = new LinkedHashMap<>(Map.of("filter", "mine"));
        for (int i = 0; i < params.length; i += 2) {
            request.put((String) params[i], params[i + 1]);
        }
        return items(ok("mcp.list", request)).stream().map(card -> card.get("name")).toList();
    }

    private Object shownState(String name) {
        return map(ok("mcp.show", Map.of("id", name)).get("item")).get("connection_state");
    }

    private JsonNode record(String name) throws IOException {
        return MAPPER.readTree(directory.resolve("state.json").toFile()).path("mcp").path(name);
    }

    private void write(String content) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("state.json"), content);
    }

    private static List<Map<String, Object>> items(Map<String, Object> answer) {
        return ((List<?>) answer.get("items")).stream().map(McpRequestHandlerTest::map).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    /**
     * Behaviour of the mocked connection owner: it keeps connections by scope and name, as the real one does, and can
     * hold a connect until a test lets it go.
     */
    private final class FakeConnector {
        private final McpConnections connections = mock(McpConnections.class, this::answer);
        private final Map<String, McpServerSpec> open = new ConcurrentHashMap<>();
        private final List<McpServerSpec> connected = new CopyOnWriteArrayList<>();
        private final List<String> disconnected = new CopyOnWriteArrayList<>();
        private final List<String> statesDuringConnect = new CopyOnWriteArrayList<>();
        private volatile Function<McpServerSpec, List<McpToolInfo>> behaviour = spec -> TOOLS;
        private volatile RuntimeException disconnectFailure;
        private volatile RuntimeException toolsFailure;
        private volatile CountDownLatch entered = new CountDownLatch(1);
        private volatile CountDownLatch release = new CountDownLatch(0);

        void block() {
            entered = new CountDownLatch(1);
            release = new CountDownLatch(1);
        }

        private Object answer(InvocationOnMock call) throws Throwable {
            return switch (call.getMethod().getName()) {
                case "connect" -> connect(call.getArgument(0), call.getArgument(1));
                case "tools" -> tools(call.getArgument(0), call.getArgument(1));
                case "disconnect" -> disconnect(call.getArgument(0), call.getArgument(1));
                default -> RETURNS_DEFAULTS.answer(call);
            };
        }

        private List<McpToolInfo> connect(String scope, McpServerSpec spec) {
            CountDownLatch gate = release;
            try {
                statesDuringConnect.add(record(spec.name()).path("state").asText());
                entered.countDown();
                gate.await();
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            List<McpToolInfo> tools = behaviour.apply(spec);
            connected.add(spec);
            open.put(scope + "/" + spec.name(), spec);
            return tools;
        }

        private List<McpToolInfo> tools(String scope, String name) {
            if (toolsFailure != null) {
                throw toolsFailure;
            }
            return open.containsKey(scope + "/" + name) ? TOOLS : List.of();
        }

        private Object disconnect(String scope, String name) {
            if (disconnectFailure != null) {
                throw disconnectFailure;
            }
            open.remove(scope + "/" + name);
            disconnected.add(scope + "/" + name);
            return null;
        }
    }
}
