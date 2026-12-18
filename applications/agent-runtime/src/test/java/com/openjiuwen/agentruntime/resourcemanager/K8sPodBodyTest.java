/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agentruntime.DeployFailed;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.LinkMtls;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.MTLSDeploymentIdentity;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.EnvFromSource;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.KeyToPath;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.SecretVolumeSource;
import io.fabric8.kubernetes.api.model.SecurityContext;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Port of agent_runtime tests/resource_manager/test_k8s_pod_body.py.
 *
 * <p>Unified container rendering of {@link RealK8sPodClient#buildPodBody} (single-container golden assertions plus
 * full sidecar rendering). Python records the SDK constructor kwargs; this port inspects the fabric8 model objects.
 * A Python {@code None} list/map field corresponds to an absent or empty fabric8 collection (fabric8 omits empty
 * collections on the wire, the Python client omits {@code None}).
 */
class K8sPodBodyTest {

    /** Canonical jiuwenbox full sample (rendering baseline). */
    private static Map<String, Object> jiuwenbox() {
        return map(
                "name", "jiuwenbox",
                "image", "jiuwenbox-amd64:0.0.1",
                "ports", List.of(map("name", null, "container_port", 8321)),
                "env", map("JIUWENBOX_LISTEN", "tcp://0.0.0.0:8321",
                        "JIUWENBOX_POLICY_PATH", "/app/configs/enterprise-policy.yaml"),
                "resources", map("cpu_request", "100m", "memory_request", null, "cpu_limit", null,
                        "memory_limit", "1Gi"),
                "security_context", map("run_as_user", null, "run_as_group", null, "privileged", true,
                        "capabilities_add", List.of("NET_ADMIN", "SYS_ADMIN"), "capabilities_drop", List.of(),
                        "seccomp_unconfined", true, "apparmor_unconfined", true),
                "host_path_mounts", List.of(map("host_path", "/sys/fs/cgroup", "mount_path", "/sys/fs/cgroup")),
                "readiness_probe", map("probe_type", "tcp", "path", "/health", "initial_delay", 10, "period", 5,
                        "timeout", 3));
    }

    private static Map<String, Object> main(Object... overrides) {
        Map<String, Object> main = map(
                "name", "agent",
                "image", "agentserver:1.0",
                "ports", List.of(map("name", "sse", "container_port", 8086)),
                "env", map("AGENT_HTTP_ENABLED", "true"),
                "nfs_mounts", List.of(map("server", "nfs.example", "path", "/export", "mount_path", "/data",
                        "read_only", false)),
                "readiness_probe", map("probe_type", "http", "path", "/health", "initial_delay", 5, "period", 5,
                        "timeout", null));
        main.putAll(map(overrides));
        return main;
    }

    private static Map<String, Object> baseSpec(Object... overrides) {
        Map<String, Object> spec = map("main_container", main(), "namespace", "default");
        spec.putAll(map(overrides));
        return spec;
    }

    private static RealK8sPodClient client() {
        return client("default", new LinkMTLSConfig(LinkMTLSMode.OFF), Map.of());
    }

    private static RealK8sPodClient client(String namespace, LinkMTLSConfig link, Map<String, String> env) {
        return new RealK8sPodClient(null, namespace, link, K8s.HEALTH_PROBE_TIMEOUT, env::get);
    }

    private static LinkMTLSConfig enforce(String secret) {
        return new LinkMTLSConfig(LinkMTLSMode.ENFORCE, null, null, null, null,
                new MTLSDeploymentIdentity("deployment", "binding", 1), secret,
                LinkMtls.DEFAULT_HEADLESS_SERVICE, LinkMtls.DEFAULT_CLUSTER_DOMAIN, LinkMtls.DEFAULT_MOUNT_DIR);
    }

    private static Pod build(Map<String, Object> spec) {
        return client().buildPodBody("pod-1", spec);
    }

    // -------------------------------------------------------------- single-container golden assertions

    @Test
    void buildPodBody_withoutSidecars_unchangedShape() {
        // Given / When: no sidecars
        Pod pod = build(baseSpec());
        ObjectMeta meta = pod.getMetadata();
        PodSpec spec = pod.getSpec();
        // Then: exactly one container, no annotations, volumes only nfs (as historically)
        assertThat(meta.getAnnotations()).isNullOrEmpty();
        assertThat(spec.getContainers()).extracting(Container::getName).containsExactly("agent");
        assertThat(names(spec.getVolumes())).containsExactly("nfs-agent-0-0");
        assertThat(spec.getRestartPolicy()).isEqualTo("Always");
        assertThat(spec.getHostname()).isNull();
        assertThat(spec.getSubdomain()).isNull();
        Container main = spec.getContainers().get(0);
        assertThat(main.getReadinessProbe().getHttpGet().getPath()).isEqualTo("/health");
        assertThat(main.getReadinessProbe().getHttpGet().getPort().getIntVal()).isEqualTo(8086);
        assertThat(main.getPorts()).extracting(ContainerPort::getContainerPort).containsExactly(8086);
    }

    @Test
    void buildPodBody_legacyFlatSpec_throwsDeployFailed() {
        // Given: an old flat cache without main_container
        Map<String, Object> spec = map("agent_image", "x:1", "namespace", "default");
        // When / Then
        assertThatThrownBy(() -> build(spec)).isInstanceOf(DeployFailed.class)
                .hasMessageContaining("no main_container");
    }

    @Test
    void buildPodBody_emptyNamespace_fallsBackToDefaultNamespace() {
        // Given: a renderer whose default namespace is the runtime's own
        RealK8sPodClient own = client("runtime-own-ns", new LinkMTLSConfig(LinkMTLSMode.OFF), Map.of());
        // When / Then: "" inherits the default, an explicit namespace still wins
        assertThat(own.buildPodBody("pod-1", baseSpec("namespace", "")).getMetadata().getNamespace())
                .isEqualTo("runtime-own-ns");
        assertThat(own.buildPodBody("pod-2", baseSpec("namespace", "pinned-ns")).getMetadata().getNamespace())
                .isEqualTo("pinned-ns");
    }

    // -------------------------------------------------------------- sidecar rendering

    @Test
    void buildPodBody_fullSidecar_rendersEverything() {
        // Given
        Pod pod = build(baseSpec("sidecars", List.of(jiuwenbox())));
        PodSpec spec = pod.getSpec();
        // Then: two containers
        assertThat(spec.getContainers()).extracting(Container::getName).containsExactly("agent", "jiuwenbox");
        Container box = spec.getContainers().get(1);
        assertThat(box.getImage()).isEqualTo("jiuwenbox-amd64:0.0.1");
        assertThat(box.getImagePullPolicy()).isEqualTo("IfNotPresent");
        // declarative unnamed port
        assertThat(box.getPorts()).hasSize(1);
        assertThat(box.getPorts().get(0).getName()).isNull();
        assertThat(box.getPorts().get(0).getContainerPort()).isEqualTo(8321);
        // env entries
        assertThat(envMap(box)).containsOnly(Map.entry("JIUWENBOX_LISTEN", "tcp://0.0.0.0:8321"),
                Map.entry("JIUWENBOX_POLICY_PATH", "/app/configs/enterprise-policy.yaml"));
        // security context: privileged + caps + seccomp unconfined
        SecurityContext sec = box.getSecurityContext();
        assertThat(sec.getPrivileged()).isTrue();
        assertThat(sec.getCapabilities().getAdd()).containsExactly("NET_ADMIN", "SYS_ADMIN");
        assertThat(sec.getSeccompProfile().getType()).isEqualTo("Unconfined");
        // apparmor goes into a Pod annotation (not the security context)
        assertThat(pod.getMetadata().getAnnotations()).containsExactly(
                Map.entry("container.apparmor.security.beta.kubernetes.io/jiuwenbox", "unconfined"));
        // tcp readiness probe
        assertThat(box.getReadinessProbe().getTcpSocket().getPort().getIntVal()).isEqualTo(8321);
        assertThat(box.getReadinessProbe().getHttpGet()).isNull();
        assertThat(box.getReadinessProbe().getInitialDelaySeconds()).isEqualTo(10);
        assertThat(box.getReadinessProbe().getPeriodSeconds()).isEqualTo(5);
        assertThat(box.getReadinessProbe().getTimeoutSeconds()).isEqualTo(3);
        // own resource quota
        assertThat(box.getResources().getRequests()).containsExactly(Map.entry("cpu", new Quantity("100m")));
        assertThat(box.getResources().getLimits()).containsExactly(Map.entry("memory", new Quantity("1Gi")));
        // hostPath volume: Pod volume + container mount, hp- prefix with double index
        assertThat(names(spec.getVolumes())).contains("hp-jiuwenbox-0-0", "nfs-agent-0-0");
        Volume hp = volume(spec, "hp-jiuwenbox-0-0");
        assertThat(hp.getHostPath().getPath()).isEqualTo("/sys/fs/cgroup");
        assertThat(hp.getHostPath().getType()).isNull();
        VolumeMount mount = box.getVolumeMounts().get(0);
        assertThat(mount.getName()).isEqualTo("hp-jiuwenbox-0-0");
        assertThat(mount.getMountPath()).isEqualTo("/sys/fs/cgroup");
        assertThat(mount.getReadOnly()).isFalse();
        assertThat(mount.getSubPath()).isNull();
        assertThat(spec.getRestartPolicy()).isEqualTo("Always");
    }

    @Test
    void buildPodBody_initSidecarWithoutRestartPolicy_rendersAlways() {
        // Given: stored template rows carry restart_policy = None
        Map<String, Object> sc = with(jiuwenbox(), "restart_policy", null);
        // When
        PodSpec spec = build(baseSpec("init_sidecars", List.of(sc))).getSpec();
        // Then: init containers only in initContainers, defaulted to Always, probe rendered as usual
        assertThat(spec.getInitContainers()).extracting(Container::getName).containsExactly("jiuwenbox");
        assertThat(spec.getContainers()).extracting(Container::getName).containsExactly("agent");
        Container init = spec.getInitContainers().get(0);
        assertThat(init.getRestartPolicy()).isEqualTo("Always");
        assertThat(init.getReadinessProbe().getTcpSocket().getPort().getIntVal()).isEqualTo(8321);
        // regular containers never carry restartPolicy
        assertThat(spec.getContainers().get(0).getRestartPolicy()).isNull();
    }

    @Test
    void buildPodBody_initSidecarExplicitAlways_passedThrough() {
        // Given
        Map<String, Object> sc = with(jiuwenbox(), "restart_policy", "Always");
        // When
        Container init = build(baseSpec("init_sidecars", List.of(sc))).getSpec().getInitContainers().get(0);
        // Then
        assertThat(init.getRestartPolicy()).isEqualTo("Always");
    }

    @Test
    void buildPodBody_sidecarHttpReadiness_rendersHttpGet() {
        // Given
        Map<String, Object> sc = with(jiuwenbox(), "readiness_probe", map("probe_type", "http",
                "path", "/box/health", "initial_delay", 5, "period", 10, "timeout", 3));
        // When
        Container box = build(baseSpec("sidecars", List.of(sc))).getSpec().getContainers().get(1);
        // Then
        assertThat(box.getReadinessProbe().getHttpGet().getPath()).isEqualTo("/box/health");
        assertThat(box.getReadinessProbe().getHttpGet().getPort().getIntVal()).isEqualTo(8321);
    }

    @Test
    void buildPodBody_sidecarWithoutPort_noPortsNoProbeNoSecurityContext() {
        // Given: a pure background container
        Map<String, Object> sc = map("name", "logtail", "image", "logtail:1");
        // When
        Container box = build(baseSpec("sidecars", List.of(sc))).getSpec().getContainers().get(1);
        // Then
        assertThat(box.getPorts()).isNullOrEmpty();
        assertThat(box.getReadinessProbe()).isNull();
        assertThat(box.getSecurityContext()).isNull();
    }

    @Test
    void buildPodBody_sidecarPortConflict_throwsDeployFailed() {
        // Given: a dirty cache that bypassed SM validation (sidecar port equals the main port)
        Map<String, Object> spec = baseSpec("sidecars",
                List.of(with(jiuwenbox(), "ports", List.of(map("name", null, "container_port", 8086)))));
        // When / Then
        assertThatThrownBy(() -> build(spec)).isInstanceOf(DeployFailed.class)
                .hasMessageContaining("containers invalid");
    }

    @Test
    void buildPodBody_corruptCachedSidecars_skipped() {
        // Given
        Map<String, Object> spec = baseSpec("sidecars", List.of(map("garbage", 1), jiuwenbox()));
        // When
        Pod pod = build(spec);
        // Then
        assertThat(pod.getSpec().getContainers()).extracting(Container::getName).containsExactly("agent", "jiuwenbox");
    }

    // -------------------------------------------------------------- volume name rules

    @Test
    void buildPodBody_mainContainerMounts_rendersAllFamilies() {
        // Given
        Map<String, Object> main = main(
                "nfs_mounts", List.of(map("server", "nfs.example", "path", "/export", "mount_path", "/nfs",
                        "read_only", false)),
                "host_path_mounts", List.of(map("host_path", "/host/cfg", "mount_path", "/etc/host")),
                "configmap_mounts", List.of(map("config_map_name", "agent-cm", "mount_path", "/etc/agent/config.yaml",
                        "sub_path", "config.yaml", "items", List.of(map("key", "k1", "path", "config.yaml")))),
                "pvc_mounts", List.of(map("claim_name", "agent-data", "mount_path", "/data")));
        // When
        PodSpec spec = build(baseSpec("main_container", main)).getSpec();
        // Then
        assertThat(names(spec.getVolumes()))
                .containsExactlyInAnyOrder("nfs-agent-0-0", "cm-agent-0-0", "hp-agent-0-0", "pvc-agent-0-0");
        Volume cm = volume(spec, "cm-agent-0-0");
        assertThat(cm.getConfigMap().getName()).isEqualTo("agent-cm");
        assertThat(cm.getConfigMap().getItems()).extracting(KeyToPath::getKey, KeyToPath::getPath)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("k1", "config.yaml"));
        assertThat(volume(spec, "hp-agent-0-0").getHostPath().getPath()).isEqualTo("/host/cfg");
        assertThat(volume(spec, "hp-agent-0-0").getHostPath().getType()).isNull();
        assertThat(volume(spec, "pvc-agent-0-0").getPersistentVolumeClaim().getClaimName()).isEqualTo("agent-data");
        assertThat(volume(spec, "pvc-agent-0-0").getPersistentVolumeClaim().getReadOnly()).isFalse();
        Map<String, VolumeMount> mounts = mountsByPath(spec.getContainers().get(0));
        assertThat(mounts).containsOnlyKeys("/nfs", "/etc/host", "/etc/agent/config.yaml", "/data");
        VolumeMount cmMount = mounts.get("/etc/agent/config.yaml");
        assertThat(cmMount.getName()).isEqualTo("cm-agent-0-0");
        assertThat(cmMount.getSubPath()).isEqualTo("config.yaml");
        assertThat(cmMount.getReadOnly()).isTrue();
        assertThat(mounts.get("/etc/host").getReadOnly()).isFalse();
    }

    @Test
    void buildPodBody_sidecarConfigmapAndPvc_rendered() {
        // Given
        Map<String, Object> sc = with(with(jiuwenbox(),
                "configmap_mounts", List.of(map("config_map_name", "box-policy",
                        "mount_path", "/etc/jiuwenbox/policy.yaml", "sub_path", "policy.yaml"))),
                "pvc_mounts", List.of(map("claim_name", "box-data", "mount_path", "/var/lib/box")));
        // When
        PodSpec spec = build(baseSpec("sidecars", List.of(sc))).getSpec();
        // Then
        assertThat(names(spec.getVolumes())).contains("cm-jiuwenbox-0-0", "hp-jiuwenbox-0-0");
        Volume cm = volume(spec, "cm-jiuwenbox-0-0");
        assertThat(cm.getConfigMap().getName()).isEqualTo("box-policy");
        assertThat(cm.getConfigMap().getItems()).isNullOrEmpty();
        Map<String, VolumeMount> mounts = mountsByPath(spec.getContainers().get(1));
        assertThat(mounts.get("/etc/jiuwenbox/policy.yaml").getSubPath()).isEqualTo("policy.yaml");
        assertThat(mounts.get("/var/lib/box").getName()).isEqualTo("pvc-jiuwenbox-0-0");
    }

    @ParameterizedTest
    @MethodSource("hostPathNameCases")
    void hostPathVolumeName_rules_dns1123(String name, int idx, int mountIdx, String expected) {
        // When
        String out = K8s.hostPathVolumeName(name, idx, mountIdx);
        // Then
        assertThat(out).isEqualTo(expected).hasSizeLessThanOrEqualTo(63).isLowerCase();
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> hostPathNameCases() {
        return Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("jiuwenbox", 0, 0, "hp-jiuwenbox-0-0"),
                // upper case sanitised
                org.junit.jupiter.params.provider.Arguments.of("JiuwenBox", 1, 2, "hp-jiuwenbox-1-2"),
                // truncated so the whole name is 63
                org.junit.jupiter.params.provider.Arguments.of("a".repeat(80), 0, 0, "hp-" + "a".repeat(56) + "-0-0"),
                // empty name falls back to c{idx}, still with the double index
                org.junit.jupiter.params.provider.Arguments.of("", 3, 0, "hp-c3-3-0"));
    }

    // ---------------------------------------------- main securityContext / node_name

    @Test
    void buildPodBody_mainSecurityContext_renderedLikeSidecars() {
        // Given / When: run_as_user + run_as_group
        SecurityContext sec = mainOf(build(baseSpec("main_container",
                main("security_context", map("run_as_user", 1000, "run_as_group", 1000))))).getSecurityContext();
        // Then
        assertThat(sec.getRunAsUser()).isEqualTo(1000L);
        assertThat(sec.getRunAsGroup()).isEqualTo(1000L);
        assertThat(sec.getPrivileged()).isNull();
        assertThat(sec.getCapabilities()).isNull();
        assertThat(sec.getSeccompProfile()).isNull();

        // user only, no group: partial rendering (the other keys stay unset)
        sec = mainOf(build(baseSpec("main_container", main("security_context", map("run_as_user", 1000)))))
                .getSecurityContext();
        assertThat(sec.getRunAsUser()).isEqualTo(1000L);
        assertThat(sec.getRunAsGroup()).isNull();

        // privileged/caps/seccomp: the main container renders like a sidecar
        sec = mainOf(build(baseSpec("main_container", main("security_context", map("privileged", true,
                "capabilities_add", List.of("SYS_ADMIN"), "seccomp_unconfined", true))))).getSecurityContext();
        assertThat(sec.getPrivileged()).isTrue();
        assertThat(sec.getCapabilities().getAdd()).containsExactly("SYS_ADMIN");
        assertThat(sec.getCapabilities().getDrop()).isNullOrEmpty();
        assertThat(sec.getSeccompProfile().getType()).isEqualTo("Unconfined");

        // default: no security context at all (image default)
        assertThat(mainOf(build(baseSpec())).getSecurityContext()).isNull();
    }

    @Test
    void buildPodBody_nodeName_passedThroughOrNone() {
        // Given / When / Then
        assertThat(build(baseSpec("node_name", "ecs-38b3-0001")).getSpec().getNodeName()).isEqualTo("ecs-38b3-0001");
        assertThat(build(baseSpec()).getSpec().getNodeName()).isNull();
        assertThat(build(baseSpec("node_name", "")).getSpec().getNodeName()).isNull();
    }

    // -------------------------------------------------------------- PVC same-claim dedupe

    private static Map<String, Object> specWithPvcs(List<Map<String, Object>> mainPvc,
            List<Map<String, Object>> scPvc) {
        Map<String, Object> main = main(
                "nfs_mounts", List.of(map("server", "nfs.example", "path", "/export", "mount_path", "/nfs",
                        "read_only", false)),
                "pvc_mounts", mainPvc);
        return baseSpec("main_container", main, "sidecars", List.of(with(jiuwenbox(), "pvc_mounts", scPvc)));
    }

    @Test
    void buildPodBody_pvcSameClaim_sharedAcrossContainers() {
        // Given
        Map<String, Object> spec = specWithPvcs(
                List.of(map("claim_name", "shared-data", "mount_path", "/data")),
                List.of(map("claim_name", "shared-data", "mount_path", "/var/lib/box")));
        // When
        PodSpec ps = build(spec).getSpec();
        // Then: one volume per claim, first seen = main container (idx 0)
        List<Volume> pvc = ps.getVolumes().stream().filter(v -> v.getPersistentVolumeClaim() != null).toList();
        assertThat(pvc).hasSize(1);
        assertThat(pvc.get(0).getName()).isEqualTo("pvc-agent-0-0");
        assertThat(pvc.get(0).getPersistentVolumeClaim().getClaimName()).isEqualTo("shared-data");
        assertThat(pvc.get(0).getPersistentVolumeClaim().getReadOnly()).isFalse();
        assertThat(names(ps.getVolumes())).doesNotContain("pvc-jiuwenbox-0-0");
        assertThat(mountsByPath(ps.getContainers().get(0)).get("/data").getName()).isEqualTo("pvc-agent-0-0");
        assertThat(mountsByPath(ps.getContainers().get(1)).get("/var/lib/box").getName()).isEqualTo("pvc-agent-0-0");
    }

    @Test
    void buildPodBody_pvcDifferentClaims_notDeduped() {
        // Given
        Map<String, Object> spec = specWithPvcs(
                List.of(map("claim_name", "agent-data", "mount_path", "/data")),
                List.of(map("claim_name", "box-data", "mount_path", "/var/lib/box")));
        // When
        PodSpec ps = build(spec).getSpec();
        // Then
        assertThat(names(ps.getVolumes())).contains("pvc-agent-0-0", "pvc-jiuwenbox-0-0");
        assertThat(mountsByPath(ps.getContainers().get(1)).get("/var/lib/box").getName())
                .isEqualTo("pvc-jiuwenbox-0-0");
    }

    @Test
    void buildPodBody_pvcSharedClaimReadOnly_firstWinsMountKeepsOwn() {
        // Given: the volume-level read_only comes from the first container (main renders first)
        Map<String, Object> spec = specWithPvcs(
                List.of(map("claim_name", "shared-data", "mount_path", "/data", "read_only", true)),
                List.of(map("claim_name", "shared-data", "mount_path", "/var/lib/box", "read_only", false)));
        // When
        PodSpec ps = build(spec).getSpec();
        // Then
        Volume pvc = ps.getVolumes().stream().filter(v -> v.getPersistentVolumeClaim() != null).findFirst()
                .orElseThrow();
        assertThat(pvc.getPersistentVolumeClaim().getReadOnly()).isTrue();
        assertThat(mountsByPath(ps.getContainers().get(0)).get("/data").getReadOnly()).isTrue();
        assertThat(mountsByPath(ps.getContainers().get(1)).get("/var/lib/box").getReadOnly()).isFalse();
    }

    // -------------------------------------------------------------- CSI volumes

    private static Map<String, Object> specWithCsi(List<Map<String, Object>> mainCsi,
            List<Map<String, Object>> scCsi) {
        return baseSpec("main_container", main("csi_mounts", mainCsi),
                "sidecars", List.of(with(jiuwenbox(), "csi_mounts", scCsi)));
    }

    private static Map<String, Object> spireMount() {
        return map("driver", "csi.spiffe.io", "volume_attributes", null,
                "mount_path", "/run/secrets/workload-api", "read_only", true);
    }

    @Test
    void buildPodBody_csiVolume_fieldsPassedThrough() {
        // Given
        PodSpec ps = build(specWithCsi(List.of(spireMount()), List.of())).getSpec();
        // Then
        List<Volume> csi = ps.getVolumes().stream().filter(v -> v.getCsi() != null).toList();
        assertThat(csi).hasSize(1);
        assertThat(csi.get(0).getName()).isEqualTo("csi-agent-0-0");
        assertThat(csi.get(0).getCsi().getDriver()).isEqualTo("csi.spiffe.io");
        assertThat(csi.get(0).getCsi().getReadOnly()).isTrue();
        assertThat(csi.get(0).getCsi().getVolumeAttributes()).isNullOrEmpty();
        VolumeMount mount = mountsByPath(ps.getContainers().get(0)).get("/run/secrets/workload-api");
        assertThat(mount.getName()).isEqualTo("csi-agent-0-0");
        assertThat(mount.getReadOnly()).isTrue();
    }

    @Test
    void buildPodBody_csiSameSource_sharedAcrossContainers() {
        // Given: SPIRE workload API socket volume mounted by main and sidecar
        PodSpec ps = build(specWithCsi(List.of(spireMount()),
                List.of(with(spireMount(), "mount_path", "/box/spire")))).getSpec();
        // Then
        List<Volume> csi = ps.getVolumes().stream().filter(v -> v.getCsi() != null).toList();
        assertThat(csi).hasSize(1);
        assertThat(csi.get(0).getName()).isEqualTo("csi-agent-0-0");
        assertThat(names(ps.getVolumes())).doesNotContain("csi-jiuwenbox-0-0");
        assertThat(mountsByPath(ps.getContainers().get(1)).get("/box/spire").getName()).isEqualTo("csi-agent-0-0");
    }

    @Test
    void buildPodBody_csiDifferentAttributes_notDeduped() {
        // Given
        PodSpec ps = build(specWithCsi(List.of(spireMount()),
                List.of(map("driver", "csi.spiffe.io", "volume_attributes", map("audience", "box"),
                        "mount_path", "/box/spire", "read_only", true)))).getSpec();
        // Then
        assertThat(names(ps.getVolumes())).contains("csi-agent-0-0", "csi-jiuwenbox-0-0");
        assertThat(volume(ps, "csi-jiuwenbox-0-0").getCsi().getVolumeAttributes())
                .containsExactly(Map.entry("audience", "box"));
    }

    // -------------------------------------------------------------- envFrom rendering

    @Test
    void buildPodBody_mainEnvFrom_fieldsPassedThrough() {
        // Given
        Map<String, Object> spec = baseSpec("main_container", main("env_from", List.of(
                map("prefix", "DB_", "secret_ref", map("name", "agent-secret", "optional", true)),
                map("config_map_ref", map("name", "agent-cm", "optional", false)))));
        // When
        List<EnvFromSource> envFrom = mainOf(build(spec)).getEnvFrom();
        // Then
        assertThat(envFrom).hasSize(2);
        assertThat(envFrom.get(0).getPrefix()).isEqualTo("DB_");
        assertThat(envFrom.get(0).getSecretRef().getName()).isEqualTo("agent-secret");
        assertThat(envFrom.get(0).getSecretRef().getOptional()).isTrue();
        assertThat(envFrom.get(1).getPrefix()).isNull();
        assertThat(envFrom.get(1).getConfigMapRef().getName()).isEqualTo("agent-cm");
        assertThat(envFrom.get(1).getConfigMapRef().getOptional()).isFalse();
    }

    @Test
    void buildPodBody_mainEnvFromAbsent_none() {
        // Given / When / Then: no envFrom, identical to the historical rendering
        assertThat(mainOf(build(baseSpec())).getEnvFrom()).isNullOrEmpty();
    }

    @Test
    void buildPodBody_sidecarEnvFrom_rendered_mainUnaffected() {
        // Given
        Map<String, Object> box = with(jiuwenbox(), "env_from", List.of(map("secret_ref", map("name", "box-secret"))));
        // When
        Pod pod = build(baseSpec("sidecars", List.of(box)));
        // Then
        EnvFromSource source = pod.getSpec().getContainers().get(1).getEnvFrom().get(0);
        assertThat(source.getPrefix()).isNull();
        assertThat(source.getSecretRef().getName()).isEqualTo("box-secret");
        assertThat(source.getSecretRef().getOptional()).isFalse();
        assertThat(mainOf(pod).getEnvFrom()).isNullOrEmpty();
    }

    @Test
    void renderEnvFrom_corruptCache_badEntriesSkipped() {
        // Given / When / Then: non-dict / both refs / empty name are skipped; all bad -> none
        assertThat(K8s.renderEnvFrom(null)).isEmpty();
        assertThat(K8s.renderEnvFrom(List.of())).isEmpty();
        List<EnvFromSource> out = K8s.renderEnvFrom(Arrays.asList(
                42,
                map("secret_ref", map("name", "s"), "config_map_ref", map("name", "c")),
                map("secret_ref", map("name", "")),
                map("secret_ref", map("name", "ok"))));
        assertThat(out).hasSize(1);
        assertThat(out.get(0).getSecretRef().getName()).isEqualTo("ok");
        assertThat(out.get(0).getSecretRef().getOptional()).isFalse();
        assertThat(K8s.renderEnvFrom(List.of(map("secret_ref", map("name", ""))))).isEmpty();
    }

    // ---------------------------------------------- command/args (Pod-level fsGroup)

    @Test
    void buildPodBody_commandArgs_mainAndSidecar() {
        // Given / When
        Container main = mainOf(build(baseSpec("main_container",
                main("command", List.of("/bin/agent"), "args", List.of("--port", "8086")))));
        // Then
        assertThat(main.getCommand()).containsExactly("/bin/agent");
        assertThat(main.getArgs()).containsExactly("--port", "8086");
        // default: keys not set (image entrypoint applies)
        Container plain = mainOf(build(baseSpec()));
        assertThat(plain.getCommand()).isNullOrEmpty();
        assertThat(plain.getArgs()).isNullOrEmpty();
        // sidecars too
        Map<String, Object> sc = with(with(jiuwenbox(), "command", List.of("/bin/box")), "args", List.of("--box-flag"));
        Container box = build(baseSpec("sidecars", List.of(sc))).getSpec().getContainers().get(1);
        assertThat(box.getCommand()).containsExactly("/bin/box");
        assertThat(box.getArgs()).containsExactly("--box-flag");
    }

    @Test
    void buildPodBody_podFsGroup_rendered() {
        // Given / When / Then
        PodSpec spec = build(baseSpec("fs_group", 2000)).getSpec();
        assertThat(spec.getSecurityContext().getFsGroup()).isEqualTo(2000L);
        assertThat(spec.getSecurityContext().getRunAsUser()).isNull();
        // default: not set
        assertThat(build(baseSpec()).getSpec().getSecurityContext()).isNull();
    }

    @Test
    void buildPodBody_podLabels_mergedSystemKeysWin() {
        // Given
        Map<String, Object> spec = baseSpec("pod_labels", map("team", "platform", "app", "should-not-win",
                Models.POD_LABEL_KEY, "should-not-win"));
        // When
        Map<String, String> labels = client().buildPodBody("pod-xyz", spec).getMetadata().getLabels();
        // Then
        assertThat(labels).containsEntry("team", "platform").containsEntry("app", "pod-xyz")
                .containsEntry(Models.POD_LABEL_KEY, Models.POD_LABEL_VALUE);
        // default: only the two system keys
        assertThat(client().buildPodBody("pod-abc", baseSpec()).getMetadata().getLabels()).containsExactly(
                Map.entry(Models.POD_LABEL_KEY, Models.POD_LABEL_VALUE), Map.entry("app", "pod-abc"));
    }

    @Test
    void buildPodBody_nfsSameShare_sharedAcrossContainers() {
        // Given
        Map<String, Object> sc = with(jiuwenbox(), "nfs_mounts", List.of(map("server", "nfs.example",
                "path", "/export", "mount_path", "/var/lib/box", "read_only", true)));
        // When
        PodSpec ps = build(baseSpec("sidecars", List.of(sc))).getSpec();
        // Then
        List<Volume> nfs = ps.getVolumes().stream().filter(v -> v.getNfs() != null).toList();
        assertThat(nfs).hasSize(1);
        assertThat(nfs.get(0).getName()).isEqualTo("nfs-agent-0-0");
        assertThat(nfs.get(0).getNfs().getServer()).isEqualTo("nfs.example");
        assertThat(nfs.get(0).getNfs().getPath()).isEqualTo("/export");
        assertThat(nfs.get(0).getNfs().getReadOnly()).isNull();
        VolumeMount boxMount = mountsByPath(ps.getContainers().get(1)).get("/var/lib/box");
        assertThat(boxMount.getName()).isEqualTo("nfs-agent-0-0");
        assertThat(boxMount.getReadOnly()).isTrue();
    }

    // -------------------------------------------------------------- shared volumes across containers

    private static List<Volume> prefixVolumes(Pod pod, String prefix) {
        return pod.getSpec().getVolumes().stream().filter(v -> v.getName().startsWith(prefix + "-")).toList();
    }

    @Test
    void buildPodBody_sharedHostPath_dedupedAcrossContainers() {
        // Given: main and sidecar mount the same hostPath (same path+type)
        List<Map<String, Object>> shared = List.of(map("host_path", "/root/chenhui/jiuwenclaw",
                "mount_path", "/app/jiuwenswarm", "read_only", false, "host_path_type", "Directory"));
        Map<String, Object> spec = baseSpec("main_container", main("host_path_mounts", shared),
                "sidecars", List.of(with(jiuwenbox(), "host_path_mounts", shared)));
        // When
        Pod pod = build(spec);
        // Then
        List<Volume> hp = prefixVolumes(pod, "hp");
        assertThat(hp).hasSize(1);
        String volName = hp.get(0).getName();
        assertThat(hp.get(0).getHostPath().getPath()).isEqualTo("/root/chenhui/jiuwenclaw");
        assertThat(hp.get(0).getHostPath().getType()).isEqualTo("Directory");
        for (Container container : pod.getSpec().getContainers()) {
            assertThat(container.getVolumeMounts().stream().filter(m -> volName.equals(m.getName())).count())
                    .as(container.getName()).isEqualTo(1L);
        }
    }

    @Test
    void buildPodBody_hostPathDifferentType_notShared() {
        // Given: same path, different host_path_type -> different volume definitions
        Map<String, Object> spec = baseSpec(
                "main_container", main("host_path_mounts", List.of(map("host_path", "/data", "mount_path", "/a",
                        "read_only", false, "host_path_type", "Directory"))),
                "sidecars", List.of(with(jiuwenbox(), "host_path_mounts", List.of(map("host_path", "/data",
                        "mount_path", "/b", "read_only", false, "host_path_type", null)))));
        // When / Then
        assertThat(prefixVolumes(build(spec), "hp")).hasSize(2);
    }

    @Test
    void buildPodBody_sharedConfigMap_dedupedOnlyWithSameItems() {
        // Given
        List<Map<String, Object>> cm = List.of(map("config_map_name", "app-config", "mount_path", "/etc/app",
                "read_only", true, "sub_path", null, "items", List.of(map("key", "a", "path", "a"))));
        Map<String, Object> spec = baseSpec("main_container", main("configmap_mounts", cm),
                "sidecars", List.of(with(jiuwenbox(), "configmap_mounts", cm)));
        // When / Then
        assertThat(prefixVolumes(build(spec), "cm")).hasSize(1);

        // Given: same name, different items
        Map<String, Object> scDiff = with(jiuwenbox(), "configmap_mounts", List.of(map("config_map_name",
                "app-config", "mount_path", "/etc/app2", "read_only", true, "sub_path", null,
                "items", List.of(map("key", "b", "path", "b")))));
        Map<String, Object> spec2 = baseSpec("main_container", main("configmap_mounts", cm),
                "sidecars", List.of(scDiff));
        // When / Then
        assertThat(prefixVolumes(client().buildPodBody("pod-2", spec2), "cm")).hasSize(2);
    }

    @Test
    void buildPodBody_secretCaForMainAndSidecar_oneSharedReadOnlyVolume() {
        // Given
        Map<String, Object> ca = map("secret_name", "shared-ca-secret", "mount_path", "/etc/jiuwen-ca",
                "items", List.of(map("key", "ca-bundle.pem", "path", "ca-bundle.pem")));
        Map<String, Object> main = main("secret_mounts", List.of(ca),
                "env", map("SSL_CERT_FILE", "/etc/jiuwen-ca/ca-bundle.pem"));
        Map<String, Object> sidecar = with(jiuwenbox(), "secret_mounts",
                List.of(with(ca, "mount_path", "/etc/box-ca")));
        // When
        Pod pod = build(baseSpec("main_container", main, "sidecars", List.of(sidecar)));
        // Then
        List<Volume> volumes = prefixVolumes(pod, "sec");
        assertThat(volumes).hasSize(1);
        SecretVolumeSource source = volumes.get(0).getSecret();
        assertThat(source.getSecretName()).isEqualTo("shared-ca-secret");
        assertThat(source.getItems()).extracting(KeyToPath::getKey, KeyToPath::getPath)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("ca-bundle.pem", "ca-bundle.pem"));
        List<String> paths = List.of("/etc/jiuwen-ca", "/etc/box-ca");
        for (int i = 0; i < 2; i++) {
            VolumeMount mount = mountsByPath(pod.getSpec().getContainers().get(i)).get(paths.get(i));
            assertThat(mount.getName()).isEqualTo(volumes.get(0).getName());
            assertThat(mount.getReadOnly()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"omitted", "null", "empty"})
    void buildPodBody_secretEmptyItems_sharedUnfilteredVolume(String variant) {
        // Given
        Map<String, Object> mount = map("secret_name", "shared-ca", "mount_path", "/etc/ca");
        if ("null".equals(variant)) {
            mount.put("items", null);
        } else if ("empty".equals(variant)) {
            mount.put("items", List.of());
        }
        Map<String, Object> spec = baseSpec("main_container", main("secret_mounts", List.of(mount)),
                "sidecars", List.of(with(jiuwenbox(), "secret_mounts", List.of(mount))));
        // When
        Pod pod = build(spec);
        // Then
        List<Volume> volumes = prefixVolumes(pod, "sec");
        assertThat(volumes).hasSize(1);
        assertThat(volumes.get(0).getSecret().getSecretName()).isEqualTo("shared-ca");
        assertThat(volumes.get(0).getSecret().getItems()).isNullOrEmpty();
        assertThat(volumes.get(0).getSecret().getDefaultMode()).isNull();
        for (Container container : pod.getSpec().getContainers()) {
            VolumeMount mounted = mountsByPath(container).get("/etc/ca");
            assertThat(mounted.getName()).isEqualTo(volumes.get(0).getName());
            assertThat(mounted.getReadOnly()).isTrue();
        }
    }

    // -------------------------------------------------------------- link mTLS enforce

    @Test
    void buildPodBody_enforceWithoutAgentserverSecret_throwsBeforeCreate() {
        // Given
        RealK8sPodClient client = client("default", enforce(""), Map.of());
        // When / Then
        assertThatThrownBy(() -> client.buildPodBody("pod-1", baseSpec())).isInstanceOf(DeployFailed.class)
                .hasMessageContaining("AgentServer certificate Secret");
    }

    @Test
    void buildPodBody_enforce_mountsSecretOnlyIntoMainContainer() {
        // Given
        LinkMTLSConfig link = new LinkMTLSConfig(LinkMTLSMode.ENFORCE, null, null, null, null,
                new MTLSDeploymentIdentity("deployment-1", "binding-1", 2), "agentserver-link-tls",
                LinkMtls.DEFAULT_HEADLESS_SERVICE, LinkMtls.DEFAULT_CLUSTER_DOMAIN, LinkMtls.DEFAULT_MOUNT_DIR);
        RealK8sPodClient client = client("default", link, Map.of());
        Map<String, Object> spec = baseSpec("main_container", main("security_context", map("run_as_user", 0)),
                "sidecars", List.of(jiuwenbox()));
        // When
        PodSpec ps = client.buildPodBody("pod-1", spec).getSpec();
        // Then
        assertThat(ps.getContainers()).hasSize(2);
        Container main = ps.getContainers().get(0);
        Container sidecar = ps.getContainers().get(1);
        assertThat(ps.getSubdomain()).isEqualTo("jiuwenswarm-agentserver");
        assertThat(ps.getHostname()).isEqualTo("pod-1");
        assertThat(main.getReadinessProbe().getTcpSocket().getPort().getIntVal()).isEqualTo(8086);
        assertThat(main.getReadinessProbe().getHttpGet()).isNull();
        Map<String, String> env = envMap(main);
        assertThat(env.get("JIUWENSWARM_LINK_MTLS_MODE")).isEqualTo("enforce");
        assertThat(env.get("JIUWENSWARM_LINK_MTLS_PROFILE")).endsWith("/profile.json");
        assertThat(env.get("JIUWENSWARM_LINK_MTLS_CERT_FILE")).endsWith("/tls.crt");
        Volume secret = ps.getVolumes().stream().filter(v -> v.getSecret() != null).findFirst().orElseThrow();
        assertThat(secret.getSecret().getSecretName()).isEqualTo("agentserver-link-tls");
        assertThat(secret.getSecret().getDefaultMode()).isEqualTo(0400);
        assertThat(main.getVolumeMounts()).extracting(VolumeMount::getName).contains("jiuwenswarm-link-mtls");
        assertThat(sidecar.getVolumeMounts()).extracting(VolumeMount::getName)
                .doesNotContain("jiuwenswarm-link-mtls");
        assertThat(ps.getInitContainers()).isNullOrEmpty();

        // several AgentServers of the binding receive the SAME AgentServer role material from the runtime, not the
        // runtime's own private key or a per-Pod identity
        PodSpec second = client.buildPodBody("pod-2", spec).getSpec();
        Map<String, String> secondEnv = envMap(second.getContainers().get(0));
        assertThat(secondEnv.get("JIUWENSWARM_LINK_MTLS_PROFILE")).isEqualTo(env.get("JIUWENSWARM_LINK_MTLS_PROFILE"));
        assertThat(second.getVolumes()).anyMatch(v -> v.getSecret() != null
                && "agentserver-link-tls".equals(v.getSecret().getSecretName()));
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL,false", "NULL,true", "1000,false", "1000,true"}, nullValues = "NULL")
    void buildPodBody_privateMaterialHelpers_preserveImageUidAndUnrelatedVolumes(Integer uid, boolean syncSidecar) {
        // Given
        Map<String, String> env = syncSidecar ? Map.of("AGENT_RUNTIME_LINK_MTLS_SYNC_SIDECAR", "on") : Map.of();
        RealK8sPodClient client = client("default", enforce("agentserver-link-tls"), env);
        Map<String, Object> spec = baseSpec("main_container", main("security_context", map("run_as_user", uid)),
                "sidecars", List.of(jiuwenbox()));
        // When
        PodSpec ps = client.buildPodBody("pod-1", spec).getSpec();
        // Then
        Container main = ps.getContainers().get(0);
        Container box = ps.getContainers().get(1);
        List<Container> helpers = ps.getContainers().subList(2, ps.getContainers().size());
        assertThat(helpers).extracting(Container::getName)
                .containsExactlyElementsOf(syncSidecar ? List.of("link-material-sync") : List.of());
        Container init = ps.getInitContainers().get(0);
        // do not invent a Pod fsGroup/chown
        assertThat(ps.getSecurityContext()).isNull();
        List<Container> trusted = new ArrayList<>(helpers);
        trusted.add(0, init);
        for (Container helper : trusted) {
            assertThat(helper.getImage()).isEqualTo(main.getImage());
            assertThat(helper.getSecurityContext().getRunAsUser()).isEqualTo(uid == null ? null : uid.longValue());
            assertThat(helper.getSecurityContext().getAllowPrivilegeEscalation()).isFalse();
            assertThat(helper.getVolumeMounts()).extracting(VolumeMount::getMountPath)
                    .containsExactlyInAnyOrder("/run/link-source", "/run/link-owned");
            // never copy business credentials
            assertThat(helper.getEnv()).isNullOrEmpty();
            assertThat(helper.getEnvFrom()).isNullOrEmpty();
        }
        assertThat(init.getCommand().get(init.getCommand().size() - 1)).isEqualTo("--once");
        assertThat(main.getVolumeMounts()).noneMatch(m -> m.getName().contains("link-mtls-source"));
        assertThat(box.getVolumeMounts()).noneMatch(m -> m.getName().contains("link-mtls"));
        Map<String, String> mainEnv = envMap(main);
        assertThat(mainEnv.get("JIUWENSWARM_LINK_MTLS_PROFILE")).endsWith("/private/identity/profile.json");
        assertThat(mainEnv.get("JIUWENSWARM_LINK_MTLS_KEY_FILE")).endsWith("/private/identity/tls.key");
        VolumeMount tlsMount = main.getVolumeMounts().stream()
                .filter(m -> "jiuwenswarm-link-mtls".equals(m.getName())).findFirst().orElseThrow();
        assertThat(tlsMount.getReadOnly()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"link-material-sync", "link-material-init"})
    void buildPodBody_materialHelperNameCollision_rejected(String name) {
        // Given
        RealK8sPodClient client = client("default", enforce("tls"), Map.of());
        // When / Then
        assertThatThrownBy(() -> client.buildPodBody("pod-1", baseSpec("main_container", main("name", name))))
                .isInstanceOf(DeployFailed.class).hasMessageContaining("reserved");
    }

    // -------------------------------------------------------------- helpers

    private static Container mainOf(Pod pod) {
        return pod.getSpec().getContainers().get(0);
    }

    private static List<String> names(List<Volume> volumes) {
        return volumes.stream().map(Volume::getName).toList();
    }

    private static Volume volume(PodSpec spec, String name) {
        return spec.getVolumes().stream().filter(v -> name.equals(v.getName())).findFirst().orElseThrow();
    }

    private static Map<String, VolumeMount> mountsByPath(Container container) {
        return container.getVolumeMounts().stream().collect(Collectors.toMap(VolumeMount::getMountPath,
                Function.identity(), (a, b) -> b, LinkedHashMap::new));
    }

    private static Map<String, String> envMap(Container container) {
        Map<String, String> out = new LinkedHashMap<>();
        for (EnvVar item : container.getEnv()) {
            out.put(item.getName(), item.getValue());
        }
        return out;
    }

    /** Mutable map allowing {@code null} values (Python dict literal). */
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    /** Python {@code dict(base, key=value)}. */
    static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        out.put(key, value);
        return out;
    }
}
