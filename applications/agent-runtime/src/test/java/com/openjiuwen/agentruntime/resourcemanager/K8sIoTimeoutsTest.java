/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of agent_runtime tests/resource_manager/test_k8s_io_timeouts.py.
 *
 * <p>IO boundary of {@link RealK8sPodClient}: per-call timeouts plus start/close lifecycle concurrency. Real cluster
 * behaviour cannot be reproduced in a unit test; the Python test injects a fake {@code CoreV1Api}, this port serves
 * a fake Kubernetes REST API from an in-process HTTP server and injects a fabric8 client pointing at it. It asserts
 * the <b>call shape</b>: every API call carries its per-call request timeout, a close race turns into
 * {@link DeployFailed} (never a bare NullPointerException), and concurrent start builds a single client.
 */
class K8sIoTimeoutsTest {

    private static final Pattern POD_PATH = Pattern.compile("/api/v1/namespaces/([^/]+)/pods(?:/([^/?]+))?");

    private FakeApiServer api;

    @BeforeEach
    void setUp() throws IOException {
        api = new FakeApiServer();
    }

    @AfterEach
    void tearDown() {
        api.close();
    }

    private RealK8sPodClient armedClient() {
        RealK8sPodClient client = new RealK8sPodClient(null, "default", new LinkMTLSConfig(LinkMTLSMode.OFF),
                K8s.HEALTH_PROBE_TIMEOUT, name -> null);
        client.useClientFactory(api::newClient);
        client.start();
        return client;
    }

    private static Map<String, Object> podSpec() {
        Map<String, Object> main = new LinkedHashMap<>();
        main.put("name", "agent");
        main.put("image", "agentserver:1.0");
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("main_container", main);
        spec.put("namespace", "default");
        spec.put("ready_timeout", 1);
        spec.put("ready_poll_interval", 0.01);
        return spec;
    }

    @Test
    void allK8sCalls_carryRequestTimeout() {
        // Given
        RealK8sPodClient client = armedClient();
        // When: create/read/list/delete
        PodDeployInfo info = client.deploy(podSpec());
        client.getPod("p1", "default");
        client.listPods("default", "app=x");
        client.delete("p1", "default");
        // Then: each call goes to its own client with the right request timeout
        assertThat(info.podIp()).isEqualTo("10.42.0.5");
        assertThat(api.calls).extracting(call -> call.split(" ")[0])
                .containsExactly("create", "read", "read", "list", "delete");
        assertThat(client.requestTimeoutsMillis()).containsExactly(
                Map.entry("create", K8s.CREATE_TIMEOUT * 1000),
                Map.entry("read", K8s.READ_TIMEOUT * 1000),
                Map.entry("list", K8s.LIST_TIMEOUT * 1000),
                Map.entry("delete", K8s.DELETE_TIMEOUT * 1000));
        assertThat(api.lastListSelector).isEqualTo("app=x");
        assertThat(api.lastDeleteBody).contains("\"gracePeriodSeconds\":0");
    }

    @Test
    void getPod_readFailureOtherThan404_isNotTreatedAsNotFound() {
        // Given: read fails with a server error (Python: a timeout without .status)
        RealK8sPodClient client = armedClient();
        api.readStatus.add(500);
        // When / Then: raised explicitly, never swallowed as NotFound
        assertThatThrownBy(() -> client.getPod("p1", "default")).isInstanceOf(KubernetesClientException.class);
    }

    @Test
    void getPod_notFound_empty() {
        // Given
        RealK8sPodClient client = armedClient();
        api.readStatus.add(404);
        // When
        Optional<PodInfo> found = client.getPod("p1", "default");
        // Then
        assertThat(found).isEmpty();
    }

    @Test
    void delete_serverFailure_mapsToDeployFailed() {
        // Given
        RealK8sPodClient client = armedClient();
        api.deleteStatus.add(500);
        // When / Then
        assertThatThrownBy(() -> client.delete("p1", "default")).isInstanceOf(DeployFailed.class)
                .hasMessageStartingWith("k8s delete pod p1 failed: ");
    }

    @Test
    void delete_notFound_idempotent() {
        // Given
        RealK8sPodClient client = armedClient();
        api.deleteStatus.add(404);
        // When / Then
        assertThat(client.delete("p1", "default")).isEqualTo("p1");
    }

    @Test
    void closedClient_failsFastWithDeployFailed() {
        // Given: start finished, then close() detached the references while calls are in flight
        RealK8sPodClient client = new RealK8sPodClient(null, "default", new LinkMTLSConfig(LinkMTLSMode.OFF),
                K8s.HEALTH_PROBE_TIMEOUT, name -> null);
        client.markLoadedWithoutClients();
        // When / Then
        assertThatThrownBy(() -> client.getPod("p1", "default")).isInstanceOf(DeployFailed.class)
                .hasMessageContaining("k8s client closed");
        assertThatThrownBy(() -> client.listPods("default", "app=x")).isInstanceOf(DeployFailed.class)
                .hasMessageContaining("k8s client closed");
        assertThatThrownBy(() -> client.delete("p1", "default")).isInstanceOf(DeployFailed.class)
                .hasMessageContaining("k8s client closed");
    }

    @Test
    void poolClosedUnderInFlightCall_createAndDelete_mapToDeployFailed() {
        // Given: the clients are still referenced, but the shared connection pool was closed under them
        // (Python: the aiohttp session closed under an in-flight call raises a status-less exception)
        List<KubernetesClient> built = new ArrayList<>();
        RealK8sPodClient client = new RealK8sPodClient(null, "default", new LinkMTLSConfig(LinkMTLSMode.OFF),
                K8s.HEALTH_PROBE_TIMEOUT, name -> null);
        client.useClientFactory(() -> {
            KubernetesClient instance = api.newClient();
            built.add(instance);
            return instance;
        });
        client.start();
        built.get(0).close();
        // When / Then: "except Exception" maps every non-404 failure to DeployFailed
        assertThatThrownBy(() -> client.delete("p1", "default")).isInstanceOf(DeployFailed.class)
                .hasMessageStartingWith("k8s delete pod p1 failed: ");
        assertThatThrownBy(() -> client.deploy(podSpec())).isInstanceOf(DeployFailed.class)
                .hasMessageStartingWith("k8s create pod failed: ");
    }

    @Test
    void concurrentStart_buildsSingleClient_closeReleasesIt() throws InterruptedException {
        // Given
        List<KubernetesClient> built = Collections.synchronizedList(new ArrayList<>());
        RealK8sPodClient client = new RealK8sPodClient(null, "default", new LinkMTLSConfig(LinkMTLSMode.OFF),
                K8s.HEALTH_PROBE_TIMEOUT, name -> null);
        client.useClientFactory(() -> {
            KubernetesClient instance = spy(api.newClient());
            built.add(instance);
            return instance;
        });
        CountDownLatch go = new CountDownLatch(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(3));
        // When: three concurrent cold starts
        for (int i = 0; i < 3; i++) {
            pool.execute(() -> {
                try {
                    go.await();
                    client.start();
                } catch (InterruptedException exc) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        // Then: only one client (double-check under the lock); repeated start is idempotent
        assertThat(built).hasSize(1);
        assertThat(client.isStarted()).isTrue();
        client.start();
        assertThat(built).hasSize(1);

        client.close();
        assertThat(client.isStarted()).isFalse();
        verify(built.get(0), atLeastOnce()).close();
    }

    @Test
    void deploy_nameConflict_renamesAndRetries() {
        // Given: the first create collides
        RealK8sPodClient client = armedClient();
        api.createStatus.add(409);
        // When
        PodDeployInfo info = client.deploy(podSpec());
        // Then: a second create with a fresh name succeeded
        List<String> creates = api.calls.stream().filter(call -> call.startsWith("create")).toList();
        assertThat(creates).hasSize(2);
        assertThat(creates.get(0)).isNotEqualTo(creates.get(1));
        assertThat(info.podId()).matches("agentserver-[a-z0-9]{10}-[a-z0-9]{5}");
    }

    @Test
    void deploy_nameConflictsExhausted_throwsDeployFailed() {
        // Given
        RealK8sPodClient client = armedClient();
        api.createStatus.addAll(List.of(409, 409, 409));
        // When / Then
        assertThatThrownBy(() -> client.deploy(podSpec())).isInstanceOf(DeployFailed.class)
                .hasMessage("k8s create pod failed: name conflicts exhausted");
    }

    @Test
    void deploy_terminalPhase_deletesCreatedPodAndCarriesIdentity() {
        // Given: the created Pod fails
        RealK8sPodClient client = armedClient();
        api.podPhase = "Failed";
        // When / Then
        assertThatThrownBy(() -> client.deploy(podSpec())).isInstanceOfSatisfying(DeployFailed.class, exc -> {
            assertThat(exc.getMessage()).contains("terminal phase Failed");
            assertThat(exc.podId()).startsWith("agentserver-");
            assertThat(exc.namespace()).isEqualTo("default");
            // no failure path may leave a created physical Pod behind
            assertThat(api.calls).contains("delete " + exc.podId());
        });
    }

    @Test
    void deploy_createFailure_wrappedAsDeployFailed() {
        // Given
        RealK8sPodClient client = armedClient();
        api.createStatus.add(500);
        // When / Then
        assertThatThrownBy(() -> client.deploy(podSpec())).isInstanceOf(DeployFailed.class)
                .hasMessageStartingWith("k8s create pod failed: ");
    }

    @Test
    void probePodHealth_timeoutInjected_appliesToHttpProbe() throws IOException {
        // Given: a health endpoint answering after 1.5 s
        HttpServer health = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger hits = new AtomicInteger();
        List<String> paths = Collections.synchronizedList(new ArrayList<>());
        health.createContext("/", exchange -> {
            hits.incrementAndGet();
            paths.add(exchange.getRequestURI().getPath());
            try {
                Thread.sleep(1500);
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        health.setExecutor(new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8)));
        health.start();
        int port = health.getAddress().getPort();
        try {
            RealK8sPodClient slowOk = new RealK8sPodClient(null, "default", new LinkMTLSConfig(LinkMTLSMode.OFF),
                    7.5, name -> null);
            RealK8sPodClient tooShort = new RealK8sPodClient(null, "default", new LinkMTLSConfig(LinkMTLSMode.OFF),
                    0.3, name -> null);
            // When / Then: the constructor timeout reaches the HTTP probe (not a hard-coded literal)
            assertThat(slowOk.probePodHealth("p1", "default", "127.0.0.1", port, "/health")).isTrue();
            assertThat(paths).contains("/health");
            assertThat(tooShort.probePodHealth("p1", "default", "127.0.0.1", port, "/health")).isFalse();
            // the timeout argument of the base contract is ignored by the real client
            assertThat(tooShort.probePodHealth("p1", "default", "127.0.0.1", port, "/health", 30.0)).isFalse();
            assertThat(slowOk.healthProbeTimeout()).isEqualTo(7.5);
        } finally {
            health.stop(0);
            ((ThreadPoolExecutor) health.getExecutor()).shutdownNow();
        }
        // without an injected value the module default applies (fallback contract of the env chain)
        assertThat(new RealK8sPodClient().healthProbeTimeout()).isEqualTo(K8s.HEALTH_PROBE_TIMEOUT);
    }

    /** Minimal fake Kubernetes REST API for Pods (create/read/list/delete). */
    private static final class FakeApiServer implements AutoCloseable {

        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final Deque<Integer> createStatus = new ConcurrentLinkedDeque<>();
        final Deque<Integer> readStatus = new ConcurrentLinkedDeque<>();
        final Deque<Integer> deleteStatus = new ConcurrentLinkedDeque<>();
        volatile String podPhase = "Running";
        volatile String lastListSelector;
        volatile String lastDeleteBody;
        private final HttpServer server;
        private final ThreadPoolExecutor executor;
        private final List<KubernetesClient> clients = Collections.synchronizedList(new ArrayList<>());

        FakeApiServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64));
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
        }

        KubernetesClient newClient() {
            Config config = new ConfigBuilder(Config.empty())
                    .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .build();
            KubernetesClient client = new KubernetesClientBuilder().withConfig(config).build();
            clients.add(client);
            return client;
        }

        private void handle(HttpExchange exchange) throws IOException {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher matcher = POD_PATH.matcher(exchange.getRequestURI().getPath());
            if (!matcher.matches()) {
                respond(exchange, 404, status(404, "NotFound"));
                return;
            }
            String namespace = matcher.group(1);
            String name = matcher.group(2);
            String method = exchange.getRequestMethod();
            if ("POST".equals(method)) {
                Matcher nameMatcher = Pattern.compile("\"name\":\"([^\"]+)\"").matcher(body);
                String created = nameMatcher.find() ? nameMatcher.group(1) : "?";
                calls.add("create " + created);
                int code = Optional.ofNullable(createStatus.poll()).orElse(201);
                respond(exchange, code, code == 201 ? body : status(code, "AlreadyExists"));
            } else if ("GET".equals(method) && name != null) {
                calls.add("read " + name);
                int code = Optional.ofNullable(readStatus.poll()).orElse(200);
                respond(exchange, code, code == 200 ? pod(name, namespace) : status(code, "Failure"));
            } else if ("GET".equals(method)) {
                calls.add("list");
                lastListSelector = exchange.getRequestURI().getQuery() == null ? ""
                        : java.net.URLDecoder.decode(exchange.getRequestURI().getQuery(), StandardCharsets.UTF_8)
                                .replaceFirst("^.*labelSelector=([^&]*).*$", "$1");
                respond(exchange, 200, "{\"apiVersion\":\"v1\",\"kind\":\"PodList\",\"metadata\":{},\"items\":[]}");
            } else if ("DELETE".equals(method)) {
                calls.add("delete " + name);
                lastDeleteBody = body;
                int code = Optional.ofNullable(deleteStatus.poll()).orElse(200);
                respond(exchange, code, code == 200 ? pod(name, namespace) : status(code, "Failure"));
            } else {
                respond(exchange, 405, status(405, "MethodNotAllowed"));
            }
        }

        private String pod(String name, String namespace) {
            return "{\"apiVersion\":\"v1\",\"kind\":\"Pod\",\"metadata\":{\"name\":\"" + name
                    + "\",\"namespace\":\"" + namespace + "\"},\"status\":{\"phase\":\"" + podPhase
                    + "\",\"podIP\":\"10.42.0.5\",\"conditions\":[{\"type\":\"Ready\",\"status\":\""
                    + ("Running".equals(podPhase) ? "True" : "False") + "\"}]}}";
        }

        private static String status(int code, String reason) {
            return "{\"apiVersion\":\"v1\",\"kind\":\"Status\",\"status\":\"Failure\",\"code\":" + code
                    + ",\"reason\":\"" + reason + "\",\"message\":\"fake " + code + "\"}";
        }

        private static void respond(HttpExchange exchange, int code, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            synchronized (clients) {
                clients.forEach(KubernetesClient::close);
            }
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
