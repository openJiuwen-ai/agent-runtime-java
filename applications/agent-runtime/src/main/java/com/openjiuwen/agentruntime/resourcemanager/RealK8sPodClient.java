/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.Mounts;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.security.LinkMaterialSync;
import com.openjiuwen.runtime.foundation.security.PinnedAsyncTransport;

import io.fabric8.kubernetes.api.model.Capabilities;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.EmptyDirVolumeSource;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ExecAction;
import io.fabric8.kubernetes.api.model.HTTPGetAction;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.PodSecurityContext;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Probe;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.SeccompProfile;
import io.fabric8.kubernetes.api.model.SecretVolumeSource;
import io.fabric8.kubernetes.api.model.SecurityContext;
import io.fabric8.kubernetes.api.model.StatusDetails;
import io.fabric8.kubernetes.api.model.TCPSocketAction;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import io.fabric8.kubernetes.client.dsl.internal.OperationSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Port of agent_runtime/resource_manager/k8s.py {@code RealK8sPodClient}.
 *
 * <p>Real-cluster implementation (server mode). The pod_spec fields are {@code Template.deploy_subset()}.
 * Python uses the official {@code kubernetes_asyncio} client; this port uses the fabric8 client with the same
 * calls (create / read / list / delete namespaced Pod), the same per-call request timeouts and no client-side
 * retries. deploy = create + wait Running/Ready + has a podIP; a 409 name conflict renames and retries; image pull
 * failures / NotReady timeouts → {@link DeployFailed}.
 *
 * @since 2026-12-18
 */
public class RealK8sPodClient extends K8sPodClient {

    private static final Logger LOG = LoggerFactory.getLogger(RealK8sPodClient.class);

    private static final String SA_DIR = "/var/run/secrets/kubernetes.io/serviceaccount";

    private static final String SA_TOKEN_FILE = SA_DIR + "/token";

    private static final String SA_CA_FILE = SA_DIR + "/ca.crt";

    private static final String LINK_VOLUME_NAME = "jiuwenswarm-link-mtls";

    private static final Set<String> TRUE_WORDS = Set.of("on", "true", "1", "yes");

    /** Plain probe client without proxies (Python {@code trust_env=False}). */
    private static final HttpClient NO_PROXY_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final String kubeconfig;
    private final LinkMTLSConfig linkMtls;
    private final double healthProbeTimeout;
    private final Function<String, String> env;
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    /**
     * Builds the base client (Python: {@code load_incluster_config()}/{@code load_kube_config()} +
     * {@code client.ApiClient()}); tests replace it, like the Python tests stub {@code kubernetes_asyncio}.
     */
    private volatile ClientFactory clientFactory =
            () -> new KubernetesClientBuilder().withConfig(loadConfig()).build();

    /** Base client (owns the connection pool); per-call clients share it. */
    private volatile KubernetesClient apiClient;
    private volatile Clients core;
    private volatile boolean loaded;

    /**
     * Creates the client with every default ({@code LinkMTLSConfig.fromEnv()}).
     */
    public RealK8sPodClient() {
        this(null, "default", null, K8s.HEALTH_PROBE_TIMEOUT);
    }

    /**
     * Creates the client.
     *
     * @param kubeconfig kubeconfig path used outside the cluster, {@code null} = default lookup
     * @param defaultNamespace namespace used when a pod_spec carries none
     * @param linkMtlsConfig link mTLS configuration, {@code null} = {@code LinkMTLSConfig.fromEnv()}
     * @param healthProbeTimeout single health-probe HTTP timeout (seconds)
     */
    public RealK8sPodClient(String kubeconfig, String defaultNamespace, LinkMTLSConfig linkMtlsConfig,
            double healthProbeTimeout) {
        this(kubeconfig, defaultNamespace, linkMtlsConfig, healthProbeTimeout, System::getenv);
    }

    /**
     * Creates the client with an explicit environment lookup (tests).
     *
     * @param kubeconfig kubeconfig path used outside the cluster, {@code null} = default lookup
     * @param defaultNamespace namespace used when a pod_spec carries none
     * @param linkMtlsConfig link mTLS configuration, {@code null} = {@code LinkMTLSConfig.fromEnv()}
     * @param healthProbeTimeout single health-probe HTTP timeout (seconds)
     * @param env environment lookup ({@code os.getenv})
     */
    public RealK8sPodClient(String kubeconfig, String defaultNamespace, LinkMTLSConfig linkMtlsConfig,
            double healthProbeTimeout, Function<String, String> env) {
        this.kubeconfig = kubeconfig;
        this.defaultNamespace = defaultNamespace;
        this.linkMtls = linkMtlsConfig != null ? linkMtlsConfig : LinkMTLSConfig.fromEnv();
        this.healthProbeTimeout = healthProbeTimeout;
        this.env = env;
    }

    /**
     * Link mTLS configuration in use.
     *
     * @return configuration
     */
    public LinkMTLSConfig linkMtls() {
        return linkMtls;
    }

    /**
     * Single health-probe HTTP timeout in seconds (constructor-injected, env
     * {@code AGENT_RUNTIME_HEALTH_PROBE_TIMEOUT}).
     *
     * @return timeout
     */
    public double healthProbeTimeout() {
        return healthProbeTimeout;
    }

    /**
     * Replaces the base-client factory used by {@link #start()} (tests; Python tests stub the SDK module).
     *
     * @param factory factory
     */
    void useClientFactory(ClientFactory factory) {
        this.clientFactory = factory;
    }

    /**
     * Whether {@link #start()} has built the clients (Python {@code _core is not None and _loaded}).
     *
     * @return true when started
     */
    boolean isStarted() {
        return core != null && loaded;
    }

    /**
     * Simulates "start() finished, then close() detached the references" for in-flight calls (Python tests set
     * {@code _loaded = True} with {@code _core = None}).
     */
    void markLoadedWithoutClients() {
        lifecycleLock.lock();
        try {
            core = null;
            apiClient = null;
            loaded = true;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Per-call request timeouts in milliseconds of the started clients, keyed {@code create/read/list/delete}.
     *
     * @return timeouts, empty when not started
     */
    Map<String, Integer> requestTimeoutsMillis() {
        Clients clients = core;
        Map<String, Integer> out = new LinkedHashMap<>();
        if (clients != null) {
            out.put("create", effectiveRequestTimeout(clients.create()));
            out.put("read", effectiveRequestTimeout(clients.read()));
            out.put("list", effectiveRequestTimeout(clients.list()));
            out.put("delete", effectiveRequestTimeout(clients.delete()));
        }
        return out;
    }

    /**
     * Request timeout the pod operations of {@code client} actually use. A client derived with
     * {@code newClient(RequestConfig)} keeps the base {@code Config}; the per-call request config lives in the
     * operation context, so it is read from there.
     */
    private static int effectiveRequestTimeout(KubernetesClient client) {
        return ((OperationSupport) client.pods()).getRequestConfig().getRequestTimeout();
    }

    @Override
    public void start() {
        // Concurrent first deploys (several requests cold-starting together): double-check under the lock so only
        // one ApiClient is built - without the lock each path builds one and one of them leaks (connections/fds).
        lifecycleLock.lock();
        try {
            if (core != null) {
                return;
            }
            try {
                KubernetesClient client = clientFactory.create();
                apiClient = client;
                core = new Clients(
                        perCall(client, K8s.CREATE_TIMEOUT),
                        perCall(client, K8s.READ_TIMEOUT),
                        perCall(client, K8s.LIST_TIMEOUT),
                        perCall(client, K8s.DELETE_TIMEOUT));
                loaded = true;
            } catch (IOException | RuntimeException exc) {
                // mirrors Python "except Exception": any config/client init failure becomes DeployFailed
                throw new DeployFailed("cannot init kubernetes client: " + K8s.excText(exc), null, exc);
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Python: {@code load_incluster_config()} first, then {@code load_kube_config(config_file=kubeconfig)} when
     * the in-cluster config is not available.
     */
    private Config loadConfig() throws IOException {
        String host = env.apply("KUBERNETES_SERVICE_HOST");
        String port = env.apply("KUBERNETES_SERVICE_PORT");
        boolean inCluster = host != null && !host.isEmpty() && port != null && !port.isEmpty()
                && Files.isRegularFile(Path.of(SA_TOKEN_FILE)) && Files.isRegularFile(Path.of(SA_CA_FILE));
        if (inCluster) {
            Config config = Config.empty();
            String hostPart = host.contains(":") ? "[" + host + "]" : host;
            config.setMasterUrl("https://" + hostPart + ":" + port);
            config.setCaCertFile(SA_CA_FILE);
            // the in-cluster loader re-reads the projected (rotating) token
            config.setOauthTokenProvider(() -> readToken());
            return config;
        }
        if (kubeconfig != null && !kubeconfig.isEmpty()) {
            return Config.fromKubeconfig(new File(kubeconfig));
        }
        return Config.autoConfigure(null);
    }

    private static String readToken() {
        try {
            return Files.readString(Path.of(SA_TOKEN_FILE), StandardCharsets.UTF_8).strip();
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
    }

    /** A client sharing the base connection pool with a per-call request timeout and no retries. */
    private static KubernetesClient perCall(KubernetesClient base, int timeoutSeconds) {
        RequestConfig requestConfig = new RequestConfigBuilder(base.getConfiguration().getRequestConfig())
                .withRequestTimeout(timeoutSeconds * 1000)
                .withRequestRetryBackoffLimit(0)
                .build();
        return base.newClient(requestConfig).adapt(KubernetesClient.class);
    }

    @Override
    public void close() {
        // Only detach the references under the lock (snapshot + clear + reset loaded); the network shutdown runs
        // outside - holding the lock while closing would starve a concurrent start(). In-flight calls keep their
        // old references; when the pool is closed under them the snapshot null checks / exception paths turn the
        // failure into DeployFailed.
        KubernetesClient snapshot;
        lifecycleLock.lock();
        try {
            snapshot = apiClient;
            core = null;
            apiClient = null;
            loaded = false;
        } finally {
            lifecycleLock.unlock();
        }
        if (snapshot != null) {
            snapshot.close();
        }
    }

    // ------------------------------------------------------------------ deploy

    /**
     * create + wait Ready. Contract: <b>no failure/cancel path may leave a created physical Pod behind</b>.
     *
     * <p>After a successful create, a {@code waitReady} timeout / terminal phase / interruption first deletes the
     * Pod best-effort and then rethrows (a {@link DeployFailed} carries pod_id/namespace for the upper fallback).
     * Without the delete that Pod is not in Redis {@code pods:all} (never REGISTERed); watch/reconcile only
     * reconcile Redis → K8s one way, so the orphan would never be claimed and would accumulate without bound.
     *
     * @param podSpec pod spec
     * @return physical deploy information
     */
    @Override
    public PodDeployInfo deploy(Map<String, Object> podSpec) {
        start();
        Clients clients = core;
        if (clients == null) {
            // still null after start() = shutdown race with close()
            throw new DeployFailed("k8s client closed");
        }
        String namespace = PyCompat.truthy(podSpec.get("namespace")) ? PyCompat.str(podSpec.get("namespace"))
                : defaultNamespace;
        int timeout = K8s.intOr(podSpec.get("ready_timeout"), K8s.DEFAULT_READY_TIMEOUT);
        double poll = K8s.floatOr(podSpec.get("ready_poll_interval"), K8s.DEFAULT_READY_POLL_INTERVAL);
        String podName = PyCompat.truthy(podSpec.get("pod_name")) ? PyCompat.str(podSpec.get("pod_name"))
                : "agentserver";

        for (int attempt = 0; attempt < 3; attempt++) {
            // 409 name conflict -> rename and retry (at most 3 times)
            String podId = podName + "-" + K8s.randomSuffix(10) + "-" + K8s.randomSuffix(5);
            Pod body = buildPodBodyInternal(podId, podSpec);
            Object main = podSpec.get("main_container");
            LOG.info("k8s create pod: name={} namespace={} image={}", podId, namespace,
                    main instanceof Map<?, ?> map ? map.get("image") : null);
            try {
                clients.create().pods().inNamespace(namespace).resource(body).create();
            } catch (KubernetesClientException exc) {
                if (exc.getCode() == 409) {
                    LOG.warn("k8s pod name conflict, retrying: name={}", podId);
                    continue;
                }
                throw new DeployFailed("k8s create pod failed: " + K8s.excText(exc), null, exc);
            } catch (RuntimeException exc) {
                // mirrors Python "except Exception": any other create failure (e.g. the pool closed under an
                // in-flight call) becomes DeployFailed as well
                throw new DeployFailed("k8s create pod failed: " + K8s.excText(exc), null, exc);
            }
            try {
                return waitReady(podId, namespace, timeout, poll);
            } catch (DeployFailed exc) {
                exc.setPodId(podId);
                exc.setNamespace(namespace);
                cleanupOrphan(podId, namespace);
                throw exc;
            } catch (RuntimeException | Error exc) {
                // physical cleanup red line covers every failure path (Python "except BaseException")
                cleanupOrphan(podId, namespace);
                throw exc;
            }
        }
        throw new DeployFailed("k8s create pod failed: name conflicts exhausted");
    }

    /** Best-effort delete of a created Pod after a failed deploy; never masks the original exception. */
    private void cleanupOrphan(String podId, String namespace) {
        // run the delete even when the deploy thread was interrupted, then restore the interrupt flag
        boolean interrupted = Thread.interrupted();
        try {
            delete(podId, namespace);
        } catch (RuntimeException exc) {
            // mirrors Python "except Exception": a cleanup failure must not mask the original exception
            LOG.warn("orphan pod cleanup after failed deploy failed: name={} namespace={}", podId, namespace, exc);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ------------------------------------------------------------------ container rendering (main/sidecar)

    /**
     * Sidecar security context (reduced port of the old SDK {@code _build_security_context}):
     * privileged/caps/seccomp/run_as_*; apparmor goes into a Pod annotation (collected by the caller).
     *
     * @param secctx canonical security context
     * @return security context, empty when every field is unset
     */
    static Optional<SecurityContext> buildSecurityContext(Map<String, Object> secctx) {
        Capabilities capabilities = null;
        if (PyCompat.truthy(secctx.get("capabilities_add")) || PyCompat.truthy(secctx.get("capabilities_drop"))) {
            capabilities = new Capabilities();
            capabilities.setAdd(stringList(secctx.get("capabilities_add")));
            capabilities.setDrop(stringList(secctx.get("capabilities_drop")));
        }
        Boolean privileged = PyCompat.truthy(secctx.get("privileged")) ? Boolean.TRUE : null;
        SeccompProfile seccomp = null;
        if (PyCompat.truthy(secctx.get("seccomp_unconfined"))) {
            seccomp = new SeccompProfile();
            seccomp.setType("Unconfined");
        }
        Long runAsUser = optionalLong(secctx.get("run_as_user"));
        Long runAsGroup = optionalLong(secctx.get("run_as_group"));
        if (privileged == null && capabilities == null && seccomp == null && runAsUser == null
                && runAsGroup == null) {
            return Optional.empty();
        }
        SecurityContext context = new SecurityContext();
        context.setPrivileged(privileged);
        context.setCapabilities(capabilities);
        context.setSeccompProfile(seccomp);
        context.setRunAsUser(runAsUser);
        context.setRunAsGroup(runAsGroup);
        return Optional.of(context);
    }

    /**
     * One canonical container (see containers.py) → (Container, volumes, Pod annotations).
     *
     * <p>Unified main/sidecar renderer; the role difference collapses into two places: named ports (sse/http) vs
     * unnamed declarative ones, and a probe that is always httpGet on the sse port without timeout vs an
     * optional tcp/http/exec probe with timeout. securityContext/command/args/mount families/env/envFrom/resources
     * render identically for main and sidecars (apparmor goes into a Pod annotation, independent of the role;
     * an all-default security_context yields none = image default). The shared registries reuse one Pod volume
     * per source across containers (prevents a kubelet deadlock when mounting a second volume of the same
     * source).
     *
     * <p>{@code restartPolicy}: the per-container restartPolicy is only supported for init containers and its only
     * legal value is {@code Always} - only callers assembling the init form pass it, any other value raises
     * {@link DeployFailed}; regular containers never carry the field (they follow the Pod-level restartPolicy).
     */
    private RenderedContainer buildContainer(Map<String, Object> cont, String role, int idx, String restartPolicy,
            K8s.SharedVolumes shared) {
        boolean isMain = Containers.MAIN_ROLE.equals(role);
        String name = PyCompat.str(cont.get("name"));
        Map<String, List<Map<String, Object>>> mountLists = new LinkedHashMap<>();
        mountLists.put("hp", Mounts.normalizeMounts(cont.get("host_path_mounts"), "host_path_mounts"));
        mountLists.put("cm", Mounts.normalizeMounts(cont.get("configmap_mounts"), "configmap_mounts"));
        mountLists.put("sec", Mounts.normalizeMounts(cont.get("secret_mounts"), "secret_mounts"));
        mountLists.put("pvc", Mounts.normalizeMounts(cont.get("pvc_mounts"), "pvc_mounts"));
        mountLists.put("nfs", Mounts.normalizeMounts(cont.get("nfs_mounts"), "nfs_mounts"));
        mountLists.put("ed", Mounts.normalizeMounts(cont.get("empty_dir_mounts"), "empty_dir_mounts"));
        mountLists.put("csi", Mounts.normalizeMounts(cont.get("csi_mounts"), "csi_mounts"));
        K8s.RenderedMounts rendered = K8s.renderVolumeMounts(name, idx, mountLists, shared);

        ResourceRequirements resources = buildResources(dict(cont.get("resources"))).orElse(null);
        List<ContainerPort> ports = buildPorts(cont, isMain);
        Probe probe = buildProbe(cont, isMain);

        List<EnvVar> envVars = new ArrayList<>();
        for (Map.Entry<String, Object> entry : dict(cont.get("env")).entrySet()) {
            envVars.add(new EnvVar(PyCompat.str(entry.getKey()), PyCompat.str(entry.getValue()), null));
        }

        Container container = new Container();
        container.setName(name);
        container.setImage(PyCompat.truthy(cont.get("image")) ? PyCompat.str(cont.get("image")) : "");
        container.setImagePullPolicy(PyCompat.truthy(cont.get("image_pull_policy"))
                ? PyCompat.str(cont.get("image_pull_policy")) : "IfNotPresent");
        container.setPorts(ports);
        container.setEnv(envVars);
        container.setEnvFrom(K8s.renderEnvFrom(cont.get("env_from")));
        container.setVolumeMounts(rendered.mounts());
        container.setResources(resources);
        container.setReadinessProbe(probe);
        // start command/args override (same for main/sidecar; default = image ENTRYPOINT/CMD)
        if (PyCompat.truthy(cont.get("command"))) {
            container.setCommand(stringList(cont.get("command")));
        }
        if (PyCompat.truthy(cont.get("args"))) {
            container.setArgs(stringList(cont.get("args")));
        }
        if (restartPolicy != null && !restartPolicy.isEmpty()) {
            // only the init-form assembly passes it (container template restartPolicy dropdown); regular
            // containers do not render the field. K8s only accepts Always for initContainers; any other value is
            // rejected here as a backstop (the contract layer already rejects it, this guards bypasses).
            if (!"Always".equals(restartPolicy)) {
                throw new DeployFailed("container " + PyCompat.repr(cont.get("name"))
                        + " restart_policy must be 'Always' for initContainers, got " + PyCompat.repr(restartPolicy));
            }
            container.setRestartPolicy(restartPolicy);
        }
        Map<String, Object> secctx = dict(cont.get("security_context"));
        // securityContext renders identically for main/sidecar (decision B: the main container's privilege
        // surface is open; all-default -> none, image default)
        container.setSecurityContext(buildSecurityContext(secctx).orElse(null));
        // apparmor unconfined can only be expressed as a Pod annotation (same as the old SDK)
        Map<String, String> annotations = new LinkedHashMap<>();
        if (PyCompat.truthy(secctx.get("apparmor_unconfined"))) {
            annotations.put("container.apparmor.security.beta.kubernetes.io/" + name, "unconfined");
        }
        return new RenderedContainer(container, new ArrayList<>(rendered.volumes()), annotations);
    }

    private static Optional<ResourceRequirements> buildResources(Map<String, Object> res) {
        boolean any = false;
        for (String field : List.of("cpu_request", "memory_request", "cpu_limit", "memory_limit")) {
            any = any || PyCompat.truthy(res.get(field));
        }
        if (!any) {
            return Optional.empty();
        }
        Map<String, Quantity> requests = new LinkedHashMap<>();
        putQuantity(requests, "cpu", res.get("cpu_request"));
        putQuantity(requests, "memory", res.get("memory_request"));
        Map<String, Quantity> limits = new LinkedHashMap<>();
        putQuantity(limits, "cpu", res.get("cpu_limit"));
        putQuantity(limits, "memory", res.get("memory_limit"));
        ResourceRequirements resources = new ResourceRequirements();
        resources.setRequests(requests);
        resources.setLimits(limits);
        return Optional.of(resources);
    }

    private static void putQuantity(Map<String, Quantity> target, String key, Object value) {
        if (PyCompat.truthy(value)) {
            target.put(key, new Quantity(PyCompat.str(value)));
        }
    }

    private static List<ContainerPort> buildPorts(Map<String, Object> cont, boolean isMain) {
        List<ContainerPort> ports = new ArrayList<>();
        List<Object> declared = PyCompat.truthy(cont.get("ports")) ? PyCompat.asList(cont.get("ports")) : List.of();
        if (isMain) {
            int ssePort = Containers.mainSsePort(cont);
            ports.add(port("sse", ssePort));
            for (Object raw : declared) {
                Map<String, Object> p = dict(raw);
                Object containerPort = p.get("container_port");
                if ("http".equals(p.get("name")) && !PyCompat.numericEquals(containerPort, ssePort)) {
                    ports.add(port("http", K8s.pyInt(containerPort)));
                }
            }
        } else if (!declared.isEmpty()) {
            // declarative-only unnamed port (removes the port-name collision bug class): a sidecar is reached only
            // through 127.0.0.1 inside the Pod, never through a Service; the gateway still connects to the Pod IP
            // sse port
            ports.add(port(null, K8s.pyInt(dict(declared.get(0)).get("container_port"))));
        }
        return ports;
    }

    private static ContainerPort port(String name, int containerPort) {
        ContainerPort port = new ContainerPort();
        port.setName(name);
        port.setContainerPort(containerPort);
        return port;
    }

    private static Probe buildProbe(Map<String, Object> cont, boolean isMain) {
        Map<String, Object> probeSpec = dict(cont.get("readiness_probe"));
        Probe probe = null;
        if (isMain) {
            // AgentServer fixed convention: the SSE port serves the health endpoint (default /health, the template
            // may override it - the real AgentServer HTTP entry is /api/v1/health); no timeout
            probe = new Probe();
            probe.setHttpGet(httpGet(probeSpec.get("path"), Containers.mainSsePort(cont)));
            probe.setInitialDelaySeconds(K8s.intOr(probeSpec.get("initial_delay"), 5));
            probe.setPeriodSeconds(K8s.intOr(probeSpec.get("period"), 5));
        } else if ("exec".equals(probeSpec.get("probe_type"))) {
            // exec probe (socket/file readiness of resident init containers such as spire-helper): no port
            // needed; no probe when the command is empty (the contract requires it, defensive)
            List<String> command = stringList(probeSpec.get("command"));
            if (!command.isEmpty()) {
                probe = new Probe();
                ExecAction exec = new ExecAction();
                exec.setCommand(command);
                probe.setExec(exec);
                probe.setInitialDelaySeconds(K8s.intOr(probeSpec.get("initial_delay"), 5));
                probe.setPeriodSeconds(K8s.intOr(probeSpec.get("period"), 10));
                probe.setTimeoutSeconds(K8s.intOr(probeSpec.get("timeout"), 3));
            }
        } else if (PyCompat.truthy(probeSpec.get("probe_type"))) {
            int initialDelay = K8s.intOr(probeSpec.get("initial_delay"), 5);
            int period = K8s.intOr(probeSpec.get("period"), 10);
            int timeout = K8s.intOr(probeSpec.get("timeout"), 3);
            Integer port = PyCompat.truthy(cont.get("ports"))
                    ? Integer.valueOf(K8s.pyInt(dict(PyCompat.asList(cont.get("ports")).get(0)).get("container_port")))
                    : null;
            if (port != null) {
                probe = new Probe();
                if ("tcp".equals(probeSpec.get("probe_type"))) {
                    TCPSocketAction tcp = new TCPSocketAction();
                    tcp.setPort(new IntOrString(port));
                    probe.setTcpSocket(tcp);
                } else {
                    probe.setHttpGet(httpGet(probeSpec.get("path"), port));
                }
                probe.setInitialDelaySeconds(initialDelay);
                probe.setPeriodSeconds(period);
                probe.setTimeoutSeconds(timeout);
            }
        }
        return probe;
    }

    private static HTTPGetAction httpGet(Object path, int port) {
        HTTPGetAction action = new HTTPGetAction();
        action.setPath(PyCompat.truthy(path) ? PyCompat.str(path) : "/health");
        action.setPort(new IntOrString(port));
        return action;
    }

    /**
     * Renders a Pod without making Kubernetes API calls.
     *
     * @param podId Pod name
     * @param spec pod spec
     * @return Pod body
     */
    public Pod buildPodBody(String podId, Map<String, Object> spec) {
        return buildPodBodyInternal(podId, spec);
    }

    private Pod buildPodBodyInternal(String podId, Map<String, Object> rawSpec) {
        // user-defined labels first; system keys written afterwards always win (the contract already forbids the
        // reserved keys, this is a second guard)
        Map<String, String> labels = K8s.userLabels(rawSpec.get("pod_labels"));
        labels.put(Models.POD_LABEL_KEY, Models.POD_LABEL_VALUE);
        labels.put("app", podId);
        // the pod_spec may come from the Redis pod_spec_json cache (written by an old version / edited by hand):
        // normalize fills the default keys; the shape probe (no main_container = old flat cache) fails fast so no
        // Pod with an empty image is rendered
        Map<String, Object> spec = Containers.normalizePodSpec(rawSpec);
        Object mainRaw = spec.get("main_container");
        if (!(mainRaw instanceof Map)) {
            throw new DeployFailed("pod spec has no main_container (legacy flat-form cache "
                    + "written before the unified container canonical? re-push "
                    + "config_sync/config_refresh first)");
        }
        Map<String, Object> main = PyCompat.asDict(mainRaw);
        List<Map<String, Object>> sidecars = dictList(spec.get("sidecars"));
        List<Map<String, Object>> initSidecars = dictList(spec.get("init_sidecars"));
        // container name/port conflicts fail fast (prevents a Pod where the agent reaches the wrong process through
        // 127.0.0.1); init sidecars share the Pod network namespace with regular sidecars, so check them together
        List<Map<String, Object>> allSidecars = new ArrayList<>(sidecars);
        allSidecars.addAll(initSidecars);
        Optional<String> conflict = Containers.findContainerConflict(main, allSidecars);
        if (conflict.isPresent()) {
            throw new DeployFailed("pod spec containers invalid: " + conflict.get());
        }

        // cross-container shared volume registries: one Pod volume per source, main + sidecars reuse its name
        K8s.SharedVolumes shared = K8s.SharedVolumes.create();
        RenderedContainer mainRendered = buildContainer(main, Containers.MAIN_ROLE, 0, null, shared);
        Container container = mainRendered.container();
        List<Volume> volumes = mainRendered.volumes();
        Map<String, String> annotations = mainRendered.annotations();
        // sidecar containers (generic mechanism; without sidecars nothing changes: annotations empty,
        // containers=[main], byte-for-byte identical to the history)
        List<Container> containers = new ArrayList<>();
        containers.add(container);
        for (int idx = 0; idx < sidecars.size(); idx++) {
            RenderedContainer sc = buildContainer(sidecars.get(idx), Containers.SIDECAR_ROLE, idx, null, shared);
            containers.add(sc.container());
            volumes.addAll(sc.volumes());
            annotations.putAll(sc.annotations());
        }

        // init-form sidecars (2026-12 initContainer mode; without init_sidecars nothing changes: init containers
        // only hold the link-mtls system initialiser, identical to the history): rendered into
        // spec.initContainers[] with the container template restartPolicy passed through (regular containers do
        // not carry it); list order = delivery order = K8s start order (chained dependencies); the shared volume
        // registries are the same as for main/regular sidecars (spire-socket style emptyDir shared across the init
        // and main containers).
        List<Container> initContainers = new ArrayList<>();
        for (int idx = 0; idx < initSidecars.size(); idx++) {
            Map<String, Object> sc = initSidecars.get(idx);
            // restart_policy missing -> default Always: stored container template rows without the setting carry
            // None (documented: "unrelated edits must not introduce the Always sunset"), while K8s requires
            // restartPolicy=Always for init containers with a readinessProbe - without the fallback the apiserver
            // rejects with 422; the init assembly only has Always semantics (the contract rejects
            // OnFailure/Never), so None is treated as Always here.
            String restartPolicy = PyCompat.truthy(sc.get("restart_policy")) ? PyCompat.str(sc.get("restart_policy"))
                    : "Always";
            RenderedContainer rendered = buildContainer(sc, Containers.SIDECAR_ROLE, idx, restartPolicy, shared);
            initContainers.add(rendered.container());
            volumes.addAll(rendered.volumes());
            annotations.putAll(rendered.annotations());
        }

        LinkInjection tls = injectLinkMtls(spec, container);
        volumes.addAll(tls.volumes());
        containers.addAll(tls.helpers());
        // template-declared init containers first (user assembly intent, chained dependencies), the system
        // link-material-init last: the --once initialiser does not depend on the resident Always containers, safe
        // under both semantics (k8s 1.19 pre-native / 1.28+ native sidecars)
        initContainers.addAll(tls.initializers());

        // Pod-level securityContext.fsGroup (template wire key fsGroup; None = unset, kubelet does no volume
        // ownership fix - the official fix for NFS volume ownership)
        PodSecurityContext podSecurityContext = null;
        if (spec.get("fs_group") != null) {
            podSecurityContext = new PodSecurityContext();
            podSecurityContext.setFsGroup((long) K8s.pyInt(spec.get("fs_group")));
        }

        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(podId);
        metadata.setNamespace(PyCompat.truthy(spec.get("namespace")) ? PyCompat.str(spec.get("namespace"))
                : defaultNamespace);
        metadata.setLabels(labels);
        metadata.setAnnotations(annotations);

        PodSpec podSpec = new PodSpec();
        podSpec.setContainers(containers);
        podSpec.setInitContainers(initContainers);
        podSpec.setHostname(linkMtls.enforced() ? podId : null);
        podSpec.setSubdomain(linkMtls.enforced() ? linkMtls.headlessService() : null);
        podSpec.setRestartPolicy("Always");
        podSpec.setVolumes(volumes);
        podSpec.setNodeName(PyCompat.truthy(spec.get("node_name")) ? PyCompat.str(spec.get("node_name")) : null);
        podSpec.setSecurityContext(podSecurityContext);

        Pod pod = new Pod();
        pod.setApiVersion("v1");
        pod.setKind("Pod");
        pod.setMetadata(metadata);
        pod.setSpec(podSpec);
        return pod;
    }

    /** Adds credentials only to the canonical main container, preserving its settings. */
    private LinkInjection injectLinkMtls(Map<String, Object> spec, Container container) {
        if (!linkMtls.enforced()) {
            return new LinkInjection(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }
        if (linkMtls.agentserverSecret() == null || linkMtls.agentserverSecret().isEmpty()) {
            throw new DeployFailed("enforce requires an AgentServer certificate Secret");
        }
        Map<String, Object> main = dict(spec.get("main_container"));
        Map<String, Object> security = dict(main.get("security_context"));
        boolean privateCopy = !PyCompat.numericEquals(security.get("run_as_user"), 0L)
                || spec.get("fs_group") != null;
        String sourceName = privateCopy ? LINK_VOLUME_NAME + "-source" : LINK_VOLUME_NAME;
        SecretVolumeSource secret = new SecretVolumeSource();
        secret.setSecretName(linkMtls.agentserverSecret());
        secret.setDefaultMode(privateCopy ? 0444 : 0400);
        Volume sourceVolume = new Volume();
        sourceVolume.setName(sourceName);
        sourceVolume.setSecret(secret);
        List<Volume> volumes = new ArrayList<>();
        volumes.add(sourceVolume);
        Map<String, String> linkEnv = new LinkedHashMap<>(linkMtls.agentserverEnv());
        List<Container> helpers = new ArrayList<>();
        List<Container> initializers = new ArrayList<>();
        if (privateCopy) {
            Set<String> reserved = Set.of("link-material-init", "link-material-sync");
            Set<Object> names = new HashSet<>();
            names.add(main.get("name"));
            for (Map<String, Object> item : dictList(spec.get("sidecars"))) {
                names.add(item.get("name"));
            }
            for (Map<String, Object> item : dictList(spec.get("init_sidecars"))) {
                names.add(item.get("name"));
            }
            for (String name : reserved) {
                if (names.contains(name)) {
                    throw new DeployFailed("container name is reserved for link material helpers");
                }
            }
            EmptyDirVolumeSource memory = new EmptyDirVolumeSource();
            memory.setMedium("Memory");
            Volume owned = new Volume();
            owned.setName(LINK_VOLUME_NAME);
            owned.setEmptyDir(memory);
            volumes.add(owned);
            List<String> root = posixParts(linkMtls.mountDir());
            for (Map.Entry<String, String> entry : linkEnv.entrySet()) {
                List<String> path = posixParts(entry.getValue());
                if (isRelativeTo(path, root)) {
                    List<String> relocated = new ArrayList<>(root);
                    relocated.add("private");
                    relocated.add("identity");
                    relocated.addAll(path.subList(root.size(), path.size()));
                    entry.setValue(joinPosix(relocated));
                }
            }
            String syncFlag = Objects.requireNonNullElse(env.apply("AGENT_RUNTIME_LINK_MTLS_SYNC_SIDECAR"), "off");
            if (TRUE_WORDS.contains(syncFlag.strip().toLowerCase(Locale.ROOT))) {
                helpers.add(linkMaterialHelper("link-material-sync", main, sourceName, false));
            }
            initializers.add(linkMaterialHelper("link-material-init", main, sourceName, true));
        }
        List<VolumeMount> mounts = new ArrayList<>(nonNull(container.getVolumeMounts()));
        VolumeMount linkMount = new VolumeMount();
        linkMount.setName(LINK_VOLUME_NAME);
        linkMount.setMountPath(linkMtls.mountDir());
        linkMount.setReadOnly(Boolean.TRUE);
        mounts.add(linkMount);
        container.setVolumeMounts(mounts);
        // explicit role settings override template values and envFrom; never inject into sidecars
        List<EnvVar> envVars = new ArrayList<>();
        for (EnvVar item : nonNull(container.getEnv())) {
            if (!linkEnv.containsKey(item.getName())) {
                envVars.add(item);
            }
        }
        for (Map.Entry<String, String> entry : linkEnv.entrySet()) {
            envVars.add(new EnvVar(entry.getKey(), entry.getValue(), null));
        }
        container.setEnv(envVars);
        Map<String, Object> probe = dict(main.get("readiness_probe"));
        TCPSocketAction tcp = new TCPSocketAction();
        tcp.setPort(new IntOrString(Containers.mainSsePort(main)));
        Probe readiness = new Probe();
        readiness.setTcpSocket(tcp);
        readiness.setInitialDelaySeconds(K8s.intOr(probe.get("initial_delay"), 5));
        readiness.setPeriodSeconds(K8s.intOr(probe.get("period"), 5));
        container.setReadinessProbe(readiness);
        return new LinkInjection(volumes, helpers, initializers);
    }

    /** Uses the main image's UID but not its privileges, credentials or business mounts. */
    private static Container linkMaterialHelper(String name, Map<String, Object> main, String sourceName,
            boolean once) {
        Map<String, Object> security = dict(main.get("security_context"));
        SecurityContext context = new SecurityContext();
        if (security.get("run_as_user") != null) {
            context.setRunAsUser((long) K8s.pyInt(security.get("run_as_user")));
        }
        if (security.get("run_as_group") != null) {
            context.setRunAsGroup((long) K8s.pyInt(security.get("run_as_group")));
        }
        context.setAllowPrivilegeEscalation(Boolean.FALSE);
        Capabilities capabilities = new Capabilities();
        capabilities.setDrop(new ArrayList<>(List.of("ALL")));
        context.setCapabilities(capabilities);

        ResourceRequirements resources = new ResourceRequirements();
        Map<String, Quantity> requests = new LinkedHashMap<>();
        requests.put("cpu", new Quantity("5m"));
        requests.put("memory", new Quantity("16Mi"));
        Map<String, Quantity> limits = new LinkedHashMap<>();
        limits.put("cpu", new Quantity("100m"));
        limits.put("memory", new Quantity("64Mi"));
        resources.setRequests(requests);
        resources.setLimits(limits);

        VolumeMount source = new VolumeMount();
        source.setName(sourceName);
        source.setMountPath("/run/link-source");
        source.setReadOnly(Boolean.TRUE);
        VolumeMount owned = new VolumeMount();
        owned.setName(LINK_VOLUME_NAME);
        owned.setMountPath("/run/link-owned");

        List<String> command = new ArrayList<>(List.of("python", "-c", LinkMaterialSync.helperCode()));
        if (once) {
            command.add("--once");
        }
        Container helper = new Container();
        helper.setName(name);
        helper.setImage(PyCompat.truthy(main.get("image")) ? PyCompat.str(main.get("image")) : "");
        helper.setImagePullPolicy(PyCompat.truthy(main.get("image_pull_policy"))
                ? PyCompat.str(main.get("image_pull_policy")) : "IfNotPresent");
        helper.setCommand(command);
        helper.setSecurityContext(context);
        helper.setResources(resources);
        helper.setVolumeMounts(new ArrayList<>(List.of(source, owned)));
        return helper;
    }

    @Override
    public boolean probePodHealth(String podId, String namespace, String podIp, int ssePort, String healthPath) {
        String path = healthPath == null || healthPath.isEmpty() ? "/health" : healthPath;
        String url = linkMtls.agentserverUrl(podId, namespace, ssePort, path, podIp);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(seconds(healthProbeTimeout))
                    .GET();
            for (Map.Entry<String, String> header : linkMtls.bindingHeaders().entrySet()) {
                builder.header(header.getKey(), header.getValue());
            }
            HttpRequest request = builder.build();
            Object transport = linkMtls.clientKwargs("agentserver").get("transport");
            HttpResponse<Void> response;
            if (transport instanceof PinnedAsyncTransport pinned) {
                response = pinned.send(request, HttpResponse.BodyHandlers.discarding());
            } else {
                response = NO_PROXY_CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
            }
            if (response.statusCode() != 200) {
                LOG.debug("health probe non-200: url={} status={}", url, response.statusCode());
            }
            return response.statusCode() == 200;
        } catch (InterruptedException exc) {
            // cooperative cancellation: keep the interrupt for the caller, the probe counts as failed
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException exc) {
            // mirrors Python "except Exception": a failed probe means unhealthy
            LOG.debug("health probe error: url={} error={}: {}", url, exc.getClass().getSimpleName(),
                    exc.getMessage());
            return false;
        }
    }

    /**
     * The real client probes with its configured timeout (the Python override takes no timeout argument).
     *
     * @param podId Pod name
     * @param namespace namespace
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path
     * @param timeout ignored, {@code health_probe_timeout} of the constructor applies
     * @return true when healthy
     */
    @Override
    public boolean probePodHealth(String podId, String namespace, String podIp, int ssePort, String healthPath,
            double timeout) {
        return probePodHealth(podId, namespace, podIp, ssePort, healthPath);
    }

    private PodDeployInfo waitReady(String podId, String namespace, double timeout, double poll) {
        long started = System.nanoTime();
        long deadline = started + (long) (timeout * 1e9);
        long nextProgressAt = started + K8s.WAIT_READY_PROGRESS_SEC * 1_000_000_000L;
        String lastReason;
        while (true) {
            Optional<PodInfo> found = read(podId, namespace);
            long now = System.nanoTime();
            if (found.isEmpty()) {
                throw new DeployFailed("pod " + podId + " disappeared during deploy");
            }
            PodInfo info = found.get();
            double waited = (now - started) / 1e9;
            if ("Failed".equals(info.phase()) || "Succeeded".equals(info.phase())) {
                LOG.warn("k8s pod terminal phase during deploy: name={} phase={} reason={} waited_s={}",
                        podId, info.phase(), info.reason(), String.format(Locale.ROOT, "%.1f", waited));
                throw new DeployFailed("pod " + podId + " terminal phase " + info.phase() + ": " + info.reason());
            }
            if (info.ready() && info.podIp() != null && !info.podIp().isEmpty()) {
                LOG.info("k8s pod ready: name={} pod_ip={} waited_s={}", podId, info.podIp(),
                        String.format(Locale.ROOT, "%.1f", waited));
                return new PodDeployInfo(podId, namespace, info.podIp());
            }
            lastReason = info.reason() != null && !info.reason().isEmpty() ? info.reason() : info.phase();
            if (now - deadline >= 0) {
                LOG.warn("k8s pod not Ready in time: name={} timeout={}s phase={} reason={}",
                        podId, formatSeconds(timeout), info.phase(), lastReason);
                throw new DeployFailed("pod " + podId + " not Ready within " + formatSeconds(timeout) + "s (phase="
                        + PyCompat.repr(info.phase()) + ", reason=" + PyCompat.repr(lastReason) + ")");
            }
            if (now - nextProgressAt >= 0) {
                // a wait of up to 300s must not leave a log gap: periodic progress lines (slow image pulls visible)
                LOG.info("k8s wait_ready progress: name={} elapsed_s={} phase={} reason={}",
                        podId, String.format(Locale.ROOT, "%.0f", waited), info.phase(), lastReason);
                nextProgressAt = now + K8s.WAIT_READY_PROGRESS_SEC * 1_000_000_000L;
            }
            try {
                Thread.sleep(Math.max(0L, Math.round(poll * 1000d)));
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                throw new DeployFailed("pod " + podId + " deploy cancelled", null, exc);
            }
        }
    }

    /** Python formats the integer timeout as-is ({@code int(...)}), floats with their repr. */
    private static String formatSeconds(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
    }

    // ------------------------------------------------------------------ query / delete

    private Optional<PodInfo> read(String podId, String namespace) {
        Clients clients = core;
        if (clients == null) {
            // close() detached the references (shutdown race); never a bare NullPointerException
            throw new DeployFailed("k8s client closed");
        }
        // fabric8 returns null for 404 (Python: ApiException.status == 404 -> None); other errors propagate
        Pod pod = clients.read().pods().inNamespace(namespace).withName(podId).get();
        return pod == null ? Optional.empty() : Optional.of(K8s.toPodInfo(pod));
    }

    @Override
    public Optional<PodInfo> getPod(String podId, String namespace) {
        if (!loaded) {
            start();
        }
        long t0 = System.nanoTime();
        Optional<PodInfo> result = read(podId, namespace);
        LOG.debug("k8s get_pod: name={} found={} duration_ms={}", podId, result.isPresent(), millisSince(t0));
        return result;
    }

    @Override
    public List<PodInfo> listPods(String namespace, String labelSelector) {
        if (!loaded) {
            start();
        }
        Clients clients = core;
        if (clients == null) {
            throw new DeployFailed("k8s client closed");
        }
        long t0 = System.nanoTime();
        ListOptions options = new ListOptionsBuilder().withLabelSelector(labelSelector).build();
        PodList result = clients.list().pods().inNamespace(namespace).list(options);
        List<PodInfo> pods = new ArrayList<>();
        for (Pod item : nonNull(result.getItems())) {
            pods.add(K8s.toPodInfo(item));
        }
        LOG.debug("k8s list_pods: namespace={} selector={} count={} duration_ms={}",
                namespace, labelSelector, pods.size(), millisSince(t0));
        return pods;
    }

    @Override
    public String delete(String podId, String namespace) {
        if (!loaded) {
            start();
        }
        Clients clients = core;
        if (clients == null) {
            throw new DeployFailed("k8s client closed");
        }
        long t0 = System.nanoTime();
        try {
            List<StatusDetails> details = clients.delete().pods().inNamespace(namespace).withName(podId)
                    .withGracePeriod(0L).delete();
            if (details == null || details.isEmpty()) {
                // fabric8 reports NotFound as an empty result instead of a 404 exception
                LOG.info("k8s pod already absent: name={}", podId);
            }
        } catch (KubernetesClientException exc) {
            if (exc.getCode() != 404) {
                throw new DeployFailed("k8s delete pod " + podId + " failed: " + K8s.excText(exc), null, exc);
            }
            LOG.info("k8s pod already absent: name={}", podId);
        } catch (RuntimeException exc) {
            // mirrors Python "except Exception": a failure without a status (e.g. the pool closed under an
            // in-flight call) is never a 404 and maps to DeployFailed
            throw new DeployFailed("k8s delete pod " + podId + " failed: " + K8s.excText(exc), null, exc);
        }
        // INFO: physical deletion is a side-effecting key operation - it used to be DEBUG, which made cancel-path
        // deletes invisible in production logs and misled the #4619 investigation ("Pod deleted externally")
        LOG.info("k8s delete pod: name={} namespace={} duration_ms={}", podId, namespace, millisSince(t0));
        return podId;
    }

    // ------------------------------------------------------------------ helpers

    private static String millisSince(long t0) {
        return String.format(Locale.ROOT, "%.1f", (System.nanoTime() - t0) / 1e6);
    }

    private static Map<String, Object> dict(Object value) {
        return value instanceof Map ? PyCompat.asDict(value) : Map.of();
    }

    private static List<Map<String, Object>> dictList(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                out.add(dict(item));
            }
        }
        return out;
    }

    private static List<String> stringList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                out.add(PyCompat.str(item));
            }
        }
        return out;
    }

    private static Long optionalLong(Object value) {
        return value == null ? null : Long.valueOf(K8s.pyInt(value));
    }

    private static <T> List<T> nonNull(List<T> value) {
        return value == null ? List.of() : value;
    }

    /** PurePosixPath parts: collapses repeated slashes and drops "." components. */
    private static List<String> posixParts(String path) {
        List<String> parts = new ArrayList<>();
        if (path.startsWith("/")) {
            parts.add("/");
        }
        for (String part : path.split("/")) {
            if (!part.isEmpty() && !".".equals(part)) {
                parts.add(part);
            }
        }
        return parts;
    }

    private static boolean isRelativeTo(List<String> path, List<String> root) {
        return path.size() >= root.size() && path.subList(0, root.size()).equals(root);
    }

    private static String joinPosix(List<String> parts) {
        if (parts.isEmpty()) {
            return ".";
        }
        boolean absolute = "/".equals(parts.get(0));
        List<String> rest = absolute ? parts.subList(1, parts.size()) : parts;
        return (absolute ? "/" : "") + String.join("/", rest);
    }

    /** Builds the base Kubernetes client. */
    @FunctionalInterface
    interface ClientFactory {

        /**
         * Builds a client.
         *
         * @return client
         * @throws IOException when the configuration cannot be read
         */
        KubernetesClient create() throws IOException;
    }

    /** Per-call clients carrying the Python per-call request timeouts (create/read/list/delete). */
    private record Clients(KubernetesClient create, KubernetesClient read, KubernetesClient list,
            KubernetesClient delete) {
    }

    /** One rendered container with its Pod-level volumes and annotations. */
    private record RenderedContainer(Container container, List<Volume> volumes, Map<String, String> annotations) {
    }

    /** Link mTLS injection result: volumes, resident helper containers, init containers. */
    private record LinkInjection(List<Volume> volumes, List<Container> helpers, List<Container> initializers) {
    }
}
