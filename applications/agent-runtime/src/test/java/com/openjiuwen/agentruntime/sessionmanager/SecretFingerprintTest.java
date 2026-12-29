/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agentruntime.SpecFields;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.resourcemanager.Orchestrator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of tests/session_manager/test_secret_fingerprint.py: secret volume upgrade (old pod hash), SM/RM
 * fingerprint consistency and the DB JSON column round trip.
 *
 * @since 2026-12-18
 */
class SecretFingerprintTest {
    private static Template template(Map<String, Object> mainContainer, List<Map<String, Object>> sidecars,
            List<Map<String, Object>> initSidecars) {
        Map<String, Object> kwargs = new HashMap<>();
        kwargs.put("template_id", "t");
        kwargs.put("main_container", mainContainer);
        kwargs.put("sidecars", sidecars);
        kwargs.put("init_sidecars", initSidecars);
        return Template.fromKwargs(kwargs);
    }

    private static Map<String, Object> agentMain() {
        return new LinkedHashMap<>(Map.of("image", "agent:1"));
    }

    @SuppressWarnings("unchecked")
    private static <T> T deepCopy(T value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(e.getKey(), deepCopy(e.getValue()));
            }
            return (T) out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(deepCopy(item));
            }
            return (T) out;
        }
        return value;
    }

    @ParameterizedTest
    @ValueSource(strings = {"main", "sidecar"})
    @SuppressWarnings("unchecked")
    void deployVer_secretEmptyItems_matchesOmittedAndNull(String role) {
        // Given equivalent wire configurations: items omitted / null / []
        List<Map<String, Object>> containers = new ArrayList<>();
        List<String> versions = new ArrayList<>();
        List<Map<String, Object>> extras = new ArrayList<>();
        extras.add(Map.of());
        Map<String, Object> nullItems = new HashMap<>();
        nullItems.put("items", null);
        extras.add(nullItems);
        extras.add(Map.of("items", List.of()));
        for (Map<String, Object> extra : extras) {
            Map<String, Object> secret = new LinkedHashMap<>(Map.of("secretName", "shared-ca"));
            secret.putAll(extra);
            Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(
                    List.of(Map.of("name", "ca", "secret", secret)), "volumes");
            Map<String, Object> spec = ContainerSpec.parseContainerSpec(Map.of(
                    "container_id", "c", "name", "probe", "image", "agent:1",
                    "volumeMounts", List.of(Map.of("name", "ca", "mountPath", "/etc/ca"))), "container", role);
            // When
            Map<String, Object> container = ContainerSpec.buildCanonical(spec, volumes, "container", role);
            Template t = "main".equals(role)
                    ? template(container, null, null)
                    : template(agentMain(), List.of(container), null);
            containers.add(container);
            versions.add(t.deployVer());
            // Then SM and RM fingerprints agree
            assertThat(t.deployVer()).isEqualTo(Orchestrator.deployVer(t.deploySubset()));
        }
        // Then all three are the same canonical container and the same version
        assertThat(containers.get(1)).isEqualTo(containers.get(0));
        assertThat(containers.get(2)).isEqualTo(containers.get(0));
        List<Map<String, Object>> secretMounts = (List<Map<String, Object>>) containers.get(0).get("secret_mounts");
        assertThat(secretMounts.get(0)).containsEntry("items", null);
        assertThat(versions).containsOnly(versions.get(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void deployVer_noSecret_preservesPreUpgradePodHash(boolean withSidecar) {
        // Given
        List<Map<String, Object>> sidecars = withSidecar
                ? List.of(new LinkedHashMap<>(Map.of("name", "box", "image", "box:1"))) : null;
        Template t = template(agentMain(), sidecars, null);
        Map<String, Object> current = t.deploySubset();
        Map<String, Object> before = deepCopy(current);
        Map<String, Object> legacy = deepCopy(current);
        List<Map<String, Object>> legacyContainers = new ArrayList<>();
        legacyContainers.add((Map<String, Object>) legacy.get("main_container"));
        if (legacy.get("sidecars") != null) {
            legacyContainers.addAll((List<Map<String, Object>>) legacy.get("sidecars"));
        }
        for (Map<String, Object> container : legacyContainers) {
            container.remove("secret_mounts");
            // 2026-12 initContainer keys (restart_policy / probe command) are default keys filled after the
            // upgrade: an old pod_spec_json does not carry them, so the legacy simulation strips them too.
            container.remove("restart_policy");
            Object probe = container.get("readiness_probe");
            if (probe instanceof Map) {
                ((Map<String, Object>) probe).remove("command");
            }
            // Same for the 2026-12 CSI mount family.
            container.remove("csi_mounts");
        }
        if (Map.of().equals(legacy.get("pod_labels"))) {
            legacy.put("pod_labels", null);
        }
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String k : SpecFields.DEPLOY_VER_FIELDS) {
            projected.put(k, legacy.get(k));
        }
        // When
        String persistedHash = Util.fingerprint(projected);
        // Then
        assertThat(t.deployVer()).isEqualTo(persistedHash);
        assertThat(Orchestrator.deployVer(legacy)).isEqualTo(persistedHash);
        assertThat(Orchestrator.deployVer(current)).isEqualTo(persistedHash);
        assertThat(current).isEqualTo(before);
    }

    @Test
    void deployVer_initSidecarsAbsent_matchesPreInitContainerHash() {
        // Given
        Template t = template(agentMain(), null, null);
        Map<String, Object> subset = t.deploySubset();
        Map<String, Object> withoutKey = new LinkedHashMap<>(subset);
        withoutKey.remove("init_sidecars");
        // When / Then: a None top-level value is filtered by the fingerprint == key absent
        assertThat(t.deployVer()).isEqualTo(Orchestrator.deployVer(withoutKey));
        assertThat(Orchestrator.deployVer(subset)).isEqualTo(Orchestrator.deployVer(withoutKey));

        // Given an init sidecar (exec probe + restartPolicy)
        Map<String, Object> init = initSidecar("spire-helper");
        Map<String, Object> withInit = deepCopy(subset);
        withInit.put("init_sidecars", List.of(init));
        Template configured = template(agentMain(), null, List.of(deepCopy(init)));
        // Then the fingerprint changes (class-A sunset) and SM/RM agree
        assertThat(t.deployVer()).isNotEqualTo(configured.deployVer());
        assertThat(Orchestrator.deployVer(withInit)).isEqualTo(configured.deployVer());
        // The init list order = k8s initContainers start order: reordering must change the fingerprint
        List<Map<String, Object>> two = new ArrayList<>();
        two.add(deepCopy(init));
        Map<String, Object> second = deepCopy(init);
        second.put("name", "spire-helper-2");
        two.add(second);
        List<Map<String, Object>> reversed = new ArrayList<>(two);
        Collections.reverse(reversed);
        assertThat(template(agentMain(), null, two).deployVer())
                .isNotEqualTo(template(agentMain(), null, reversed).deployVer());
    }

    private static Map<String, Object> initSidecar(String name) {
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("cpu_request", null);
        resources.put("memory_request", null);
        resources.put("cpu_limit", null);
        resources.put("memory_limit", null);
        Map<String, Object> secctx = new LinkedHashMap<>();
        secctx.put("run_as_user", null);
        secctx.put("run_as_group", null);
        secctx.put("privileged", false);
        secctx.put("capabilities_add", List.of());
        secctx.put("capabilities_drop", List.of());
        secctx.put("seccomp_unconfined", false);
        secctx.put("apparmor_unconfined", false);
        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put("probe_type", "exec");
        probe.put("path", null);
        probe.put("initial_delay", 5);
        probe.put("period", 10);
        probe.put("timeout", 3);
        probe.put("command", List.of("test", "-S", "/s"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("image", "helper:1");
        out.put("image_pull_policy", "IfNotPresent");
        out.put("command", null);
        out.put("args", null);
        out.put("ports", null);
        out.put("env", Map.of());
        out.put("env_from", null);
        out.put("resources", resources);
        out.put("host_path_mounts", List.of());
        out.put("configmap_mounts", List.of());
        out.put("secret_mounts", List.of());
        out.put("pvc_mounts", List.of());
        out.put("nfs_mounts", List.of());
        out.put("empty_dir_mounts", List.of());
        out.put("security_context", secctx);
        out.put("readiness_probe", probe);
        out.put("restart_policy", "Always");
        return out;
    }

    @ParameterizedTest
    @ValueSource(strings = {"main", "sidecar"})
    void deployVer_secretReference_changesVersionButItemOrderDoesNot(String target) {
        // Given
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("secret_name", "shared-ca");
        mount.put("mount_path", "/etc/ca");
        mount.put("items", List.of(Map.of("key", "root", "path", "root.pem"),
                Map.of("key", "issuer", "path", "issuer.pem")));
        Template original = secretTemplate(target, List.of(mount));
        // When / Then
        assertThat(original.deployVer()).isEqualTo(Orchestrator.deployVer(original.deploySubset()));
        assertThat(original.deployVer()).isNotEqualTo(secretTemplate(target, List.of()).deployVer());
        Map<String, Object> reordered = new LinkedHashMap<>(mount);
        reordered.put("items", List.of(Map.of("key", "issuer", "path", "issuer.pem"),
                Map.of("key", "root", "path", "root.pem")));
        assertThat(secretTemplate(target, List.of(reordered)).deployVer()).isEqualTo(original.deployVer());
        List<Map<String, Object>> changes = List.of(
                Map.of("secret_name", "other-ca"),
                Map.of("mount_path", "/etc/other"),
                Map.of("items", List.of(Map.of("key", "new-root", "path", "root.pem"))),
                Map.of("sub_path", "root.pem"));
        for (Map<String, Object> change : changes) {
            Map<String, Object> changed = new LinkedHashMap<>(mount);
            changed.putAll(change);
            assertThat(secretTemplate(target, List.of(changed)).deployVer()).isNotEqualTo(original.deployVer());
        }
    }

    private static Template secretTemplate(String target, List<Map<String, Object>> value) {
        Map<String, Object> main = agentMain();
        Map<String, Object> side = new LinkedHashMap<>(Map.of("name", "box", "image", "box:1"));
        ("main".equals(target) ? main : side).put("secret_mounts", value);
        return template(main, List.of(side), null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildCanonical_secretVolume_survivesDatabaseColumnRoundTrip() {
        // Given
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(List.of(Map.of("name", "ca",
                "secret", Map.of("secretName", "shared-ca",
                        "items", List.of(Map.of("key", "ca.crt", "path", "ca.pem"))))), "volumes");
        Map<String, Object> spec = ContainerSpec.parseContainerSpec(Map.of("container_id", "c", "image", "agent:1",
                "volumeMounts", List.of(Map.of("name", "ca", "mountPath", "/etc/ca")),
                "env", List.of(Map.of("name", "SSL_CERT_FILE", "value", "/etc/ca/ca.pem"))), "container", "main");
        Map<String, Object> expected = ContainerSpec.buildCanonical(spec, volumes, "container", "main");
        Map<String, Object> row = ContainerSpec.containerRowFromSpec(spec);
        // When
        Map<String, Object> restored = ContainerSpec.buildCanonical(
                ContainerSpec.containerSpecFromRow(row).orElseThrow(),
                ContainerSpec.volumesFromColumn(ContainerSpec.volumesToColumn(volumes)), "container", "main");
        // Then
        assertThat(restored).isEqualTo(expected);
        List<Map<String, Object>> secretMounts = (List<Map<String, Object>>) restored.get("secret_mounts");
        assertThat(secretMounts.get(0)).containsEntry("secret_name", "shared-ca");
    }
}
