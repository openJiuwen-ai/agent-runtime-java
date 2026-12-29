/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Module-level functions of agent_runtime/resource_manager/k8s.py ({@code normalize_phase}, {@code _to_pod_info},
 * {@code _matches_selector}, {@code _scoped_volume_name}).
 *
 * <p>Port of the {@code normalize_phase} matrix of tests/integration/test_corner_cases.py plus the module helper
 * behaviour the Python code relies on.
 */
class K8sTest {

    @Test
    void normalizePhase_priorityMatrix_terminatingThenDeadReasonsThenPhase() {
        // Given / When / Then: Terminating > dead waiting reasons > phase; Pending is never dead
        assertThat(K8s.normalizePhase("Running", true, List.of())).isEqualTo("Terminating");
        assertThat(K8s.normalizePhase("Pending", false, List.of("ImagePullBackOff"))).isEqualTo("ImagePullBackOff");
        assertThat(K8s.normalizePhase("Running", false, List.of("ErrImagePull"))).isEqualTo("ErrImagePull");
        assertThat(K8s.normalizePhase("Running", false, List.of("CrashLoopBackOff"))).isEqualTo("CrashLoopBackOff");
        assertThat(K8s.normalizePhase("Pending", false, List.of("ContainerCreating"))).isEqualTo("Pending");
        assertThat(K8s.normalizePhase("Pending", false, List.of())).isEqualTo("Pending");
        assertThat(K8s.normalizePhase("", false, List.of())).isEqualTo("Unknown");
        // the first overriding reason in container order wins
        assertThat(K8s.normalizePhase("Running", false, List.of("ContainerCreating", "InvalidImageName",
                "ErrImagePull"))).isEqualTo("InvalidImageName");
    }

    @Test
    void toPodInfo_readyRunningPod_mapped() {
        // Given
        Pod pod = new PodBuilder().withNewMetadata().withName("p1").withNamespace("default").endMetadata()
                .withNewStatus().withPhase("Running").withPodIP("10.42.0.5")
                .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build();
        // When
        PodInfo info = K8s.toPodInfo(pod);
        // Then
        assertThat(info).isEqualTo(new PodInfo("p1", "default", "Running", true, "10.42.0.5", Map.of(), ""));
    }

    @Test
    void toPodInfo_waitingReasonsAndDeletion_normalisedAndJoined() {
        // Given: a Pod being deleted with two waiting containers
        Pod pod = new PodBuilder().withNewMetadata().withName("p2").withNamespace("ns")
                .withDeletionTimestamp("2026-12-18T00:00:00Z").addToLabels("app", "p2").endMetadata()
                .withNewStatus().withPhase("Pending")
                .addNewContainerStatus().withNewState().withNewWaiting().withReason("ErrImagePull").endWaiting()
                .endState().endContainerStatus()
                .addNewContainerStatus().withNewState().withNewWaiting().withReason("ContainerCreating")
                .endWaiting().endState().endContainerStatus()
                .addNewCondition().withType("Ready").withStatus("False").endCondition().endStatus().build();
        // When
        PodInfo info = K8s.toPodInfo(pod);
        // Then
        assertThat(info.phase()).isEqualTo("Terminating");
        assertThat(info.ready()).isFalse();
        assertThat(info.podIp()).isEmpty();
        assertThat(info.labels()).containsExactly(Map.entry("app", "p2"));
        assertThat(info.reason()).isEqualTo("ErrImagePull; ContainerCreating");
    }

    @Test
    void toPodInfo_noStatus_unknownNotReady() {
        // Given
        Pod pod = new PodBuilder().withNewMetadata().withName("p3").withNamespace("ns").endMetadata().build();
        // When
        PodInfo info = K8s.toPodInfo(pod);
        // Then
        assertThat(info.phase()).isEqualTo("Unknown");
        assertThat(info.ready()).isFalse();
        assertThat(info.podIp()).isEmpty();
        assertThat(info.reason()).isEmpty();
    }

    @Test
    void matchesSelector_equalityTerms_allMustMatch() {
        // Given
        Map<String, String> labels = Map.of("jiuwenswarm-component", "agentserver", "app", "p1");
        // When / Then
        assertThat(K8s.matchesSelector(labels, "")).isTrue();
        assertThat(K8s.matchesSelector(null, "")).isTrue();
        assertThat(K8s.matchesSelector(labels, "jiuwenswarm-component=agentserver")).isTrue();
        assertThat(K8s.matchesSelector(labels, " app = p1 ,jiuwenswarm-component=agentserver")).isTrue();
        assertThat(K8s.matchesSelector(labels, "app=p2")).isFalse();
        assertThat(K8s.matchesSelector(labels, "missing=")).isFalse();
        assertThat(K8s.matchesSelector(null, "app=p1")).isFalse();
    }

    @Test
    void scopedVolumeName_prefixes_sanitisedAndBounded() {
        // Given / When / Then
        assertThat(K8s.scopedVolumeName("csi", "Box_Side.Car", 2, 1)).isEqualTo("csi-box-side-car-2-1");
        assertThat(K8s.scopedVolumeName("pvc", "--x--", 0, 0)).isEqualTo("pvc-x-0-0");
        assertThat(K8s.scopedVolumeName("sec", null, 4, 0)).isEqualTo("sec-c4-4-0");
        assertThat(K8s.scopedVolumeName("nfs", "n".repeat(100), 10, 10)).hasSize(63);
    }

    @Test
    void randomSuffix_lowercaseAlphanumeric_requestedLength() {
        // Given / When / Then
        assertThat(K8s.randomSuffix(10)).matches("[a-z0-9]{10}");
        assertThat(K8s.randomSuffix()).matches("[a-z0-9]{5}");
    }
}
