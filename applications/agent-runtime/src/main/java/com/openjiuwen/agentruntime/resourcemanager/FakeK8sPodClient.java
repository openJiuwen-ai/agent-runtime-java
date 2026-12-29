/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Port of agent_runtime/resource_manager/k8s.py {@code FakeK8sPodClient}.
 *
 * <p>In-process fake cluster: deploy is Ready immediately; status and health are programmable (unit tests and
 * local integration).
 * <ul>
 *   <li>{@link #unreadyPods} / {@link #deadPods} / {@link #unhealthyPods}: pod_id sets (health: pod IPs) that
 *       simulate NotReady / dead status / failed SSE health probes (scenario N).</li>
 *   <li>{@link #deployFailures}: consecutive deploy failures (failure before create, no physical leftover).</li>
 *   <li>{@link #failAfterCreate}: number of creates that succeed but never become Ready - the Pod stays in the
 *       cluster and the {@link DeployFailed} carries pod_id/namespace (the real K8s timeout/cancel shape, which
 *       exercises the upper "no orphan on the failure path" cleanup).</li>
 *   <li>{@link #deleteFailures}: consecutive delete failures (non-404 shape, exercising the PURGE delete gate - a
 *       failed delete must not PURGE in this tick and is retried in the next one).</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public class FakeK8sPodClient extends K8sPodClient {

    /**
     * (namespace, pod_id) → Pod view. Keys are {@code List.of(namespace, podId)}. Insertion ordered like the Python
     * dict (list_pods returns Pods in deploy order); iterate it while holding its monitor.
     */
    public final Map<List<String>, PodInfo> pods = Collections.synchronizedMap(new LinkedHashMap<>());

    /** pod_ids reported as not Ready. */
    public final Set<String> unreadyPods = ConcurrentHashMap.newKeySet();

    /** pod_ids reported as dead (phase Failed). */
    public final Set<String> deadPods = ConcurrentHashMap.newKeySet();

    /** Pod IPs whose health probe fails. */
    public final Set<String> unhealthyPods = ConcurrentHashMap.newKeySet();

    /** Recorded deleted pod_ids (assertions). */
    public final List<String> deleted = new CopyOnWriteArrayList<>();

    /** Recorded pod_specs received by deploy (assertions). */
    public final List<Map<String, Object>> deployedSpecs = new CopyOnWriteArrayList<>();

    private int deployFailures;
    private int failAfterCreate;
    private int deleteFailures;
    private int ipCounter;

    /**
     * Creates the fake with the {@code default} namespace.
     */
    public FakeK8sPodClient() {
        this("default");
    }

    /**
     * Creates the fake.
     *
     * @param defaultNamespace namespace used when a pod_spec carries none
     */
    public FakeK8sPodClient(String defaultNamespace) {
        this.defaultNamespace = defaultNamespace;
    }

    /**
     * Remaining consecutive deploy failures.
     *
     * @return count
     */
    public synchronized int deployFailures() {
        return deployFailures;
    }

    /**
     * Sets the number of consecutive deploy failures.
     *
     * @param count count
     */
    public synchronized void setDeployFailures(int count) {
        this.deployFailures = count;
    }

    /**
     * Remaining creates that never become Ready.
     *
     * @return count
     */
    public synchronized int failAfterCreate() {
        return failAfterCreate;
    }

    /**
     * Sets the number of creates that never become Ready.
     *
     * @param count count
     */
    public synchronized void setFailAfterCreate(int count) {
        this.failAfterCreate = count;
    }

    /**
     * Remaining consecutive delete failures.
     *
     * @return count
     */
    public synchronized int deleteFailures() {
        return deleteFailures;
    }

    /**
     * Sets the number of consecutive delete failures.
     *
     * @param count count
     */
    public synchronized void setDeleteFailures(int count) {
        this.deleteFailures = count;
    }

    @Override
    public synchronized PodDeployInfo deploy(Map<String, Object> podSpec) {
        deployedSpecs.add(new LinkedHashMap<>(podSpec));
        if (deployFailures > 0) {
            deployFailures -= 1;
            throw new DeployFailed("simulated deploy failure");
        }
        String namespace = PyCompat.truthy(podSpec.get("namespace"))
                ? PyCompat.str(podSpec.get("namespace")) : defaultNamespace;
        String podName = PyCompat.truthy(podSpec.get("pod_name")) ? PyCompat.str(podSpec.get("pod_name"))
                : "agentserver";
        String podId = podName + "-" + K8s.randomSuffix(8);
        ipCounter += 1;
        String podIp = "10.42." + (ipCounter / 250) + "." + (ipCounter % 250 + 1);
        Map<String, String> labels = K8s.userLabels(podSpec.get("pod_labels"));
        labels.put(Models.POD_LABEL_KEY, Models.POD_LABEL_VALUE);
        labels.put("app", podId);
        pods.put(List.of(namespace, podId), new PodInfo(podId, namespace, "Running", true, podIp, labels, ""));
        if (failAfterCreate > 0) {
            failAfterCreate -= 1;
            unreadyPods.add(podId);
            DeployFailed exc = new DeployFailed(
                    "simulated: pod " + podId + " created but never Ready within timeout");
            exc.setPodId(podId);
            exc.setNamespace(namespace);
            throw exc;
        }
        return new PodDeployInfo(podId, namespace, podIp);
    }

    @Override
    public synchronized String delete(String podId, String namespace) {
        if (deleteFailures > 0) {
            deleteFailures -= 1;
            throw new DeployFailed("simulated delete failure: " + podId);
        }
        pods.remove(List.of(namespace, podId));
        deleted.add(podId);
        return podId;
    }

    @Override
    public Optional<PodInfo> getPod(String podId, String namespace) {
        PodInfo info = pods.get(List.of(namespace, podId));
        return info == null ? Optional.empty() : Optional.of(effective(info));
    }

    @Override
    public List<PodInfo> listPods(String namespace, String labelSelector) {
        List<Map.Entry<List<String>, PodInfo>> snapshot;
        synchronized (pods) {
            snapshot = new ArrayList<>(pods.entrySet());
        }
        List<PodInfo> out = new ArrayList<>();
        for (Map.Entry<List<String>, PodInfo> entry : snapshot) {
            if (entry.getKey().get(0).equals(namespace)
                    && K8s.matchesSelector(entry.getValue().labels(), labelSelector)) {
                out.add(effective(entry.getValue()));
            }
        }
        return out;
    }

    /** Overlays the programmable state (unready / dead). */
    private PodInfo effective(PodInfo info) {
        if (deadPods.contains(info.podId())) {
            return new PodInfo(info.podId(), info.namespace(), "Failed", false, info.podIp(), info.labels(),
                    info.reason());
        }
        if (unreadyPods.contains(info.podId())) {
            return new PodInfo(info.podId(), info.namespace(), info.phase(), false, info.podIp(), info.labels(),
                    info.reason());
        }
        return info;
    }

    /**
     * In-process probe: healthy unless the Pod IP is in {@link #unhealthyPods}. The timeout is accepted but
     * unused (no HTTP here; the signature matches the base contract).
     *
     * @param podIp Pod IP
     * @param ssePort SSE port
     * @param healthPath health path
     * @param timeout ignored
     * @return true when healthy
     */
    @Override
    public boolean probeHealth(String podIp, int ssePort, String healthPath, double timeout) {
        return !unhealthyPods.contains(podIp);
    }
}
