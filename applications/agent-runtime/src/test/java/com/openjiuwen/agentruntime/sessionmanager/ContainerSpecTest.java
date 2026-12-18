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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.Mounts;
import com.openjiuwen.runtime.foundation.configcontract.Containers.PodContainers;

/**
 * Port of agent_runtime/tests/session_manager/test_container_spec.py: the pure container_spec layer (wire parse
 * matrix, volume join, projection and the fingerprint-bearing assertions).
 *
 * <p>Load-bearing red lines: the main-container projection defaults equal the Template defaults (no fingerprint
 * drift); the sidecar projection equals the existing canonical output byte for byte; fused mounts equal the
 * mounts.py canonical form.
 *
 * @since 2026-12-18
 */
class ContainerSpecTest {
    private static final String MAIN = Containers.MAIN_ROLE;
    private static final String SIDECAR = Containers.SIDECAR_ROLE;

    /** Full K8s wire main container sample (same shape as the wire contract document). */
    private static final String MAIN_FULL = """
        {"container_id": "c-agent-main-1", "name": "agent", "image": "agentserver:2.1",
         "imagePullPolicy": "IfNotPresent",
         "command": ["/bin/agent", "--foreground"], "args": ["--port", "8086"],
         "ports": [{"name": "sse", "containerPort": 8086}, {"name": "http", "containerPort": 9000}],
         "env": [{"name": "AGENT_HTTP_PORT", "value": "8086"}],
         "envFrom": [{"prefix": "DB_", "secretRef": {"name": "agent-secret"}},
                     {"configMapRef": {"name": "agent-cm", "optional": true}}],
         "resources": {"requests": {"cpu": "500m", "memory": "1Gi"}, "limits": {"cpu": "2", "memory": "4Gi"}},
         "volumeMounts": [{"name": "data", "mountPath": "/var/lib/agent"}, {"name": "nfs", "mountPath": "/mnt/nfs"}],
         "securityContext": {"runAsUser": 1000, "runAsGroup": 1000},
         "readinessProbe": {"httpGet": {"path": "/api/v1/health", "port": 8086},
                            "initialDelaySeconds": 6, "periodSeconds": 7}}
        """;

    private static final String MAIN_VOLUMES = """
        [{"name": "nfs", "nfs": {"server": "10.0.0.1", "path": "/export"}},
         {"name": "data", "persistentVolumeClaim": {"claimName": "agent-data"}}]
        """;

    private static final String K8S_BOX = """
        {"container_id": "c-box-1", "name": "jiuwenbox", "image": "jiuwenbox-amd64:0.0.1",
         "ports": [{"containerPort": 8321}],
         "env": [{"name": "JIUWENBOX_LISTEN", "value": "tcp://0.0.0.0:8321"}],
         "resources": {"requests": {"cpu": "100m"}, "limits": {"memory": "1Gi"}},
         "volumeMounts": [{"name": "cgroup", "mountPath": "/sys/fs/cgroup"}],
         "securityContext": {"privileged": true, "capabilities": {"add": ["SYS_ADMIN", "NET_ADMIN"]},
                             "seccompProfile": {"type": "Unconfined"}, "appArmorProfile": {"type": "Unconfined"}},
         "readinessProbe": {"tcpSocket": {"port": 8321}, "initialDelaySeconds": 10, "periodSeconds": 5}}
        """;

    private static final String BOX_VOLUMES = """
        [{"name": "cgroup", "hostPath": {"path": "/sys/fs/cgroup"}}]
        """;

    private static Map<String, Object> parse(Object item, String where, String role) {
        return ContainerSpec.parseContainerSpec(item, where, role);
    }

    private static Map<String, Object> build(Map<String, Object> spec, Map<String, Map<String, Object>> volumes,
            String where, String role) {
        return ContainerSpec.buildCanonical(spec, volumes, where, role);
    }

    private static Map<String, Map<String, Object>> noVolumes() {
        return new LinkedHashMap<>();
    }

    // -------------------------------------------------------------- main container projection (load-bearing)

    @Test
    void buildCanonical_mainExplicitDefaults_equalOmittedAndSameDeployVer() {
        // Given: explicit defaults vs omitted keys
        Map<String, Object> minimal = map("{'name': 'agent', 'image': 'img:1'}");
        Map<String, Object> explicit = build(parse(map("{'container_id': 'c', 'image': 'img:1'}"), "c", MAIN),
                noVolumes(), "c", MAIN);
        Map<String, Object> omitted = build(parse(map("{'container_id': 'c', 'image': 'img:1', 'name': 'agent',"
                + " 'imagePullPolicy': 'IfNotPresent'}"), "c", MAIN), noVolumes(), "c", MAIN);
        // Then: same canonical, same deploy_ver
        assertThat(explicit).isEqualTo(omitted);
        assertThat(template(explicit).deployVer()).isEqualTo(template(minimal).deployVer());
    }

    @Test
    void buildCanonical_mainPorts_sseDefaultAndHttpEqualToSseDropped() {
        // Given / When
        Map<String, Object> cont = build(parse(map("{'container_id': 'c', 'image': 'i:1',"
                + " 'ports': [{'name': 'sse', 'containerPort': 8086}]}"), "c", MAIN), noVolumes(), "c", MAIN);
        // Then
        List<Map<String, Object>> ports = portsOf(cont);
        assertThat(ports).extracting(p -> p.get("name")).containsExactly("sse");
        assertThat(ports.get(0).get("container_port")).isEqualTo(8086);
        // the sse port itself defaults to 8080
        Map<String, Object> cont2 = build(parse(map("{'container_id': 'c', 'image': 'i:1'}"), "c", MAIN),
                noVolumes(), "c", MAIN);
        assertThat(cont2.get("ports")).isEqualTo(maps("[{'name': 'sse', 'container_port': 8080}]"));
        // http port number == sse -> canonical drops it (the RM renders same-number ports once)
        Map<String, Object> cont3 = build(parse(map("{'container_id': 'c', 'image': 'i:1',"
                + " 'ports': [{'name': 'sse', 'containerPort': 8086}, {'name': 'http', 'containerPort': 8086}]}"),
                "c", MAIN), noVolumes(), "c", MAIN);
        assertThat(cont3.get("ports")).isEqualTo(maps("[{'name': 'sse', 'container_port': 8086}]"));
        assertThat(cont3).isEqualTo(cont);
    }

    // -------------------------------------------------------------- sidecar projection (load-bearing)

    @Test
    void buildCanonical_sidecarEmptyCollections_surviveProjection() {
        // Given / When: env is always a dict, mounts/caps always a list (empty ones are keys too)
        Map<String, Object> cont = build(parse(map("{'container_id': 'c', 'name': 'box', 'image': 'x:1'}"),
                "c", SIDECAR), noVolumes(), "c", SIDECAR);
        // Then
        assertThat(cont.get("env")).isEqualTo(Map.of());
        assertThat(cont.get("host_path_mounts")).isEqualTo(List.of());
        assertThat(((Map<?, ?>) cont.get("security_context")).get("capabilities_add")).isEqualTo(List.of());
        // every key is carried (conditional keys were removed)
        assertThat(cont).containsEntry("env_from", null);
    }

    @Test
    void buildCanonical_sidecarEnvFrom_projected() {
        // Given
        Map<String, Object> spec = parse(map("{'container_id': 'c', 'name': 'box', 'image': 'x:1',"
                + " 'envFrom': [{'secretRef': {'name': 's'}}]}"), "c", SIDECAR);
        // When
        Map<String, Object> cont = build(spec, noVolumes(), "c", SIDECAR);
        // Then
        assertThat(cont.get("env_from"))
                .isEqualTo(maps("[{'prefix': null, 'secret_ref': {'name': 's', 'optional': false}}]"));
    }

    @Test
    void validatePodContainers_builtCanonical_acceptedUnchanged() {
        // Given: build_canonical output passes validate_pod_containers directly (same convergence)
        Map<String, Object> main = build(parse(map(MAIN_FULL), "containers[0]", MAIN),
                ContainerSpec.canonicalVolumes(list(MAIN_VOLUMES), "volumes"), "containers[0]", MAIN);
        Map<String, Object> box = build(parse(map(K8S_BOX), "containers[1]", SIDECAR),
                ContainerSpec.canonicalVolumes(list(BOX_VOLUMES), "volumes"), "containers[1]", SIDECAR);
        // When
        PodContainers out = Containers.validatePodContainers(main, List.of(box), "t");
        // Then
        assertThat(out.main()).isEqualTo(main);
        assertThat(out.sidecars()).isEqualTo(List.of(box));
    }

    // -------------------------------------------------------------- wire rejection matrix

    @Test
    void parseContainerSpec_unknownKeys_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> parse(map("{'container_id': 'c', 'image': 'i:1', 'workingDir': '/w'}"),
                "containers[0]", MAIN))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch("unknown keys.*workingDir");
    }

    static Stream<Arguments> mainBasics() {
        return Stream.of(
                // missing id
                Arguments.of(map("{'image': 'i:1'}"), "container_id"),
                // too long
                Arguments.of(with(map("{'image': 'i:1'}"), "container_id", "c".repeat(101)), "container_id"),
                // empty image
                Arguments.of(map("{'container_id': 'c', 'image': ''}"), "image"),
                Arguments.of(map("{'container_id': 'c', 'image': 'i:1', 'name': 'Bad_Name'}"), "DNS-1123"));
    }

    @ParameterizedTest
    @MethodSource("mainBasics")
    void parseContainerSpec_mainBasicsInvalid_rejected(Map<String, Object> item, String match) {
        assertThatThrownBy(() -> parse(item, "containers[0]", MAIN))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    static Stream<Arguments> mainPortRules() {
        return Stream.of(
                // unnamed port on the main container
                Arguments.of("[{'containerPort': 8086}]", "only names 'sse' and 'http'"),
                Arguments.of("[{'name': 'http', 'containerPort': 8086}]", "exactly one port named 'sse'"),
                Arguments.of("[{'name': 'sse', 'containerPort': 8086}, {'name': 'sse', 'containerPort': 8087}]",
                        "exactly one port named 'sse'"),
                Arguments.of("[{'name': 'debug', 'containerPort': 8087}]", "only names 'sse' and 'http'"),
                Arguments.of("[{'name': 'sse', 'containerPort': 70000}]", "integer in \\(1, 65535\\]"),
                Arguments.of("[{'name': 'sse', 'containerPort': 8086, 'protocol': 'TCP'}]", "unknown keys"));
    }

    @ParameterizedTest
    @MethodSource("mainPortRules")
    void parseContainerSpec_mainPortRulesViolated_rejected(String ports, String match) {
        assertThatThrownBy(() -> parse(with(map("{'container_id': 'c', 'image': 'i:1'}"), "ports", list(ports)),
                "c", MAIN))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    static Stream<Arguments> sidecarPortRules() {
        return Stream.of(
                Arguments.of("[{'name': 'sse', 'containerPort': 8321}]", "must be null for a sidecar"),
                Arguments.of("[{'containerPort': 1}, {'containerPort': 2}]", "at most one port"));
    }

    @ParameterizedTest
    @MethodSource("sidecarPortRules")
    void parseContainerSpec_sidecarPortRulesViolated_rejected(String ports, String match) {
        assertThatThrownBy(() -> parse(with(map("{'container_id': 'c', 'name': 'box', 'image': 'i:1'}"),
                "ports", list(ports)), "c", SIDECAR))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    static Stream<Arguments> envRules() {
        return Stream.of(
                Arguments.of("[{'name': 'A', 'value': '1'}, {'name': 'A', 'value': '2'}]", "duplicates"),
                Arguments.of("[{'name': 'A', 'value': 3}]", "value must be a string"),
                Arguments.of("[{'name': '', 'value': '1'}]", "non-empty string"),
                Arguments.of("[{'name': 'A'}]", "value must be a string"),
                Arguments.of("[{'name': 'A', 'value': '1', 'valueFrom': {}}]", "unknown keys"));
    }

    @ParameterizedTest
    @MethodSource("envRules")
    void parseContainerSpec_envRulesViolated_rejected(String env, String match) {
        assertThatThrownBy(() -> parse(with(map("{'container_id': 'c', 'image': 'i:1'}"), "env", list(env)),
                "c", MAIN))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    static Stream<Arguments> resourceRules() {
        return Stream.of(
                Arguments.of(map("{'request': {'cpu': '1'}}"), "unknown keys"),
                Arguments.of(map("{'requests': {'gpu': '1'}}"), "unknown keys"),
                Arguments.of(map("{'requests': {'cpu': ''}}"), "non-empty string"),
                Arguments.of("big", "must be an object"));
    }

    @ParameterizedTest
    @MethodSource("resourceRules")
    void parseContainerSpec_resourceRulesViolated_rejected(Object resources, String match) {
        assertThatThrownBy(() -> parse(with(map("{'container_id': 'c', 'image': 'i:1'}"), "resources", resources),
                "c", MAIN))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    @Test
    void parseContainerSpec_mainSecurityContext_fullParityWithSidecar() {
        // Given: decision B: the main container securityContext uses the sidecar allowlist (privileges opened up)
        Map<String, Object> spec = parse(map("{'container_id': 'c', 'image': 'i:1',"
                + " 'securityContext': {'privileged': true, 'seccompProfile': {'type': 'Unconfined'}}}"), "c", MAIN);
        // Then
        Map<?, ?> sec = (Map<?, ?>) spec.get("security_context");
        assertThat(sec.get("privileged")).isEqualTo(true);
        assertThat(sec.get("seccomp_unconfined")).isEqualTo(true);
    }

    static Stream<Arguments> sidecarSecurityRules() {
        return Stream.of(
                Arguments.of("{'seccompProfile': {'type': 'Localhost'}}", "must be one of"),
                Arguments.of("{'seccompProfile': {'type': 'Unconfined', 'extra': 1}}", "exactly key"),
                Arguments.of("{'capabilities': {'add': ['']}}", "non-empty strings"),
                Arguments.of("{'runAsUser': -1}", "integer in"),
                Arguments.of("{'runAsUser': true}", "must be an integer"));
    }

    @ParameterizedTest
    @MethodSource("sidecarSecurityRules")
    void parseContainerSpec_sidecarSecurityContextInvalid_rejected(String profile, String match) {
        assertThatThrownBy(() -> parse(with(map("{'container_id': 'c', 'name': 'box', 'image': 'i:1'}"),
                "securityContext", map(profile)), "c", SIDECAR))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    @Test
    void parseContainerSpec_seccompAndApparmorTypes_mappedToFlags() {
        // Given / When
        Map<String, Object> spec = parse(map("{'container_id': 'c', 'name': 'box', 'image': 'i:1',"
                + " 'securityContext': {'seccompProfile': {'type': 'Unconfined'},"
                + " 'appArmorProfile': {'type': 'RuntimeDefault'}}}"), "c", SIDECAR);
        // Then
        Map<?, ?> sec = (Map<?, ?>) spec.get("security_context");
        assertThat(sec.get("seccomp_unconfined")).isEqualTo(true);
        assertThat(sec.get("apparmor_unconfined")).isEqualTo(false);
    }

    static Stream<Arguments> mainProbeRules() {
        return Stream.of(
                Arguments.of("{'tcpSocket': {'port': 8086}}", "always httpGet"),
                Arguments.of("{'httpGet': {'path': '/h'}, 'timeoutSeconds': 3}", "not supported on the main container"),
                Arguments.of("{'httpGet': {'path': '/h', 'port': 9000}}", "must equal the container port"),
                Arguments.of("{'httpGet': {'path': '/h'}, 'tcpSocket': {'port': 8086}}", "mutually exclusive"),
                Arguments.of("{'initialDelaySeconds': -1}", "integer in"),
                Arguments.of("{'periodSeconds': 0}", "integer in"));
    }

    @ParameterizedTest
    @MethodSource("mainProbeRules")
    void parseContainerSpec_mainProbeRulesViolated_rejected(String probe, String match) {
        assertThatThrownBy(() -> parse(with(map("{'container_id': 'c', 'image': 'i:1',"
                + " 'ports': [{'name': 'sse', 'containerPort': 8086}]}"), "readinessProbe", map(probe)), "c", MAIN))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    @Test
    void buildCanonical_sidecarProbe_defaultsMatchCanonical() {
        // Given / When: sidecar probe defaults (probe_type None / period=10 / timeout=3)
        Map<String, Object> cont = build(parse(map("{'container_id': 'c', 'name': 'box', 'image': 'i:1',"
                + " 'ports': [{'containerPort': 8321}]}"), "c", SIDECAR), noVolumes(), "c", SIDECAR);
        // Then
        assertThat(cont.get("readiness_probe")).isEqualTo(map("{'probe_type': null, 'path': '/health',"
                + " 'initial_delay': 5, 'period': 10, 'timeout': 3, 'command': null}"));
    }

    // -------------------------------------------------------------- volume join

    @Test
    void buildCanonical_volumeJoin_fusedMountsInCanonicalForm() {
        // Given: volumes x volumeMounts join; fused form == mounts.py canonical form (sorting/defaults)
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list("""
                [{"name": "nfs", "nfs": {"server": "10.0.0.1", "path": "/export"}},
                 {"name": "cfg", "configMap": {"name": "agent-cm",
                   "items": [{"key": "b", "path": "b.yaml"}, {"key": "a", "path": "a.yaml"}]}},
                 {"name": "hp", "hostPath": {"path": "/mnt/host", "type": "DirectoryOrCreate"}},
                 {"name": "data", "persistentVolumeClaim": {"claimName": "agent-data"}}]
                """), "volumes");
        // deliberately unordered: the canonical form must sort by mount_path
        Map<String, Object> spec = parse(map("""
                {"container_id": "c", "image": "i:1", "ports": [{"name": "sse", "containerPort": 8086}],
                 "volumeMounts": [{"name": "hp", "mountPath": "/zz"}, {"name": "cfg", "mountPath": "/etc/agent"},
                                  {"name": "nfs", "mountPath": "/mnt/nfs"},
                                  {"name": "data", "mountPath": "/var/lib/agent"}]}
                """), "c", MAIN);
        // When
        Map<String, Object> cont = build(spec, volumes, "c", MAIN);
        // Then
        assertThat(cont.get("host_path_mounts")).isEqualTo(maps("[{'host_path': '/mnt/host', 'mount_path': '/zz',"
                + " 'read_only': false, 'host_path_type': 'DirectoryOrCreate'}]"));
        // configMap: read_only defaults to true, items sorted by key
        assertThat(cont.get("configmap_mounts")).isEqualTo(maps("[{'config_map_name': 'agent-cm',"
                + " 'mount_path': '/etc/agent', 'sub_path': null,"
                + " 'items': [{'key': 'a', 'path': 'a.yaml'}, {'key': 'b', 'path': 'b.yaml'}], 'read_only': true}]"));
        assertThat(cont.get("pvc_mounts")).isEqualTo(maps("[{'claim_name': 'agent-data',"
                + " 'mount_path': '/var/lib/agent', 'read_only': false}]"));
        assertThat(cont.get("nfs_mounts")).isEqualTo(maps("[{'server': '10.0.0.1', 'path': '/export',"
                + " 'mount_path': '/mnt/nfs', 'read_only': false}]"));
    }

    @Test
    void buildCanonical_volumeMountReadOnly_overridesFamilyDefault() {
        // Given
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list("[{'name': 'cfg',"
                + " 'configMap': {'name': 'cm'}}, {'name': 'hp', 'hostPath': {'path': '/h'}}]"), "v");
        Map<String, Object> spec = parse(map("{'container_id': 'c', 'image': 'i:1', 'volumeMounts': ["
                + "{'name': 'cfg', 'mountPath': '/c', 'readOnly': false},"
                + " {'name': 'hp', 'mountPath': '/h2', 'readOnly': true}]}"), "c", MAIN);
        // When
        Map<String, Object> cont = build(spec, volumes, "c", MAIN);
        // Then
        assertThat(mountsOf(cont, "configmap_mounts").get(0).get("read_only")).isEqualTo(false);
        assertThat(mountsOf(cont, "host_path_mounts").get(0).get("read_only")).isEqualTo(true);
    }

    @Test
    void buildCanonical_secretVolume_selectsCaKeyReadOnly() {
        // Given
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list("""
                [{"name": "egress-ca", "secret": {"secretName": "shared-ca-secret",
                  "items": [{"key": "ca-bundle.pem", "path": "ca-bundle.pem"}]}}]
                """), "volumes");
        Map<String, Object> spec = parse(map("""
                {"container_id": "c", "image": "agent:1",
                 "env": [{"name": "SSL_CERT_FILE", "value": "/etc/jiuwen-ca/ca-bundle.pem"}],
                 "volumeMounts": [{"name": "egress-ca", "mountPath": "/etc/jiuwen-ca"}]}
                """), "container", MAIN);
        // When
        Map<String, Object> cont = build(spec, volumes, "container", MAIN);
        // Then
        assertThat(((Map<?, ?>) cont.get("env")).get("SSL_CERT_FILE")).isEqualTo("/etc/jiuwen-ca/ca-bundle.pem");
        assertThat(cont.get("secret_mounts")).isEqualTo(maps("[{'secret_name': 'shared-ca-secret',"
                + " 'mount_path': '/etc/jiuwen-ca', 'sub_path': null,"
                + " 'items': [{'key': 'ca-bundle.pem', 'path': 'ca-bundle.pem'}], 'read_only': true}]"));
    }

    static Stream<Arguments> invalidSecretVolumes() {
        return Stream.of(
                Arguments.of("{'secretName': 'keycloak-tls', 'optional': true}",
                        "{'name': 'ca', 'mountPath': '/etc/ca'}", "unknown keys"),
                Arguments.of("{'secretName': 'keycloak-tls'}",
                        "{'name': 'ca', 'mountPath': '/etc/ca', 'readOnly': false}", "read_only must be true"),
                Arguments.of("{'secretName': 'keycloak-tls', 'items': [{'key': 'tls.crt', 'path': '/absolute'}]}",
                        "{'name': 'ca', 'mountPath': '/etc/ca'}", "relative path"));
    }

    @ParameterizedTest
    @MethodSource("invalidSecretVolumes")
    void buildCanonical_invalidSecretVolume_rejected(String volume, String mount, String match) {
        assertThatThrownBy(() -> {
            Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(
                    List.of(with(map("{'name': 'ca'}"), "secret", map(volume))), "v");
            Map<String, Object> spec = parse(with(map("{'container_id': 'c', 'image': 'i:1'}"),
                    "volumeMounts", List.of(map(mount))), "c", MAIN);
            build(spec, volumes, "c", MAIN);
        }).isInstanceOf(InvalidParams.class).hasMessageFindingMatch(match);
    }

    static Stream<Arguments> invalidProjectionPaths() {
        return Stream.of(Arguments.of((Object) null), Arguments.of(""), Arguments.of("../ca.pem"),
                Arguments.of("dir/../ca.pem"), Arguments.of("..hidden"));
    }

    @ParameterizedTest
    @MethodSource("invalidProjectionPaths")
    void canonicalSecretMounts_invalidProjectionPath_rejected(String path) {
        // Given
        Map<String, Object> item = map("{'key': 'ca.crt'}");
        item.put("path", path);
        Map<String, Object> mount = with(map("{'secret_name': 'shared-ca', 'mount_path': '/etc/ca'}"),
                "items", List.of(item));
        // When / Then
        assertThatThrownBy(() -> Mounts.canonicalSecretMounts(List.of(mount), "secret_mounts"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("relative path");
    }

    static Stream<Arguments> falsyNonLists() {
        return Stream.of(Arguments.of(false), Arguments.of(0), Arguments.of(""), Arguments.of(new LinkedHashMap<>()));
    }

    @ParameterizedTest
    @MethodSource("falsyNonLists")
    void canonicalSecretMountsAndVolumes_falsyNonListItems_rejected(Object items) {
        // Given
        Map<String, Object> mount = with(map("{'secret_name': 'shared-ca', 'mount_path': '/etc/ca'}"),
                "items", items);
        Map<String, Object> volume = with(map("{'name': 'ca'}"), "secret",
                with(map("{'secretName': 'shared-ca'}"), "items", items));
        // When / Then
        assertThatThrownBy(() -> Mounts.canonicalSecretMounts(List.of(mount), "secret_mounts"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("items must be a list");
        assertThatThrownBy(() -> ContainerSpec.canonicalVolumes(List.of(volume), "volumes"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("items must be a list");
    }

    static Stream<Arguments> volumeJoinRules() {
        return Stream.of(
                // dangling reference
                Arguments.of("[]", "[{'name': 'ghost', 'mountPath': '/g'}]", MAIN, "not defined"),
                // subPath only on configMap/secret/emptyDir (csi volumes rejected too)
                Arguments.of("[{'name': 'hp', 'hostPath': {'path': '/h'}}]",
                        "[{'name': 'hp', 'mountPath': '/h', 'subPath': 's'}]", MAIN, "only supported on configMap"),
                Arguments.of("[{'name': 'spire', 'csi': {'driver': 'csi.spiffe.io'}}]",
                        "[{'name': 'spire', 'mountPath': '/run/secrets/workload-api', 'subPath': 's'}]", MAIN,
                        "only supported on configMap"));
    }

    @ParameterizedTest
    @MethodSource("volumeJoinRules")
    void fuseMounts_joinRulesViolated_rejected(String volumes, String mounts, String role, String match) {
        // Given
        Map<String, Object> item = map("{'container_id': 'c', 'name': 'agent', 'image': 'i:1'}");
        item.put("ports", MAIN.equals(role) ? list("[{'name': 'sse', 'containerPort': 8086}]") : null);
        item.put("volumeMounts", list(mounts));
        Map<String, Object> spec = parse(item, "c", role);
        // When / Then
        assertThatThrownBy(() -> ContainerSpec.fuseMounts(spec, ContainerSpec.canonicalVolumes(list(volumes), "v"),
                "c", role))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    @Test
    void buildCanonical_nfsVolumes_sameAsPvcOnMainAndSidecar() {
        // Given: NFS mirrors PVC (upstream bef82fc4 relaxation): main and sidecar may mount it, any count,
        // readOnly passed through (K8s semantics, no extra narrow constraint)
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list("""
                [{"name": "n1", "nfs": {"server": "10.0.0.1", "path": "/export"}},
                 {"name": "n2", "nfs": {"server": "10.0.0.2"}}]
                """), "volumes");
        Map<String, Object> spec = parse(map("""
                {"container_id": "c", "name": "agent", "image": "i:1",
                 "ports": [{"name": "sse", "containerPort": 8086}],
                 "volumeMounts": [{"name": "n1", "mountPath": "/mnt/n1", "readOnly": true},
                                  {"name": "n2", "mountPath": "/mnt/n2"}]}
                """), "c", MAIN);
        // When
        Map<String, Object> cont = build(spec, volumes, "c", MAIN);
        // Then: canonical form sorted by mount_path
        assertThat(cont.get("nfs_mounts")).isEqualTo(maps("[{'server': '10.0.0.1', 'path': '/export',"
                + " 'mount_path': '/mnt/n1', 'read_only': true}, {'server': '10.0.0.2', 'path': null,"
                + " 'mount_path': '/mnt/n2', 'read_only': false}]"));
        // a sidecar mounting NFS is legal
        Map<String, Object> scSpec = parse(map("{'container_id': 'c2', 'name': 'box', 'image': 'i:1',"
                + " 'volumeMounts': [{'name': 'n1', 'mountPath': '/box/n1'}]}"), "c2", SIDECAR);
        Map<String, Object> sc = build(scSpec, volumes, "c2", SIDECAR);
        assertThat(sc.get("nfs_mounts")).isEqualTo(maps("[{'server': '10.0.0.1', 'path': '/export',"
                + " 'mount_path': '/box/n1', 'read_only': false}]"));
    }

    @Test
    void buildCanonical_csiVolumes_readOnlyDefaultFromSourceAndAttributesSorted() {
        // Given: the volume-source readOnly becomes the mount read_only default, an explicit mount value wins;
        // volumeAttributes keys are sorted into the canonical form (SPIRE workload API shape)
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list("""
                [{"name": "spire", "csi": {"driver": "csi.spiffe.io", "readOnly": true}},
                 {"name": "ss", "csi": {"driver": "secrets.csi.k8s.io", "volumeAttributes": {"b": "2", "a": "1"}}}]
                """), "volumes");
        assertThat(volumes.get("spire")).isEqualTo(map("{'kind': 'csi', 'csi_driver': 'csi.spiffe.io',"
                + " 'csi_read_only': true, 'csi_attributes': null, 'name': 'spire'}"));
        // keys sorted
        assertThat(List.<Object>copyOf(((Map<?, ?>) volumes.get("ss").get("csi_attributes")).keySet()))
                .containsExactly("a", "b");
        Map<String, Object> spec = parse(map("""
                {"container_id": "c", "name": "agent", "image": "i:1",
                 "ports": [{"name": "sse", "containerPort": 8086}],
                 "volumeMounts": [{"name": "spire", "mountPath": "/run/secrets/workload-api"},
                                  {"name": "ss", "mountPath": "/mnt/ss", "readOnly": true}]}
                """), "c", MAIN);
        // When
        Map<String, Object> cont = build(spec, volumes, "c", MAIN);
        // Then: sorted by mount_path; the explicit mount readOnly overrides the source default (False); the
        // source readOnly true makes the mount read-only by default
        assertThat(cont.get("csi_mounts")).isEqualTo(maps("""
                [{"driver": "secrets.csi.k8s.io", "volume_attributes": {"a": "1", "b": "2"},
                  "mount_path": "/mnt/ss", "read_only": true},
                 {"driver": "csi.spiffe.io", "volume_attributes": null,
                  "mount_path": "/run/secrets/workload-api", "read_only": true}]
                """));
        // a sidecar on the same volume also defaults to readOnly true (source default follows, like NFS/PVC)
        Map<String, Object> scSpec = parse(map("{'container_id': 'c2', 'name': 'box', 'image': 'i:1',"
                + " 'volumeMounts': [{'name': 'spire', 'mountPath': '/box/run/secrets/workload-api'}]}"),
                "c2", SIDECAR);
        Map<String, Object> sc = build(scSpec, volumes, "c2", SIDECAR);
        assertThat(sc.get("csi_mounts")).isEqualTo(maps("[{'driver': 'csi.spiffe.io', 'volume_attributes': null,"
                + " 'mount_path': '/box/run/secrets/workload-api', 'read_only': true}]"));
    }

    static Stream<Arguments> invalidVolumes() {
        Map<String, Object> intKeyAttrs = new LinkedHashMap<>();
        intKeyAttrs.put("name", "spire");
        Map<Object, Object> attrs = new LinkedHashMap<>();
        attrs.put(1, "v");
        Map<String, Object> csi = map("{'driver': 'csi.spiffe.io'}");
        csi.put("volumeAttributes", attrs);
        intKeyAttrs.put("csi", csi);
        return Stream.of(
                // missing name
                Arguments.of(list("[{'hostPath': {'path': '/h'}}]"), "DNS-1123"),
                Arguments.of(list("[{'name': 'hp', 'hostPath': {'path': '/h'}, 'nfs': {'server': 's'}}]"),
                        "exactly one volume source"),
                Arguments.of(list("[{'name': 'Bad!', 'hostPath': {'path': '/h'}}]"), "DNS-1123"),
                Arguments.of(list("[{'name': 'hp', 'hostPath': {'path': '/h'}},"
                        + " {'name': 'hp', 'hostPath': {'path': '/h2'}}]"), "duplicates"),
                Arguments.of(list("[{'name': 'hp', 'hostPath': {}}]"), "non-empty string"),
                Arguments.of(list("[{'name': 'n', 'nfs': {}}]"), "non-empty string"),
                // missing driver
                Arguments.of(list("[{'name': 'spire', 'csi': {}}]"), "non-empty string"),
                Arguments.of(list("[{'name': 'spire', 'csi': {'driver': ''}}]"), "non-empty string"),
                Arguments.of(list("[{'name': 'spire', 'csi': {'driver': 'csi.spiffe.io',"
                        + " 'nodePublishSecretRef': {'name': 's'}}}]"), "unknown keys"),
                Arguments.of(list("[{'name': 'spire', 'csi': {'driver': 'csi.spiffe.io', 'readOnly': 'yes'}}]"),
                        "readOnly must be a boolean"),
                Arguments.of(list("[{'name': 'spire', 'csi': {'driver': 'csi.spiffe.io',"
                        + " 'volumeAttributes': {'k': 1}}}]"), "volumeAttributes"),
                Arguments.of(List.of(intKeyAttrs), "volumeAttributes"));
    }

    @ParameterizedTest
    @MethodSource("invalidVolumes")
    void canonicalVolumes_invalid_rejected(List<Object> volumes, String match) {
        assertThatThrownBy(() -> ContainerSpec.canonicalVolumes(volumes, "volumes"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageFindingMatch(match);
    }

    @Test
    void canonicalVolumes_none_isEmpty() {
        assertThat(ContainerSpec.canonicalVolumes(null, "v")).isEmpty();
    }

    // -------------------------------------------------------------- DB row round trip

    @Test
    void containerRowFromSpec_roundtrip_restoresSpec() {
        // Given
        Map<String, Object> spec = parse(map(MAIN_FULL), "c", MAIN);
        // When
        Map<String, Object> row = ContainerSpec.containerRowFromSpec(spec);
        // Then
        assertThat(new HashSet<>(row.keySet())).containsExactlyInAnyOrder(
                "container_id", "name", "image", "image_pull_policy", "command", "args", "ports", "env", "env_from",
                "resources", "volume_mounts", "security_context", "readiness_probe",
                ContainerSpec.RESTART_POLICY_COLUMN, "data");
        assertThat(ContainerSpec.containerSpecFromRow(row)).contains(spec);
    }

    @Test
    void containerSpecFromRow_noneAndCorrupt_emptyOrDefaultShape() {
        // Given / When / Then
        assertThat(ContainerSpec.containerSpecFromRow(null)).isEmpty();
        // bad sections are tolerated: no exception, the default shape comes back
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("container_id", "c");
        bad.put("name", null);
        bad.put("image", null);
        bad.put("image_pull_policy", null);
        for (String column : List.of("ports", "env", "env_from", "resources", "volume_mounts", "security_context",
                "readiness_probe")) {
            bad.put(column, "x");
        }
        Optional<Map<String, Object>> restored = ContainerSpec.containerSpecFromRow(bad);
        assertThat(restored).isPresent();
        Map<String, Object> spec = restored.get();
        assertThat(spec.get("name")).isEqualTo("");
        assertThat(spec.get("image")).isEqualTo("");
        assertThat(spec.get("ports")).isNull();
        assertThat(spec.get("env")).isEqualTo(Map.of());
        assertThat(spec.get("volume_mounts")).isEqualTo(List.of());
        // sidecar default
        assertThat(((Map<?, ?>) spec.get("readiness_probe")).get("period")).isEqualTo(10);
    }

    // -------------------------------------------------------------- build_canonical (C2 kernel)

    @Test
    void buildCanonical_mainFull_goldenDict() {
        // Given: wire main container + volumes -> canonical golden dict (same shape for fingerprint/transport/render)
        Map<String, Object> spec = parse(map(MAIN_FULL), "containers[0]", MAIN);
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list(MAIN_VOLUMES), "volumes");
        // When
        Map<String, Object> cont = build(spec, volumes, "containers[0]", MAIN);
        // Then
        assertThat(cont).isEqualTo(map("""
                {"name": "agent", "image": "agentserver:2.1", "image_pull_policy": "IfNotPresent",
                 "command": ["/bin/agent", "--foreground"], "args": ["--port", "8086"],
                 "ports": [{"name": "sse", "container_port": 8086}, {"name": "http", "container_port": 9000}],
                 "env": {"AGENT_HTTP_PORT": "8086"},
                 "env_from": [{"prefix": "DB_", "secret_ref": {"name": "agent-secret", "optional": false}},
                              {"prefix": null, "config_map_ref": {"name": "agent-cm", "optional": true}}],
                 "resources": {"cpu_request": "500m", "memory_request": "1Gi", "cpu_limit": "2",
                               "memory_limit": "4Gi"},
                 "host_path_mounts": [], "configmap_mounts": [], "secret_mounts": [],
                 "pvc_mounts": [{"claim_name": "agent-data", "mount_path": "/var/lib/agent", "read_only": false}],
                 "nfs_mounts": [{"server": "10.0.0.1", "path": "/export", "mount_path": "/mnt/nfs",
                                 "read_only": false}],
                 "empty_dir_mounts": [], "csi_mounts": [],
                 "security_context": {"run_as_user": 1000, "run_as_group": 1000, "privileged": false,
                                      "capabilities_add": [], "capabilities_drop": [],
                                      "seccomp_unconfined": false, "apparmor_unconfined": false},
                 "readiness_probe": {"probe_type": "http", "path": "/api/v1/health", "initial_delay": 6,
                                     "period": 7, "timeout": null, "command": null},
                 "restart_policy": null}
                """));
    }

    @Test
    void buildCanonical_mainMinimal_defaultsAndIdempotent() {
        // Given / When
        Map<String, Object> cont = build(parse(map("{'container_id': 'c', 'image': 'x:1'}"), "containers[0]", MAIN),
                noVolumes(), "containers[0]", MAIN);
        // Then
        assertThat(cont.get("name")).isEqualTo("agent");
        assertThat(cont.get("ports")).isEqualTo(maps("[{'name': 'sse', 'container_port': 8080}]"));
        assertThat(cont.get("readiness_probe")).isEqualTo(new LinkedHashMap<>(Containers.MAIN_PROBE_DEFAULT));
        assertThat(cont.get("nfs_mounts")).isEqualTo(List.of());
        assertThat(cont).containsEntry("env_from", null);
        assertThat(cont).containsEntry("command", null).containsEntry("args", null);
        // idempotent: canonical passes the canonical_container closing layer unchanged
        assertThat(Containers.canonicalContainer(cont, "w", MAIN)).isEqualTo(cont);
    }

    @Test
    void buildCanonical_sidecar_matchesContainersModuleDirectBuild() {
        // Given: wire sidecar -> canonical == containers.canonical_container built directly (same convergence)
        Map<String, Object> spec = parse(map(K8S_BOX), "containers[1]", SIDECAR);
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(list(BOX_VOLUMES), "volumes");
        // When
        Map<String, Object> cont = build(spec, volumes, "containers[1]", SIDECAR);
        // Then
        assertThat(cont).isEqualTo(Containers.canonicalContainer(map("""
                {"name": "jiuwenbox", "image": "jiuwenbox-amd64:0.0.1",
                 "ports": [{"name": null, "container_port": 8321}],
                 "env": {"JIUWENBOX_LISTEN": "tcp://0.0.0.0:8321"},
                 "resources": {"cpu_request": "100m", "memory_request": null, "cpu_limit": null,
                               "memory_limit": "1Gi"},
                 "host_path_mounts": [{"host_path": "/sys/fs/cgroup", "mount_path": "/sys/fs/cgroup"}],
                 "security_context": {"run_as_user": null, "run_as_group": null, "privileged": true,
                                      "capabilities_add": ["NET_ADMIN", "SYS_ADMIN"], "capabilities_drop": [],
                                      "seccomp_unconfined": true, "apparmor_unconfined": true},
                 "readiness_probe": {"probe_type": "tcp", "path": "/health", "initial_delay": 10, "period": 5,
                                     "timeout": 3}}
                """), "w", SIDECAR));
    }

    // -------------------------------------------------------------- helpers

    private static Template template(Map<String, Object> mainContainer) {
        return Template.fromKwargs(Map.of("template_id", "t", "main_container", mainContainer));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> portsOf(Map<String, Object> cont) {
        return new ArrayList<>((List<Map<String, Object>>) cont.get("ports"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mountsOf(Map<String, Object> cont, String family) {
        return (List<Map<String, Object>>) cont.get(family);
    }
}
