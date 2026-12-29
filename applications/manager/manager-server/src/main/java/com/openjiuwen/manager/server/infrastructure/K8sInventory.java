/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Port of manager_server/infrastructure/k8s_inventory.py.
 *
 * <p>Manager-side read-only K8s inventory: list pods plus kubelet {@code /stats/summary} usage.
 *
 * <p>Does not depend on metrics-server; usage comes from the node kubelet Summary (via the API server
 * {@code nodes/proxy}). Credential priority:
 * <ol>
 *   <li>{@code MANAGER_DEPLOY_KUBECONFIG} (k8s deploy volume)</li>
 *   <li>{@code MANAGER_DEPLOY_TOKEN} + {@code MANAGER_DEPLOY_API_SERVER} (OpenShift token volume)</li>
 *   <li>in-cluster ServiceAccount</li>
 * </ol>
 *
 * <p>The token path verifies certificates by default:
 * <ul>
 *   <li>{@code MANAGER_DEPLOY_SSL_CA_CERT}: custom CA file</li>
 *   <li>when not set, the in-cluster {@code .../serviceaccount/ca.crt} is tried</li>
 *   <li>verification is skipped only when {@code MANAGER_DEPLOY_INSECURE_SKIP_TLS_VERIFY=true}</li>
 * </ul>
 *
 * <p>The Python {@code kubernetes_asyncio} client is replaced by the fabric8 client (same REST calls).
 *
 * @since 2026-12-18
 */
@Component
public class K8sInventory {
    /** Label selector per component type; iteration order is the Python dict order. */
    public static final Map<String, String> COMPONENT_LABEL_SELECTORS;

    static {
        Map<String, String> selectors = new LinkedHashMap<>();
        selectors.put("gateway", "app=jiuwenswarm-gateway");
        selectors.put("runtime", "app=jiuwenswarm-agent-runtime");
        // Static StatefulSets and Runtime dynamic pods are both labelled jiuwenswarm-component=agentserver.
        selectors.put("agentserver", "jiuwenswarm-component=agentserver");
        COMPONENT_LABEL_SELECTORS = Collections.unmodifiableMap(selectors);
    }

    private static final Logger LOG = LoggerFactory.getLogger(K8sInventory.class);

    private static final int LIST_TIMEOUT_MS = 8_000;

    private static final long SUMMARY_TIMEOUT_MS = 10_000L;

    private static final long SUMMARY_CACHE_TTL_NANOS = 20_000_000_000L;

    private static final String INCLUSTER_CA = "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt";

    private static final String INCLUSTER_TOKEN = "/var/run/secrets/kubernetes.io/serviceaccount/token";

    private static final Set<String> TRUE_FLAGS = Set.of("1", "true", "yes", "on");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Environment environment;

    private final LongSupplier monotonicNanos;

    private final Map<String, CacheEntry> summaryCache = new ConcurrentHashMap<>();

    /**
     * CPU / memory usage of one pod.
     *
     * <p>Port of manager_server/infrastructure/k8s_inventory.py ({@code tuple[str | None, str | None]}).
     *
     * @param cpu formatted CPU usage, may be null
     * @param memory formatted memory usage, may be null
     */
    private record Usage(String cpu, String memory) {
    }

    /**
     * Cached kubelet summary usage of one node / namespace.
     *
     * <p>Port of manager_server/infrastructure/k8s_inventory.py ({@code _summary_cache} values).
     *
     * @param expiresAtNanos monotonic expiry
     * @param usage pod name to usage
     */
    private record CacheEntry(long expiresAtNanos, Map<String, Usage> usage) {
    }

    /**
     * Usage lookup result: the usage map plus an error text (null when none).
     *
     * <p>Port of manager_server/infrastructure/k8s_inventory.py (tuple returned by the summary helpers).
     *
     * @param usage pod name to usage
     * @param error error text, may be null
     */
    private record UsageResult(Map<String, Usage> usage, String error) {
    }

    /**
     * Creates the bean.
     *
     * @param environment Spring environment (Python {@code os.getenv})
     */
    @Autowired
    public K8sInventory(Environment environment) {
        this(environment, System::nanoTime);
    }

    /**
     * Creates the bean with an explicit monotonic clock (tests).
     *
     * @param environment Spring environment
     * @param monotonicNanos monotonic time source in nanoseconds (Python {@code time.monotonic})
     */
    K8sInventory(Environment environment, LongSupplier monotonicNanos) {
        this.environment = environment;
        this.monotonicNanos = monotonicNanos;
    }

    // ------------------------------------------------------------------ quantity parsing / formatting

    private static Optional<Long> parseQuantityToMillicores(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        Optional<Long> out;
        if (text.endsWith("n")) {
            out = PyCompat.parseInt(text.substring(0, text.length() - 1))
                    .map(n -> Math.max(0L, (long) (n.doubleValue() / 1_000_000)));
        } else if (text.endsWith("u")) {
            out = PyCompat.parseInt(text.substring(0, text.length() - 1))
                    .map(n -> Math.max(0L, (long) (n.doubleValue() / 1_000)));
        } else if (text.endsWith("m")) {
            out = PyCompat.parseInt(text.substring(0, text.length() - 1)).map(n -> Math.max(0L, n.longValue()));
        } else if (text.contains(".")) {
            out = PyCompat.parseFloat(text).filter(Double::isFinite).map(f -> Math.max(0L, (long) (f * 1000)));
        } else {
            out = PyCompat.parseInt(text).map(n -> Math.max(0L, n.longValue() * 1000));
        }
        return out;
    }

    private static Optional<Long> parseQuantityToBytes(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        String[] suffixes = {"Ki", "Mi", "Gi", "Ti", "K", "M", "G", "T"};
        double[] mults = {1024.0, 1024.0 * 1024, 1024.0 * 1024 * 1024, 1024.0 * 1024 * 1024 * 1024,
            1000.0, 1000.0 * 1000, 1000.0 * 1000 * 1000, 1000.0 * 1000 * 1000 * 1000};
        for (int k = 0; k < suffixes.length; k++) {
            if (text.endsWith(suffixes[k])) {
                double mult = mults[k];
                return PyCompat.parseFloat(text.substring(0, text.length() - suffixes[k].length()))
                        .filter(Double::isFinite)
                        .map(f -> Math.max(0L, (long) (f * mult)));
            }
        }
        if (text.endsWith("i")) {
            return PyCompat.parseInt(text.substring(0, text.length() - 1)).map(n -> Math.max(0L, n.longValue()));
        }
        return PyCompat.parseFloat(text).filter(Double::isFinite).map(f -> Math.max(0L, (long) f.doubleValue()));
    }

    /**
     * Formats a CPU quantity as millicores ({@code 250m}) or whole cores ({@code 2}).
     *
     * @param raw K8s CPU quantity
     * @return the formatted text, or {@code null} when not parseable
     */
    public static String formatCpuMillicores(String raw) {
        Optional<Long> millis = parseQuantityToMillicores(raw);
        String out = null;
        if (millis.isPresent()) {
            long m = millis.get();
            out = (m >= 1000 && m % 1000 == 0) ? String.valueOf(m / 1000) : m + "m";
        }
        return out;
    }

    /**
     * Formats a memory quantity as {@code x.yGi}, {@code xMi} (10 Mi and above) or {@code x.yMi}.
     *
     * @param raw K8s memory quantity
     * @return the formatted text, or {@code null} when not parseable
     */
    public static String formatMemoryMib(String raw) {
        Optional<Long> nbytes = parseQuantityToBytes(raw);
        String out = null;
        if (nbytes.isPresent()) {
            double mib = nbytes.get() / (1024.0 * 1024.0);
            if (mib >= 1024) {
                out = PyCompat.fixed(mib / 1024, 1) + "Gi";
            } else if (mib >= 10) {
                out = PyCompat.fixed(mib, 0) + "Mi";
            } else {
                out = PyCompat.fixed(mib, 1) + "Mi";
            }
        }
        return out;
    }

    /**
     * Formats kubelet {@code usageNanoCores}.
     *
     * @param nano nano cores (number or numeric string)
     * @return the formatted text, or {@code null} when not an integer
     */
    public static String formatCpuFromNanocores(Object nano) {
        Optional<BigInteger> value = PyCompat.toInt(nano);
        String out = null;
        if (value.isPresent()) {
            long millis = Math.max(0L, Math.floorDiv(value.get().longValue(), 1_000_000L));
            out = formatCpuMillicores(millis + "m");
        }
        return out;
    }

    /**
     * Formats kubelet memory bytes.
     *
     * @param nbytes bytes (number or numeric string)
     * @return the formatted text, or {@code null} when not an integer
     */
    public static String formatMemoryFromBytes(Object nbytes) {
        Optional<BigInteger> value = PyCompat.toInt(nbytes);
        String out = null;
        if (value.isPresent()) {
            out = formatMemoryMib(value.get().toString());
        }
        return out;
    }

    // ------------------------------------------------------------------ pod helpers

    private static boolean podReady(Pod pod) {
        PodStatus status = pod.getStatus();
        if (status == null) {
            return false;
        }
        if (!"Running".equals(Objects.toString(status.getPhase(), ""))) {
            return false;
        }
        List<PodCondition> conditions = status.getConditions() == null ? List.of() : status.getConditions();
        for (PodCondition cond : conditions) {
            if ("Ready".equals(Objects.toString(cond.getType(), ""))) {
                return Objects.toString(cond.getStatus(), "").toLowerCase(Locale.ROOT).equals("true");
            }
        }
        return false;
    }

    private static int podRestarts(Pod pod) {
        PodStatus status = pod.getStatus();
        int total = 0;
        if (status == null || status.getContainerStatuses() == null) {
            return total;
        }
        for (ContainerStatus cs : status.getContainerStatuses()) {
            Integer count = cs.getRestartCount();
            total += count == null ? 0 : count;
        }
        return total;
    }

    /**
     * Start of {@code kubectl get pods} AGE: prefers {@code status.startTime}.
     */
    private static String podStartedAt(Pod pod) {
        PodStatus status = pod.getStatus();
        String start = status == null ? null : status.getStartTime();
        if (start != null && !start.strip().isEmpty()) {
            return start.strip();
        }
        ObjectMeta meta = pod.getMetadata();
        String created = meta == null ? null : meta.getCreationTimestamp();
        if (created != null && !created.strip().isEmpty()) {
            return created.strip();
        }
        return created;
    }

    private static String quantityText(Quantity quantity) {
        if (quantity == null) {
            return "";
        }
        return Objects.toString(quantity.getAmount(), "") + Objects.toString(quantity.getFormat(), "");
    }

    /**
     * Sums limits/requests over all regular containers (aligned with pod-level usage).
     */
    private static String containerResourceRaw(Pod pod, String resource, String kind) {
        PodSpec spec = pod.getSpec();
        List<String> values = new ArrayList<>();
        List<Container> containers = spec == null || spec.getContainers() == null ? List.of() : spec.getContainers();
        for (Container container : containers) {
            ResourceRequirements resources = container.getResources();
            Map<String, Quantity> bucket = null;
            if (resources != null) {
                bucket = "limits".equals(kind) ? resources.getLimits() : resources.getRequests();
            }
            String raw = bucket == null ? "" : quantityText(bucket.get(resource)).strip();
            if (!raw.isEmpty()) {
                values.add(raw);
            }
        }
        String out = null;
        if (values.isEmpty()) {
            return out;
        }
        if ("cpu".equals(resource)) {
            long total = 0;
            boolean ok = false;
            for (String item : values) {
                Optional<Long> millis = parseQuantityToMillicores(item);
                if (millis.isPresent()) {
                    total += millis.get();
                    ok = true;
                }
            }
            return ok ? total + "m" : values.get(0);
        }
        long totalBytes = 0;
        boolean ok = false;
        for (String item : values) {
            Optional<Long> nbytes = parseQuantityToBytes(item);
            if (nbytes.isPresent()) {
                totalBytes += nbytes.get();
                ok = true;
            }
        }
        return ok ? String.valueOf(totalBytes) : values.get(0);
    }

    private static String containerLimit(Pod pod, String resource) {
        return containerResourceRaw(pod, resource, "limits");
    }

    private static String podNodeName(Pod pod) {
        PodSpec spec = pod.getSpec();
        return spec == null ? "" : Objects.toString(spec.getNodeName(), "").strip();
    }

    // ------------------------------------------------------------------ client

    private String env(String name) {
        return environment.getProperty(name, "").strip();
    }

    private boolean envFlagTrue(String name) {
        return TRUE_FLAGS.contains(env(name).toLowerCase(Locale.ROOT));
    }

    /**
     * CA used for token-based connections: explicit configuration first, then the in-cluster SA CA.
     */
    private Optional<String> resolveDeploySslCaCert() {
        String configured = env("MANAGER_DEPLOY_SSL_CA_CERT");
        if (!configured.isEmpty() && Files.isRegularFile(Path.of(configured))) {
            return Optional.of(configured);
        }
        if (Files.isRegularFile(Path.of(INCLUSTER_CA))) {
            return Optional.of(INCLUSTER_CA);
        }
        return Optional.empty();
    }

    private KubernetesClient buildApiClient() throws IOException {
        String kubeconfig = env("MANAGER_DEPLOY_KUBECONFIG");
        String tokenPath = env("MANAGER_DEPLOY_TOKEN");
        String apiServer = env("MANAGER_DEPLOY_API_SERVER");
        Config config;
        if (!kubeconfig.isEmpty() && Files.isRegularFile(Path.of(kubeconfig))) {
            config = Config.fromKubeconfig(new File(kubeconfig));
        } else if (!tokenPath.isEmpty() && Files.isRegularFile(Path.of(tokenPath)) && !apiServer.isEmpty()) {
            String token = Files.readString(Path.of(tokenPath), StandardCharsets.UTF_8).strip();
            config = Config.empty();
            config.setMasterUrl(apiServer);
            config.setOauthToken(token);
            if (envFlagTrue("MANAGER_DEPLOY_INSECURE_SKIP_TLS_VERIFY")) {
                config.setTrustCerts(true);
                config.setDisableHostnameVerification(true);
                LOG.warn("k8s_inventory_tls_verify_skipped reason=MANAGER_DEPLOY_INSECURE_SKIP_TLS_VERIFY enabled");
            } else {
                Optional<String> caCert = resolveDeploySslCaCert();
                if (caCert.isPresent()) {
                    config.setCaCertFile(caCert.get());
                } else {
                    LOG.warn("k8s_inventory_tls_ca_missing hint=set MANAGER_DEPLOY_SSL_CA_CERT to the API server CA "
                            + "file, or MANAGER_DEPLOY_INSECURE_SKIP_TLS_VERIFY=true only for non-prod");
                }
            }
        } else {
            config = inClusterConfig();
        }
        config.setRequestTimeout(LIST_TIMEOUT_MS);
        config.setConnectionTimeout(LIST_TIMEOUT_MS);
        config.setRequestRetryBackoffLimit(0);
        return new KubernetesClientBuilder().withConfig(config).build();
    }

    /**
     * Port of {@code config.load_incluster_config()}: service host/port from the environment plus the
     * ServiceAccount token and CA files.
     */
    private Config inClusterConfig() throws IOException {
        String host = env("KUBERNETES_SERVICE_HOST");
        String port = env("KUBERNETES_SERVICE_PORT");
        Path token = Path.of(INCLUSTER_TOKEN);
        if (host.isEmpty() || port.isEmpty() || !Files.isRegularFile(token)
                || !Files.isRegularFile(Path.of(INCLUSTER_CA))) {
            throw new IllegalStateException("kubernetes credentials unavailable "
                    + "(no deploy kubeconfig/token and not in-cluster)");
        }
        String tokenText = Files.readString(token, StandardCharsets.UTF_8).strip();
        if (tokenText.isEmpty()) {
            throw new IllegalStateException("kubernetes credentials unavailable "
                    + "(no deploy kubeconfig/token and not in-cluster)");
        }
        Config config = Config.empty();
        String hostPart = host.contains(":") ? "[" + host + "]" : host;
        config.setMasterUrl("https://" + hostPart + ":" + port);
        config.setOauthToken(tokenText);
        config.setCaCertFile(INCLUSTER_CA);
        return config;
    }

    private static List<Pod> listPods(KubernetesClient client, String namespace, String labelSelector) {
        List<Pod> items = client.pods().inNamespace(namespace).withLabelSelector(labelSelector).list().getItems();
        return items == null ? new ArrayList<>() : new ArrayList<>(items);
    }

    // ------------------------------------------------------------------ kubelet summary

    private static Map<?, ?> asMap(Object value) {
        return value instanceof Map<?, ?> m ? m : Map.of();
    }

    private static Object or(Object first, Object second) {
        return PyCompat.truthy(first) ? first : second;
    }

    /**
     * Prefers the pod-level cpu/memory; falls back to summing the containers when missing.
     */
    private static Usage usageFromSummaryPod(Map<?, ?> item) {
        Map<?, ?> cpu = asMap(or(item.get("cpu"), null));
        Map<?, ?> memory = asMap(or(item.get("memory"), null));
        String cpuFmt = formatCpuFromNanocores(cpu.get("usageNanoCores"));
        String memFmt = formatMemoryFromBytes(or(memory.get("workingSetBytes"), memory.get("usageBytes")));
        if (cpuFmt != null && memFmt != null) {
            return new Usage(cpuFmt, memFmt);
        }
        long cpuNano = 0;
        long memBytes = 0;
        boolean cpuOk = false;
        boolean memOk = false;
        Object containers = or(item.get("containers"), null);
        List<?> list = containers instanceof List<?> l ? l : List.of();
        for (Object entry : list) {
            Map<?, ?> container = asMap(entry);
            Object cCpu = asMap(or(container.get("cpu"), null)).get("usageNanoCores");
            Map<?, ?> cMemMap = asMap(or(container.get("memory"), null));
            Object cMem = or(cMemMap.get("workingSetBytes"), cMemMap.get("usageBytes"));
            if (cCpu != null) {
                Optional<BigInteger> v = PyCompat.toInt(cCpu);
                if (v.isPresent()) {
                    cpuNano += v.get().longValue();
                    cpuOk = true;
                }
            }
            if (cMem != null) {
                Optional<BigInteger> v = PyCompat.toInt(cMem);
                if (v.isPresent()) {
                    memBytes += v.get().longValue();
                    memOk = true;
                }
            }
        }
        return new Usage(cpuOk ? formatCpuFromNanocores(cpuNano) : cpuFmt,
                memOk ? formatMemoryFromBytes(memBytes) : memFmt);
    }

    /**
     * Fetches the node summary and returns {@code {pod_name: (cpu, memory)}} for the namespace.
     */
    private UsageResult fetchNodeSummaryUsage(KubernetesClient client, String nodeName, String namespace) {
        String cacheKey = nodeName + "|" + namespace;
        CacheEntry hit = summaryCache.get(cacheKey);
        long now = monotonicNanos.getAsLong();
        if (hit != null && hit.expiresAtNanos() - now > 0) {
            return new UsageResult(hit.usage(), null);
        }
        Object payload;
        try {
            String master = client.getMasterUrl().toString();
            String base = master.endsWith("/") ? master : master + "/";
            String url = base + "api/v1/nodes/" + HttpRelay.quote(nodeName).replace("/", "%2F")
                    + "/proxy/stats/summary";
            HttpRequest request = client.getHttpClient().newHttpRequestBuilder()
                    .uri(url)
                    .timeout(SUMMARY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .build();
            HttpResponse<String> response = client.getHttpClient().sendAsync(request, String.class)
                    .get(SUMMARY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            int code = response.code();
            if (code == 403) {
                return new UsageResult(Map.of(), "kubelet summary forbidden (403)");
            }
            if (code < 200 || code >= 300) {
                HttpStatus status = HttpStatus.resolve(code);
                String reason = status == null ? "" : status.getReasonPhrase();
                return new UsageResult(Map.of(), "kubelet summary unavailable: (" + code + ")\nReason: " + reason
                        + "\nHTTP response body: " + Objects.toString(response.body(), ""));
            }
            payload = MAPPER.readValue(Objects.toString(response.body(), ""), Object.class);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new UsageResult(Map.of(), "kubelet summary unavailable: " + messageOf(ex));
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof KubernetesClientException kce && kce.getCode() == 403) {
                return new UsageResult(Map.of(), "kubelet summary forbidden (403)");
            }
            return new UsageResult(Map.of(), "kubelet summary unavailable: " + messageOf(cause));
        } catch (TimeoutException | JsonProcessingException | KubernetesClientException ex) {
            return new UsageResult(Map.of(), "kubelet summary unavailable: " + messageOf(ex));
        }

        Map<String, Usage> usage = new LinkedHashMap<>();
        Object pods = or(asMap(payload).get("pods"), null);
        List<?> podList = pods instanceof List<?> l ? l : List.of();
        for (Object entry : podList) {
            Map<?, ?> item = asMap(entry);
            Map<?, ?> ref = asMap(or(item.get("podRef"), null));
            if (!PyCompat.str(or(ref.get("namespace"), "")).equals(namespace)) {
                continue;
            }
            String name = PyCompat.str(or(ref.get("name"), "")).strip();
            if (name.isEmpty()) {
                continue;
            }
            usage.put(name, usageFromSummaryPod(item));
        }
        summaryCache.put(cacheKey, new CacheEntry(now + SUMMARY_CACHE_TTL_NANOS, usage));
        return new UsageResult(usage, null);
    }

    private static String messageOf(Throwable ex) {
        return Objects.toString(ex.getMessage(), "");
    }

    /**
     * Usage via kubelet Summary (through nodes/proxy); does not depend on metrics-server.
     */
    private UsageResult usageForPods(KubernetesClient client, String namespace, List<Pod> pods) {
        if (pods.isEmpty()) {
            return new UsageResult(Map.of(), null);
        }
        Set<String> nodes = new TreeSet<>();
        for (Pod pod : pods) {
            String node = podNodeName(pod);
            if (!node.isEmpty()) {
                nodes.add(node);
            }
        }
        if (nodes.isEmpty()) {
            return new UsageResult(Map.of(), null);
        }
        Map<String, Usage> merged = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        for (String node : nodes) {
            UsageResult result = fetchNodeSummaryUsage(client, node, namespace);
            if (result.error() != null && !result.error().isEmpty()) {
                errors.add(node + ": " + result.error());
                continue;
            }
            merged.putAll(result.usage());
        }
        String joined = errors.isEmpty() ? null : String.join("; ", errors);
        if (!merged.isEmpty()) {
            return new UsageResult(merged, joined);
        }
        return new UsageResult(Map.of(), joined != null ? joined : "kubelet summary returned no pods");
    }

    /**
     * Lists the pods of each component (by label) in the namespace plus their kubelet Summary usage.
     *
     * @param namespace namespace; blank means {@code default}
     * @return the inventory; errors are reported in the result, never thrown
     */
    public NamespaceInventory listComponentInventory(String namespace) {
        String ns = namespace == null ? "" : namespace.strip();
        if (ns.isEmpty()) {
            ns = "default";
        }
        List<ComponentInventory> components = new ArrayList<>();

        KubernetesClient client;
        try {
            client = buildApiClient();
        } catch (IOException | RuntimeException ex) {
            // Mirrors Python ``except Exception``: any client construction failure becomes a k8s_error.
            String error = messageOf(ex);
            LOG.warn("k8s_inventory_client_failed error={}", error);
            for (String ctype : COMPONENT_LABEL_SELECTORS.keySet()) {
                components.add(new ComponentInventory(ctype, error, error));
            }
            return new NamespaceInventory(ns, components, error);
        }

        try (KubernetesClient api = client) {
            Map<String, Object> listed = new LinkedHashMap<>();
            List<Pod> allPods = new ArrayList<>();
            for (Map.Entry<String, String> e : COMPONENT_LABEL_SELECTORS.entrySet()) {
                try {
                    List<Pod> pods = listPods(api, ns, e.getValue());
                    listed.put(e.getKey(), pods);
                    allPods.addAll(pods);
                } catch (KubernetesClientException ex) {
                    listed.put(e.getKey(), ex.getCode() == 403
                            ? "pods list forbidden (" + ex.getCode() + ")"
                            : "pods list failed: " + messageOf(ex));
                }
            }

            UsageResult usage = usageForPods(api, ns, allPods);

            for (String ctype : COMPONENT_LABEL_SELECTORS.keySet()) {
                Object entry = listed.get(ctype);
                ComponentInventory inventory = new ComponentInventory(ctype, null, usage.error());
                if (entry instanceof String error) {
                    inventory.setPodsError(error);
                    components.add(inventory);
                    continue;
                }
                List<?> pods = entry instanceof List<?> l ? l : List.of();
                for (Object raw : pods) {
                    Pod pod = (Pod) raw;
                    ObjectMeta meta = pod.getMetadata();
                    PodStatus status = pod.getStatus();
                    String name = meta == null ? "" : Objects.toString(meta.getName(), "").strip();
                    if (name.isEmpty()) {
                        continue;
                    }
                    Usage podUsage = usage.usage().getOrDefault(name, new Usage(null, null));
                    String phase = status == null ? "" : Objects.toString(status.getPhase(), "");
                    inventory.pods().add(new PodInventoryItem(
                            name,
                            phase.isEmpty() ? "Unknown" : phase,
                            podReady(pod),
                            podRestarts(pod),
                            podStartedAt(pod),
                            podUsage.cpu(),
                            podUsage.memory(),
                            formatCpuMillicores(containerLimit(pod, "cpu")),
                            formatMemoryMib(containerLimit(pod, "memory"))));
                }
                components.add(inventory);
            }
            return new NamespaceInventory(ns, components, null);
        }
    }
}
