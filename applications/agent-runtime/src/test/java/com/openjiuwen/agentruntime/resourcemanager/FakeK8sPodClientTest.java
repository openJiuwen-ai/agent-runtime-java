/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agentruntime.DeployFailed;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Behaviour of agent_runtime/resource_manager/k8s.py {@code FakeK8sPodClient}, the in-process cluster the Python
 * RM/SM tests (test_rm_business, test_corner_cases, test_main_lifecycle) drive: immediate Ready deploys and the
 * programmable state.
 */
class FakeK8sPodClientTest {

    private static Map<String, Object> spec(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void deploy_defaults_readyRunningWithSystemLabels() {
        // Given
        FakeK8sPodClient fake = new FakeK8sPodClient();
        // When
        PodDeployInfo first = fake.deploy(spec("pod_labels", spec("team", "a", "app", "nope")));
        PodDeployInfo second = fake.deploy(spec("namespace", "ns", "pod_name", "custom"));
        // Then
        assertThat(first.podId()).matches("agentserver-[a-z0-9]{8}");
        assertThat(first.namespace()).isEqualTo("default");
        assertThat(first.podIp()).isEqualTo("10.42.0.2");
        assertThat(first.publishedPort()).isZero();
        assertThat(second.podId()).startsWith("custom-");
        assertThat(second.namespace()).isEqualTo("ns");
        assertThat(second.podIp()).isEqualTo("10.42.0.3");
        PodInfo info = fake.getPod(first.podId(), "default").orElseThrow();
        assertThat(info.phase()).isEqualTo("Running");
        assertThat(info.ready()).isTrue();
        assertThat(info.labels()).containsExactly(Map.entry("team", "a"), Map.entry("app", first.podId()),
                Map.entry(Models.POD_LABEL_KEY, Models.POD_LABEL_VALUE));
        assertThat(fake.deployedSpecs).hasSize(2);
    }

    @Test
    void deploy_ipCounter_rollsOverEvery250() {
        // Given
        FakeK8sPodClient fake = new FakeK8sPodClient();
        PodDeployInfo last = null;
        // When
        for (int i = 0; i < 250; i++) {
            last = fake.deploy(spec());
        }
        // Then: counter 250 -> 10.42.1.1
        assertThat(last.podIp()).isEqualTo("10.42.1.1");
    }

    @Test
    void deploy_programmedFailures_consumedInOrder() {
        // Given
        FakeK8sPodClient fake = new FakeK8sPodClient();
        fake.setDeployFailures(1);
        fake.setFailAfterCreate(1);
        // When / Then: failure before create leaves nothing behind
        assertThatThrownBy(() -> fake.deploy(spec())).isInstanceOf(DeployFailed.class)
                .hasMessage("simulated deploy failure");
        assertThat(fake.pods).isEmpty();
        // created but never Ready: the Pod stays and the error carries its identity
        assertThatThrownBy(() -> fake.deploy(spec())).isInstanceOfSatisfying(DeployFailed.class, exc -> {
            assertThat(exc.podId()).isNotNull();
            assertThat(exc.namespace()).isEqualTo("default");
            assertThat(fake.getPod(exc.podId(), "default").orElseThrow().ready()).isFalse();
        });
        assertThat(fake.deploy(spec()).podId()).isNotNull();
        assertThat(fake.deployFailures()).isZero();
        assertThat(fake.failAfterCreate()).isZero();
    }

    @Test
    void delete_programmedFailuresThenIdempotent() {
        // Given
        FakeK8sPodClient fake = new FakeK8sPodClient();
        String podId = fake.deploy(spec()).podId();
        fake.setDeleteFailures(1);
        // When / Then
        assertThatThrownBy(() -> fake.delete(podId, "default")).isInstanceOf(DeployFailed.class)
                .hasMessage("simulated delete failure: " + podId);
        assertThat(fake.delete(podId, "default")).isEqualTo(podId);
        assertThat(fake.delete(podId, "default")).isEqualTo(podId);
        assertThat(fake.getPod(podId, "default")).isEmpty();
        assertThat(fake.deleted).containsExactly(podId, podId);
    }

    @Test
    void listPods_programmedStateAndSelector_deployOrder() {
        // Given
        FakeK8sPodClient fake = new FakeK8sPodClient();
        String a = fake.deploy(spec()).podId();
        String b = fake.deploy(spec()).podId();
        String c = fake.deploy(spec()).podId();
        fake.deploy(spec("namespace", "other"));
        fake.deadPods.add(a);
        fake.unreadyPods.add(b);
        // When
        List<PodInfo> pods = fake.listPods("default", Models.POD_LABEL_KEY + "=" + Models.POD_LABEL_VALUE);
        // Then: Python dict order (deploy order), dead -> Failed, unready -> not ready
        assertThat(pods).extracting(PodInfo::podId).containsExactly(a, b, c);
        assertThat(pods.get(0).phase()).isEqualTo("Failed");
        assertThat(pods.get(0).ready()).isFalse();
        assertThat(pods.get(1).phase()).isEqualTo("Running");
        assertThat(pods.get(1).ready()).isFalse();
        assertThat(pods.get(2).ready()).isTrue();
        assertThat(fake.listPods("default", "app=" + c)).extracting(PodInfo::podId).containsExactly(c);
        assertThat(fake.listPods("default", "app=sidecar")).isEmpty();
    }

    @Test
    void probeHealth_unhealthyIps_failByPodIp() {
        // Given
        FakeK8sPodClient fake = new FakeK8sPodClient();
        PodDeployInfo info = fake.deploy(spec());
        fake.unhealthyPods.add(info.podIp());
        // When / Then
        assertThat(fake.probeHealth(info.podIp(), 8086)).isFalse();
        assertThat(fake.probePodHealth(info.podId(), "default", info.podIp(), 8086, "/health")).isFalse();
        assertThat(fake.probeHealth("10.0.0.1", 8086, "/health", 0.1)).isTrue();
    }
}
