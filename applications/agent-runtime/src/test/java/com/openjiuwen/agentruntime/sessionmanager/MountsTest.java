/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.Fixtures.list;
import static com.openjiuwen.agentruntime.Fixtures.map;
import static com.openjiuwen.agentruntime.Fixtures.maps;
import static com.openjiuwen.agentruntime.Fixtures.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.Mounts;
import com.openjiuwen.runtime.foundation.configcontract.Mounts.AgentMounts;

/**
 * Port of agent_runtime/tests/session_manager/test_mounts.py: canonical forms of the mount families, the rejection
 * matrix, fingerprint invariants and mount_path conflict detection.
 *
 * <p>Errors surface as {@link InvalidParams} because the agent-runtime {@link Mounts} facade installs the error
 * factory, like the Python compatibility module (issue #203).
 *
 * @since 2026-12-18
 */
class MountsTest {

    // -------------------------------------------------------------- canonical forms

    @Test
    void canonicalHostPathMounts_minimal_defaultsFilled() {
        // Given / When
        List<Map<String, Object>> out = Mounts.canonicalHostPathMounts(
                list("[{'host_path': '/sys/fs/cgroup', 'mount_path': '/sys/fs/cgroup'}]"), "agent_host_path_mounts");
        // Then
        assertThat(out).isEqualTo(maps("[{'host_path': '/sys/fs/cgroup', 'mount_path': '/sys/fs/cgroup',"
                + " 'read_only': false, 'host_path_type': null}]"));
    }

    @Test
    void canonicalConfigmapMounts_defaultsAndItems_readOnlyByDefaultAndItemsSortedByKey() {
        // Given / When
        List<Map<String, Object>> out = Mounts.canonicalConfigmapMounts(
                list("[{'config_map_name': 'box-cm', 'mount_path': '/etc/box'}]"), "agent_configmap_mounts");
        // Then: ConfigMap is read-only by default (old SDK ConfigMapMount semantics); sub_path/items default None
        assertThat(out).isEqualTo(maps("[{'config_map_name': 'box-cm', 'mount_path': '/etc/box',"
                + " 'sub_path': null, 'items': null, 'read_only': true}]"));

        List<Map<String, Object>> out2 = Mounts.canonicalConfigmapMounts(
                list("[{'config_map_name': 'box-cm', 'mount_path': '/etc/box/policy.yaml',"
                        + " 'sub_path': 'policy.yaml', 'read_only': false,"
                        + " 'items': [{'path': 'p.yaml', 'key': 'k2'}, {'path': 'a.yaml', 'key': 'k1'}]}]"),
                "agent_configmap_mounts");
        assertThat(out2.get(0).get("sub_path")).isEqualTo("policy.yaml");
        assertThat(out2.get(0).get("read_only")).isEqualTo(false);
        // sorted by key
        assertThat(out2.get(0).get("items"))
                .isEqualTo(maps("[{'key': 'k1', 'path': 'a.yaml'}, {'key': 'k2', 'path': 'p.yaml'}]"));
    }

    @Test
    void canonicalPvcMounts_minimal_writableByDefault() {
        // Given / When
        List<Map<String, Object>> out = Mounts.canonicalPvcMounts(
                list("[{'claim_name': 'data-pvc', 'mount_path': '/data'}]"), "agent_pvc_mounts");
        // Then: PVC is writable by default
        assertThat(out).isEqualTo(maps("[{'claim_name': 'data-pvc', 'mount_path': '/data', 'read_only': false}]"));
    }

    @Test
    void canonicalNfsMounts_sameShapeAsPvc_pathDefaultsToNone() {
        // Given / When
        List<Map<String, Object>> out = Mounts.canonicalNfsMounts(
                list("[{'server': '10.0.0.1', 'path': '/jiuwenclaw', 'mount_path': '/root/.jiuwenswarm'}]"),
                "agent_nfs_mounts");
        // Then: NFS mirrors PVC: server/path volume source + mount_path/read_only
        assertThat(out).isEqualTo(maps("[{'server': '10.0.0.1', 'path': '/jiuwenclaw',"
                + " 'mount_path': '/root/.jiuwenswarm', 'read_only': false}]"));
        List<Map<String, Object>> out2 = Mounts.canonicalNfsMounts(
                list("[{'server': 'nfs.svc', 'mount_path': '/data'}]"), "w");
        assertThat(out2).isEqualTo(maps("[{'server': 'nfs.svc', 'path': null, 'mount_path': '/data',"
                + " 'read_only': false}]"));
    }

    @Test
    void canonicalCsiMounts_attributesSortedAndReadOnlyDefault() {
        // Given / When
        List<Map<String, Object>> out = Mounts.canonicalCsiMounts(
                list("[{'driver': 'csi.spiffe.io', 'mount_path': '/run/secrets/workload-api',"
                        + " 'volume_attributes': {'b': '2', 'a': '1'}}]"),
                "agent_csi_mounts");
        // Then: driver required, volume_attributes keys sorted, read_only defaults to False
        assertThat(out).isEqualTo(maps("[{'driver': 'csi.spiffe.io', 'volume_attributes': {'a': '1', 'b': '2'},"
                + " 'mount_path': '/run/secrets/workload-api', 'read_only': false}]"));
        assertThat(List.<Object>copyOf(((Map<?, ?>) out.get(0).get("volume_attributes")).keySet()))
                .containsExactly("a", "b");
        List<Map<String, Object>> out2 = Mounts.canonicalCsiMounts(
                list("[{'driver': 'csi.spiffe.io', 'mount_path': '/x', 'read_only': true}]"), "w");
        assertThat(out2).isEqualTo(maps("[{'driver': 'csi.spiffe.io', 'volume_attributes': null,"
                + " 'mount_path': '/x', 'read_only': true}]"));
    }

    @Test
    void canonicalPvcMounts_unordered_sortedByMountPath() {
        // Given: mount order has no meaning
        // When
        List<Map<String, Object>> out = Mounts.canonicalPvcMounts(
                list("[{'claim_name': 'b', 'mount_path': '/b'}, {'claim_name': 'a', 'mount_path': '/a'}]"),
                "agent_pvc_mounts");
        // Then
        assertThat(out).extracting(m -> m.get("mount_path")).containsExactly("/a", "/b");
    }

    @Test
    void canonicalHostPathMounts_explicitDefaults_equalOmitted() {
        // Given / When
        List<Map<String, Object>> omitted = Mounts.canonicalHostPathMounts(
                list("[{'host_path': '/h', 'mount_path': '/m'}]"), "w");
        List<Map<String, Object>> explicit = Mounts.canonicalHostPathMounts(
                list("[{'host_path': '/h', 'mount_path': '/m', 'read_only': false, 'host_path_type': null}]"), "w");
        // Then
        assertThat(omitted).isEqualTo(explicit);
    }

    // -------------------------------------------------------------- rejection matrix

    static Stream<Arguments> mountRejections() {
        return Stream.of(
                Arguments.of("host_path_mounts", "{'host_path': 'rel/path', 'mount_path': '/m'}",
                        "absolute host_path"),
                Arguments.of("host_path_mounts", "{'host_path': '/h', 'mount_path': 'm'}", "absolute mount_path"),
                Arguments.of("host_path_mounts", "{'host_path': '/h', 'mount_path': '/m', 'ro': true}",
                        "unknown keys"),
                Arguments.of("host_path_mounts", "{'host_path': '/h', 'mount_path': '/m', 'host_path_type': 'Dir'}",
                        "host_path_type"),
                Arguments.of("configmap_mounts", "{'config_map_name': 'Bad_Name', 'mount_path': '/m'}",
                        "resource name"),
                Arguments.of("configmap_mounts", "{'config_map_name': 'cm', 'mount_path': 'm'}",
                        "absolute mount_path"),
                Arguments.of("configmap_mounts", "{'config_map_name': 'cm', 'mount_path': '/m', 'sub_path': '/abs'}",
                        "relative path"),
                Arguments.of("configmap_mounts",
                        "{'config_map_name': 'cm', 'mount_path': '/m', 'items': [{'key': 'k', 'file': 'p'}]}",
                        "exactly"),
                Arguments.of("configmap_mounts",
                        "{'config_map_name': 'cm', 'mount_path': '/m', 'items': [{'key': '', 'path': 'p'}]}",
                        "non-empty string"),
                Arguments.of("pvc_mounts", "{'claim_name': '', 'mount_path': '/m'}", "resource name"),
                Arguments.of("pvc_mounts", "{'claim_name': 'p', 'mount_path': '/m', 'mode': 'rw'}", "unknown keys"),
                Arguments.of("nfs_mounts", "{'server': '', 'mount_path': '/m'}", "server"),
                Arguments.of("nfs_mounts", "{'mount_path': '/m'}", "server"),
                Arguments.of("nfs_mounts", "{'server': 's', 'path': 1, 'mount_path': '/m'}", "path"),
                Arguments.of("nfs_mounts", "{'server': 's', 'mount_path': 'rel'}", "absolute mount_path"),
                Arguments.of("nfs_mounts", "{'server': 's', 'mount_path': '/m', 'extra': 1}", "unknown keys"),
                Arguments.of("csi_mounts", "{'mount_path': '/m'}", "driver"),
                Arguments.of("csi_mounts", "{'driver': '', 'mount_path': '/m'}", "driver"),
                Arguments.of("csi_mounts", "{'driver': 'csi.spiffe.io', 'mount_path': 'rel'}", "absolute mount_path"),
                Arguments.of("csi_mounts", "{'driver': 'csi.spiffe.io', 'mount_path': '/m', 'ro': true}",
                        "unknown keys"),
                Arguments.of("csi_mounts",
                        "{'driver': 'csi.spiffe.io', 'mount_path': '/m', 'volume_attributes': {'a': 1}}",
                        "volume_attributes"));
    }

    @ParameterizedTest
    @MethodSource("mountRejections")
    void canonicalMounts_badItem_rejectedWithInvalidParams(String kind, String item, String match) {
        // Given
        Map<String, BiFunction<Object, String, List<Map<String, Object>>>> fns = Map.of(
                "host_path_mounts", Mounts::canonicalHostPathMounts,
                "configmap_mounts", Mounts::canonicalConfigmapMounts,
                "pvc_mounts", Mounts::canonicalPvcMounts,
                "nfs_mounts", Mounts::canonicalNfsMounts,
                "csi_mounts", Mounts::canonicalCsiMounts);
        // When / Then
        assertThatThrownBy(() -> fns.get(kind).apply(List.of(map(item)), "agent_" + kind))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining(match);
    }

    @Test
    void canonicalPvcMounts_nonList_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> Mounts.canonicalPvcMounts(map("{'claim_name': 'p'}"), "agent_pvc_mounts"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("must be a list");
    }

    // -------------------------------------------------------------- conflict detection

    @Test
    void findMountPathConflicts_sameMountPathAcrossFamilies_detected() {
        // Given
        List<Map<String, Object>> hp = maps("[{'host_path': '/h', 'mount_path': '/etc/cfg', 'read_only': false,"
                + " 'host_path_type': null}]");
        List<Map<String, Object>> cm = maps("[{'config_map_name': 'cm', 'mount_path': '/etc/cfg', 'sub_path': null,"
                + " 'items': null, 'read_only': true}]");
        // When / Then
        assertThat(Mounts.findMountPathConflicts(List.of(Map.entry("hp", hp), Map.entry("cm", cm)))).isPresent();
        List<Map<String, Object>> cm2 = List.of(with(cm.get(0), "mount_path", "/etc/other"));
        assertThat(Mounts.findMountPathConflicts(List.of(Map.entry("hp", hp), Map.entry("cm", cm2)))).isEmpty();
        // NFS mount lists take part in the same per-container duplicate check
        List<Map<String, Object>> nfs = maps("[{'server': 's', 'path': null, 'mount_path': '/data',"
                + " 'read_only': false}]");
        List<Map<String, Object>> hpData = List.of(with(hp.get(0), "mount_path", "/data"));
        assertThat(Mounts.findMountPathConflicts(List.of(Map.entry("hp", hpData), Map.entry("nfs", nfs))))
                .isPresent();
        assertThat(Mounts.findMountPathConflicts(List.of(Map.entry("nfs", nfs)))).isEmpty();
    }

    @Test
    void validateAgentMounts_strictAndNone_canonicalOrRejected() {
        // Given / When
        AgentMounts none = Mounts.validateAgentMounts(null, null, null, null);
        // Then
        assertThat(none).isEqualTo(new AgentMounts(null, null, null, null));
        AgentMounts out = Mounts.validateAgentMounts(
                list("[{'host_path': '/h', 'mount_path': '/m'}]"),
                list("[{'config_map_name': 'cm', 'mount_path': '/cfg'}]"),
                list("[{'claim_name': 'pvc', 'mount_path': '/vol'}]"),
                list("[{'server': 's', 'mount_path': '/nfs'}]"));
        assertThat(out.hostPath().get(0).get("host_path")).isEqualTo("/h");
        assertThat(out.configMap().get(0).get("config_map_name")).isEqualTo("cm");
        assertThat(out.pvc().get(0).get("claim_name")).isEqualTo("pvc");
        assertThat(out.nfs().get(0).get("server")).isEqualTo("s");
        // mount_path colliding with an NFS mount -> 400
        assertThatThrownBy(() -> Mounts.validateAgentMounts(
                list("[{'host_path': '/h', 'mount_path': '/data'}]"), null, null,
                list("[{'server': 's', 'mount_path': '/data'}]")))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("duplicated");
    }

    // -------------------------------------------------------------- normalisation + fingerprint

    static Stream<Arguments> tolerantInputs() {
        return Stream.of(
                Arguments.of("host_path_mounts", null, true),
                Arguments.of("host_path_mounts", list("[]"), true),
                Arguments.of("configmap_mounts", "garbage", true),
                Arguments.of("pvc_mounts", list("[{}]"), true),
                Arguments.of("pvc_mounts", list("[{'claim_name': 'p', 'mount_path': '/v'}, 'bad']"), false),
                Arguments.of("csi_mounts", "garbage", true),
                Arguments.of("csi_mounts", list("[{}]"), true));
    }

    @ParameterizedTest
    @MethodSource("tolerantInputs")
    void normalizeMounts_badInput_toleratedAndBadItemsDropped(String kind, Object value, boolean expectNone) {
        // Given / When
        List<Map<String, Object>> out = Mounts.normalizeMounts(value, kind);
        // Then
        if (expectNone) {
            assertThat(out).isNull();
        } else {
            // bad items are dropped, valid ones are kept in canonical form
            assertThat(out).isEqualTo(maps("[{'claim_name': 'p', 'mount_path': '/v', 'read_only': false}]"));
        }
    }

    @Test
    void deployVer_agentMounts_emptyEqualsOmittedOrderIrrelevantChangeIsClassA() {
        // Given: no mounts / empty lists give the same fingerprint
        Map<String, Object> base = map("{'name': 'agent', 'image': 'i:1'}");
        Template empty = template(with(base, "host_path_mounts", list("[]"), "configmap_mounts", list("[]"),
                "pvc_mounts", list("[]"), "csi_mounts", list("[]")));
        assertThat(empty.deployVer()).isEqualTo(template(with(base)).deployVer());

        // reordering gives the same fingerprint
        Template reordered = template(with(base,
                "pvc_mounts", list("[{'claim_name': 'b', 'mount_path': '/b'}, {'claim_name': 'a', 'mount_path': '/a'}]"),
                "configmap_mounts", list("[{'config_map_name': 'cm', 'mount_path': '/cfg'}]")));
        Template ordered = template(with(base,
                "pvc_mounts", list("[{'claim_name': 'a', 'mount_path': '/a'}, {'claim_name': 'b', 'mount_path': '/b'}]"),
                "configmap_mounts", list("[{'config_map_name': 'cm', 'mount_path': '/cfg', 'read_only': true,"
                        + " 'sub_path': null, 'items': null}]")));
        assertThat(reordered.deployVer()).isEqualTo(ordered.deployVer());

        // a mount change is a class A change (fingerprint changes)
        Template changed = template(with(base,
                "configmap_mounts", list("[{'config_map_name': 'cm2', 'mount_path': '/cfg'}]")));
        assertThat(changed.deployVer()).isNotEqualTo(ordered.deployVer());

        // CSI family: non-empty takes part in the fingerprint (empty lists are dropped by the projection,
        // aligned with the hashes stored before the feature shipped)
        Template withCsi = template(with(base,
                "csi_mounts", list("[{'driver': 'csi.spiffe.io', 'mount_path': '/run/secrets/workload-api'}]")));
        assertThat(withCsi.deployVer()).isNotEqualTo(ordered.deployVer());
    }

    private static Template template(Map<String, Object> mainContainer) {
        return Template.fromKwargs(Map.of("template_id", "t", "main_container", mainContainer));
    }
}
