/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * Port of the {@code k8s_inventory} part of manager_server/tests/unit_tests/manager/test_component_status.py
 * ({@code test_format_cpu_and_memory}) plus {@code list_component_inventory} against a fake API server (plain
 * HTTP: pod lists per label selector and the kubelet summary through {@code nodes/proxy}).
 *
 * @since 2026-12-18
 */
class K8sInventoryTest {
    private static final String GATEWAY_PODS = """
        {"kind":"PodList","apiVersion":"v1","metadata":{},"items":[{
          "metadata":{"name":"gw-a","namespace":"wx","creationTimestamp":"2026-01-01T00:00:00Z"},
          "spec":{"nodeName":"node-a","containers":[
            {"name":"c","resources":{"limits":{"cpu":"500m","memory":"256Mi"}}},
            {"name":"d","resources":{"limits":{"cpu":"1","memory":"1Gi"}}}]},
          "status":{"phase":"Running","startTime":"2026-01-01T00:00:05Z",
            "conditions":[{"type":"Ready","status":"True"}],
            "containerStatuses":[{"name":"c","restartCount":2},{"name":"d","restartCount":1}]}},
          {"metadata":{"name":"gw-b","namespace":"wx","creationTimestamp":"2026-01-02T00:00:00Z"},
          "spec":{"containers":[{"name":"c"}]},
          "status":{"conditions":[{"type":"Ready","status":"True"}]}}]}
        """;

    private static final String AGENT_PODS = """
        {"kind":"PodList","apiVersion":"v1","metadata":{},"items":[{
          "metadata":{"name":"as-0","namespace":"wx"},
          "spec":{"nodeName":"node-a","containers":[{"name":"c"}]},
          "status":{"phase":"Running","conditions":[{"type":"Ready","status":"False"}]}}]}
        """;

    private static final String SUMMARY = """
        {"node":{"nodeName":"node-a"},"pods":[
          {"podRef":{"name":"gw-a","namespace":"wx"},
           "cpu":{"usageNanoCores":120000000},"memory":{"workingSetBytes":268435456}},
          {"podRef":{"name":"gw-a","namespace":"other"},"cpu":{"usageNanoCores":1}},
          {"podRef":{"name":"as-0","namespace":"wx"},"containers":[
            {"cpu":{"usageNanoCores":50000000},"memory":{"usageBytes":1048576}},
            {"cpu":{"usageNanoCores":30000000},"memory":{"workingSetBytes":2097152}}]}]}
        """;

    private HttpServer server;

    private final Map<String, Integer> statusByPath = new ConcurrentHashMap<>();

    private final List<String> requests = new CopyOnWriteArrayList<>();

    private final List<String> authorizations = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        requests.add(path + (query == null ? "" : "?" + query));
        authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
        String body;
        if (path.equals("/api/v1/nodes/node-a/proxy/stats/summary")) {
            body = SUMMARY;
        } else if (path.equals("/api/v1/namespaces/wx/pods") && query.contains("app=jiuwenswarm-gateway")) {
            body = GATEWAY_PODS;
        } else if (path.equals("/api/v1/namespaces/wx/pods") && query.contains("jiuwenswarm-component=agentserver")) {
            body = AGENT_PODS;
        } else {
            body = "{\"kind\":\"PodList\",\"apiVersion\":\"v1\",\"metadata\":{},\"items\":[]}";
        }
        int status = statusByPath.getOrDefault(path + "|" + query, statusByPath.getOrDefault(path, 200));
        if (status != 200) {
            body = "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"message\":\"denied\","
                + "\"reason\":\"Forbidden\",\"code\":" + status + "}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private MockEnvironment tokenEnvironment(Path dir) throws IOException {
        Path token = Files.writeString(dir.resolve("token"), " tok \n");
        return new MockEnvironment()
            .withProperty("MANAGER_DEPLOY_TOKEN", token.toString())
            .withProperty("MANAGER_DEPLOY_API_SERVER", "http://127.0.0.1:" + server.getAddress().getPort())
            .withProperty("MANAGER_DEPLOY_INSECURE_SKIP_TLS_VERIFY", "true");
    }

    @Test
    void formatCpuAndMemory_pythonCases_match() {
        // Given / When / Then (test_format_cpu_and_memory)
        assertThat(K8sInventory.formatCpuMillicores("500m")).isEqualTo("500m");
        assertThat(K8sInventory.formatCpuMillicores("1000000000n")).isEqualTo("1");
        assertThat(K8sInventory.formatCpuMillicores("2")).isEqualTo("2");
        assertThat(K8sInventory.formatMemoryMib("1048576")).isEqualTo("1.0Mi");
        assertThat(K8sInventory.formatMemoryMib("128Mi")).isEqualTo("128Mi");
    }

    @Test
    void formatCpuAndMemory_edgeCases_matchPython() {
        // Given / When / Then
        assertThat(K8sInventory.formatCpuMillicores("1500m")).isEqualTo("1500m");
        assertThat(K8sInventory.formatCpuMillicores("0.25")).isEqualTo("250m");
        assertThat(K8sInventory.formatCpuMillicores("250000u")).isEqualTo("250m");
        assertThat(K8sInventory.formatCpuMillicores("")).isNull();
        assertThat(K8sInventory.formatCpuMillicores("abc")).isNull();
        assertThat(K8sInventory.formatMemoryMib("1280Mi")).isEqualTo("1.2Gi");
        assertThat(K8sInventory.formatMemoryMib("1.5Gi")).isEqualTo("1.5Gi");
        assertThat(K8sInventory.formatMemoryMib("10M")).isEqualTo("9.5Mi");
        assertThat(K8sInventory.formatMemoryMib("10Mi")).isEqualTo("10Mi");
        assertThat(K8sInventory.formatMemoryMib("5Mi")).isEqualTo("5.0Mi");
        assertThat(K8sInventory.formatMemoryMib(null)).isNull();
        assertThat(K8sInventory.formatCpuFromNanocores(120_000_000L)).isEqualTo("120m");
        assertThat(K8sInventory.formatCpuFromNanocores("2000000000")).isEqualTo("2");
        assertThat(K8sInventory.formatCpuFromNanocores(null)).isNull();
        assertThat(K8sInventory.formatMemoryFromBytes(268_435_456L)).isEqualTo("256Mi");
        assertThat(K8sInventory.formatMemoryFromBytes("x")).isNull();
    }

    @Test
    void listComponentInventory_podsAndSummary_aggregated(@TempDir Path dir) throws IOException {
        // Given: the runtime pod list is forbidden
        statusByPath.put("/api/v1/namespaces/wx/pods|labelSelector=app%3Djiuwenswarm-agent-runtime", 403);
        statusByPath.put("/api/v1/namespaces/wx/pods|labelSelector=app=jiuwenswarm-agent-runtime", 403);
        K8sInventory inventory = new K8sInventory(tokenEnvironment(dir), System::nanoTime);

        // When
        NamespaceInventory result = inventory.listComponentInventory(" wx ");

        // Then
        assertThat(result.namespace()).isEqualTo("wx");
        assertThat(result.k8sError()).isNull();
        assertThat(result.components()).extracting(ComponentInventory::type)
            .containsExactly("gateway", "runtime", "agentserver");
        ComponentInventory gateway = result.components().get(0);
        assertThat(gateway.podsError()).isNull();
        assertThat(gateway.metricsError()).isNull();
        assertThat(gateway.pods()).containsExactly(
            new PodInventoryItem("gw-a", "Running", true, 3, "2026-01-01T00:00:05Z", "120m", "256Mi", "1500m",
                "1.2Gi"),
            new PodInventoryItem("gw-b", "Unknown", false, 0, "2026-01-02T00:00:00Z", null, null, null, null));
        ComponentInventory runtime = result.components().get(1);
        assertThat(runtime.podsError()).isEqualTo("pods list forbidden (403)");
        assertThat(runtime.pods()).isEmpty();
        ComponentInventory agents = result.components().get(2);
        assertThat(agents.pods()).containsExactly(
            new PodInventoryItem("as-0", "Running", false, 0, null, "80m", "3.0Mi", null, null));
        assertThat(authorizations).allMatch("Bearer tok"::equals);
    }

    @Test
    void listComponentInventory_summaryCachedWithinTtl(@TempDir Path dir) throws IOException {
        // Given
        AtomicLong now = new AtomicLong(1_000L);
        K8sInventory inventory = new K8sInventory(tokenEnvironment(dir), now::get);
        String summaryPath = "/api/v1/nodes/node-a/proxy/stats/summary";

        // When: twice within the 20 s TTL, then after it
        inventory.listComponentInventory("wx");
        now.addAndGet(19_000_000_000L);
        inventory.listComponentInventory("wx");
        long cached = requests.stream().filter(summaryPath::equals).count();
        now.addAndGet(2_000_000_000L);
        inventory.listComponentInventory("wx");

        // Then
        assertThat(cached).isEqualTo(1);
        assertThat(requests.stream().filter(summaryPath::equals).count()).isEqualTo(2);
    }

    @Test
    void listComponentInventory_summaryForbidden_reportsMetricsError(@TempDir Path dir) throws IOException {
        // Given
        statusByPath.put("/api/v1/nodes/node-a/proxy/stats/summary", 403);
        K8sInventory inventory = new K8sInventory(tokenEnvironment(dir), System::nanoTime);

        // When
        NamespaceInventory result = inventory.listComponentInventory("wx");

        // Then
        for (ComponentInventory component : result.components()) {
            assertThat(component.metricsError()).isEqualTo("node-a: kubelet summary forbidden (403)");
        }
        assertThat(result.components().get(0).pods().get(0).cpu()).isNull();
        assertThat(result.components().get(0).pods().get(0).cpuLimit()).isEqualTo("1500m");
    }

    @Test
    void listComponentInventory_noCredentials_reportsClientError() {
        // Given: no kubeconfig, no token and not in-cluster
        K8sInventory inventory = new K8sInventory(new MockEnvironment(), System::nanoTime);

        // When
        NamespaceInventory result = inventory.listComponentInventory("  ");

        // Then
        String error = "kubernetes credentials unavailable (no deploy kubeconfig/token and not in-cluster)";
        assertThat(result.namespace()).isEqualTo("default");
        assertThat(result.k8sError()).isEqualTo(error);
        assertThat(result.components()).hasSize(3).allSatisfy(component -> {
            assertThat(component.podsError()).isEqualTo(error);
            assertThat(component.metricsError()).isEqualTo(error);
            assertThat(component.pods()).isEmpty();
        });
    }
}
