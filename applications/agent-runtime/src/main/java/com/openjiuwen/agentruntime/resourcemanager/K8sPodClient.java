/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.agentruntime.EnvProxySelector;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Port of agent_runtime/resource_manager/k8s.py {@code K8sPodClient}.
 *
 * <p>K8s Pod operation contract shared by the real, fake and subprocess implementations. All methods are
 * blocking (the Python coroutines map to plain calls).
 *
 * @since 2026-12-18
 */
public abstract class K8sPodClient {

    private static final Logger LOG = LoggerFactory.getLogger(K8sPodClient.class);

    private static final AtomicInteger PROBE_THREAD_IDS = new AtomicInteger();

    private static final ThreadFactory PROBE_THREADS = runnable -> {
        Thread thread = new Thread(runnable, "rm-health-probe-" + PROBE_THREAD_IDS.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    };

    /** Bounded executor of the plain health-probe HTTP client (Python created a short-lived httpx client). */
    private static final ThreadPoolExecutor PROBE_EXECUTOR = new ThreadPoolExecutor(2, 16, 60, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1024), PROBE_THREADS, new ThreadPoolExecutor.CallerRunsPolicy());

    /**
     * Plain HTTP client of {@link #probeHealth}. Python creates {@code httpx.AsyncClient(timeout=...)} with the
     * default {@code trust_env=True}, so the probe honours {@code HTTP_PROXY}/{@code HTTPS_PROXY}/{@code ALL_PROXY}
     * and {@code NO_PROXY}; {@link EnvProxySelector} applies the same rules.
     */
    private static final HttpClient PLAIN_PROBE_CLIENT = plainProbeClient(EnvProxySelector.fromSystemEnv());

    /** Namespace used when a pod_spec carries none. */
    protected String defaultNamespace = "default";

    /**
     * Namespace used when a pod_spec carries none (Python attribute {@code default_namespace}).
     *
     * @return namespace
     */
    public String defaultNamespace() {
        return defaultNamespace;
    }

    /**
     * Opens the client (no-op by default; idempotent).
     */
    public void start() {
        // Python base implementation is "...": nothing to open
    }

    /**
     * Closes the client (no-op by default).
     */
    public void close() {
        // Python base implementation is "...": nothing to close
    }

    /**
     * create Pod + wait Running/Ready; returns the physical information.
     *
     * @param podSpec pod spec ({@code Template.deploy_subset()})
     * @return physical deploy information
     * @throws com.openjiuwen.agentruntime.DeployFailed on any failure
     */
    public abstract PodDeployInfo deploy(Map<String, Object> podSpec);

    /**
     * Deletes the Pod (idempotent, NotFound is safe).
     *
     * @param podId Pod name
     * @param namespace namespace
     * @return the pod_id
     */
    public abstract String delete(String podId, String namespace);

    /**
     * Reads one Pod.
     *
     * @param podId Pod name
     * @param namespace namespace
     * @return the Pod view, empty when it does not exist
     */
    public abstract Optional<PodInfo> getPod(String podId, String namespace);

    /**
     * Lists Pods of a namespace by label selector.
     *
     * @param namespace namespace
     * @param labelSelector equality label selector
     * @return Pod views
     */
    public abstract List<PodInfo> listPods(String namespace, String labelSelector);

    /**
     * Scenario N: probes the AgentServer health endpoint {@code GET http://{pod_ip}:{sse_port}{health_path}}.
     *
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path ({@code /health} when empty)
     * @param timeout single HTTP timeout in seconds
     * @return true on HTTP 200
     */
    public boolean probeHealth(String podIp, int ssePort, String healthPath, double timeout) {
        return probeHealthWith(PLAIN_PROBE_CLIENT, podIp, ssePort, healthPath, timeout);
    }

    /**
     * Builds the plain probe client on a proxy selector (Python {@code httpx.AsyncClient(trust_env=True)}).
     *
     * @param proxies environment proxy selector
     * @return the client
     */
    static HttpClient plainProbeClient(EnvProxySelector proxies) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(proxies)
                .executor(PROBE_EXECUTOR);
        proxies.authenticator().ifPresent(builder::authenticator);
        return builder.build();
    }

    /**
     * {@link #probeHealth(String, int, String, double)} on an explicit client (tests inject a proxy selector).
     *
     * @param client HTTP client
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path ({@code /health} when empty)
     * @param timeout single HTTP timeout in seconds
     * @return true on HTTP 200
     */
    static boolean probeHealthWith(HttpClient client, String podIp, int ssePort, String healthPath, double timeout) {
        try {
            String path = healthPath == null || healthPath.isEmpty() ? "/health" : healthPath;
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + podIp + ":" + ssePort + path))
                    .timeout(seconds(timeout))
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) {
                LOG.debug("health probe non-200: ip={} port={} path={} status={}",
                        podIp, ssePort, healthPath, response.statusCode());
            }
            return response.statusCode() == 200;
        } catch (InterruptedException exc) {
            // cooperative cancellation: keep the interrupt for the caller, the probe counts as failed
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException exc) {
            // mirrors Python "except Exception": a failed probe means unhealthy; DEBUG adds the detail (the
            // sweeper logs a WARNING at the same cadence)
            LOG.debug("health probe error: ip={} port={} path={} error={}: {}",
                    podIp, ssePort, healthPath, exc.getClass().getSimpleName(), exc.getMessage());
            return false;
        }
    }

    /**
     * {@link #probeHealth(String, int, String, double)} with the default timeout.
     *
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path
     * @return true on HTTP 200
     */
    public boolean probeHealth(String podIp, int ssePort, String healthPath) {
        return probeHealth(podIp, ssePort, healthPath, K8s.HEALTH_PROBE_TIMEOUT);
    }

    /**
     * {@link #probeHealth(String, int, String, double)} with {@code /health} and the default timeout.
     *
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @return true on HTTP 200
     */
    public boolean probeHealth(String podIp, int ssePort) {
        return probeHealth(podIp, ssePort, "/health", K8s.HEALTH_PROBE_TIMEOUT);
    }

    /**
     * Probe carrying the Pod identity; implementations without identity-aware probing fall back to the plain
     * {@code probe_health} contract.
     *
     * @param podId Pod name
     * @param namespace namespace
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path
     * @param timeout single HTTP timeout in seconds
     * @return true when healthy
     */
    public boolean probePodHealth(String podId, String namespace, String podIp, int ssePort, String healthPath,
            double timeout) {
        return probeHealth(podIp, ssePort, healthPath, timeout);
    }

    /**
     * {@link #probePodHealth(String, String, String, int, String, double)} with the default timeout.
     *
     * @param podId Pod name
     * @param namespace namespace
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path
     * @return true when healthy
     */
    public boolean probePodHealth(String podId, String namespace, String podIp, int ssePort, String healthPath) {
        return probePodHealth(podId, namespace, podIp, ssePort, healthPath, K8s.HEALTH_PROBE_TIMEOUT);
    }

    /**
     * Converts a Python float second value to a positive {@link Duration}.
     *
     * @param secondsValue seconds
     * @return duration (at least 1 ms)
     */
    protected static Duration seconds(double secondsValue) {
        return Duration.ofMillis(Math.max(1L, Math.round(secondsValue * 1000d)));
    }
}
