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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.runtime.foundation.configcontract.Containers.PodContainers;

/**
 * Port of agent_runtime/tests/session_manager/test_containers.py: unified canonical form, role value domain,
 * cross-container validation and the fingerprint-bearing normalize_pod_spec (the 2026-09 unification baseline).
 *
 * <p>Errors surface as {@link InvalidParams} (400 VALIDATION) because the agent-runtime {@link Containers} facade
 * installs the error factory, like the Python compatibility module (issue #203).
 *
 * @since 2026-12-18
 */
class ContainersTest {
    /** Full jiuwenbox sample (canonical spelling; value-level match of the old 24 keys). */
    private static final String JIUWENBOX = """
        {"name": "jiuwenbox", "image": "jiuwenbox-amd64:0.0.1",
         "ports": [{"name": null, "container_port": 8321}],
         "env": {"JIUWENBOX_LISTEN": "tcp://0.0.0.0:8321",
                 "JIUWENBOX_POLICY_PATH": "/app/configs/enterprise-policy.yaml"},
         "resources": {"cpu_request": "100m", "memory_request": "128Mi", "cpu_limit": "1", "memory_limit": "1Gi"},
         "security_context": {"run_as_user": null, "run_as_group": null, "privileged": true,
                              "capabilities_add": ["SYS_ADMIN", "NET_ADMIN"], "capabilities_drop": [],
                              "seccomp_unconfined": true, "apparmor_unconfined": true},
         "host_path_mounts": [{"host_path": "/sys/fs/cgroup", "mount_path": "/sys/fs/cgroup"}],
         "readiness_probe": {"probe_type": "tcp", "path": "/health", "initial_delay": 10, "period": 5,
                             "timeout": 3}}
        """;

    private static final String MAIN_FULL = """
        {"name": "agent", "image": "agentserver:2.1", "image_pull_policy": "IfNotPresent",
         "command": ["/bin/agent", "--foreground"], "args": ["--port", "8086"],
         "ports": [{"name": "sse", "container_port": 8086}, {"name": "http", "container_port": 9000}],
         "env": {"AGENT_HTTP_PORT": "8086"},
         "env_from": [{"prefix": "DB_", "secret_ref": {"name": "agent-secret", "optional": false}}],
         "resources": {"cpu_request": "500m", "memory_request": "1Gi", "cpu_limit": "2", "memory_limit": "4Gi"},
         "host_path_mounts": [], "secret_mounts": [], "empty_dir_mounts": [],
         "configmap_mounts": [{"config_map_name": "agent-cm", "mount_path": "/etc/agent/config.yaml",
                               "sub_path": "config.yaml", "items": null, "read_only": true}],
         "pvc_mounts": [{"claim_name": "agent-data", "mount_path": "/var/lib/agent", "read_only": false}],
         "nfs_mounts": [{"server": "10.0.0.1", "path": "/export", "mount_path": "/mnt/nfs", "read_only": false}],
         "csi_mounts": [],
         "security_context": {"run_as_user": 1000, "run_as_group": 1000, "privileged": false,
                              "capabilities_add": [], "capabilities_drop": [], "seccomp_unconfined": false,
                              "apparmor_unconfined": false},
         "readiness_probe": {"probe_type": "http", "path": "/api/v1/health", "initial_delay": 5, "period": 5,
                             "timeout": null, "command": null},
         "restart_policy": null}
        """;

    @BeforeEach
    void installFactory() {
        Containers.installErrorFactory();
    }

    private static Map<String, Object> mainFull() {
        return map(MAIN_FULL);
    }

    private static Map<String, Object> jiuwenbox() {
        return map(JIUWENBOX);
    }

    private static Map<String, Object> canonical(Object item, String role) {
        return Containers.canonicalContainer(item, "w", role);
    }

    private static PodContainers validate(Object main, Object sidecars) {
        return Containers.validatePodContainers(main == null ? mainFull() : main, sidecars, "template 'tpl'");
    }

    @SuppressWarnings("unchecked")
    private static String ver(Map<String, Object> spec) {
        Map<String, Object> norm = Containers.normalizePodSpec(spec);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("main_container", norm.get("main_container"));
        fields.put("sidecars", norm.get("sidecars"));
        return Util.fingerprint(fields);
    }

    private static Map<String, Object> spec(Object main, Object sidecars) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("main_container", main == null ? mainFull() : main);
        out.put("sidecars", sidecars);
        return out;
    }

    private static Map<String, Object> reversedKeys(Map<String, Object> value) {
        List<String> keys = new ArrayList<>(value.keySet());
        Collections.reverse(keys);
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : keys) {
            out.put(key, value.get(key));
        }
        return out;
    }

    // -------------------------------------------------------------- canonical form

    @Test
    void canonicalContainer_mainFullFields_roundtrip() {
        // Given / When
        Map<String, Object> out = canonical(mainFull(), Containers.MAIN_ROLE);
        // Then defaults filled and explicit values kept (idempotent input)
        assertThat(out.keySet()).containsExactlyInAnyOrderElementsOf(mainFull().keySet());
        assertThat(out).isEqualTo(mainFull());
    }

    @Test
    void canonicalContainer_minimal_defaultsFilled() {
        // Given a minimal main container
        Map<String, Object> out = canonical(map("{'image': 'x:1'}"), Containers.MAIN_ROLE);
        // Then every default key is filled ("explicit default" == "omitted")
        assertThat(out).containsEntry("name", "agent").containsEntry("image_pull_policy", "IfNotPresent")
            .containsEntry("command", null).containsEntry("args", null).containsEntry("env", Map.of())
            .containsEntry("env_from", null).containsEntry("host_path_mounts", List.of())
            .containsEntry("pvc_mounts", List.of()).containsEntry("nfs_mounts", List.of());
        assertThat(out.get("ports")).isEqualTo(maps("[{'name': 'sse', 'container_port': 8080}]"));
        assertThat(out.get("resources")).isEqualTo(map(
            "{'cpu_request': null, 'memory_request': null, 'cpu_limit': null, 'memory_limit': null}"));
        assertThat(((Map<?, ?>) out.get("security_context")).get("privileged")).isEqualTo(false);
        assertThat(out.get("readiness_probe")).isEqualTo(new LinkedHashMap<>(Containers.MAIN_PROBE_DEFAULT));

        Map<String, Object> sc = canonical(map("{'name': 'box', 'image': 'x:1'}"), Containers.SIDECAR_ROLE);
        assertThat(sc.get("ports")).isNull();
        assertThat(sc.get("readiness_probe")).isEqualTo(map("{'probe_type': null, 'path': '/health',"
            + " 'initial_delay': 5, 'period': 10, 'timeout': 3, 'command': null}"));
        assertThat(sc).containsEntry("restart_policy", null);
    }

    @Test
    void canonicalContainer_twice_idempotent() {
        // Given several inputs: canonical(canonical(x)) == canonical(x)
        List<Object[]> cases = List.of(
            new Object[] {Containers.MAIN_ROLE, mainFull()},
            new Object[] {Containers.SIDECAR_ROLE, jiuwenbox()},
            new Object[] {Containers.MAIN_ROLE, map("{'image': 'x:1'}")},
            new Object[] {Containers.SIDECAR_ROLE, map("{'name': 'b', 'image': 'x:1'}")});
        for (Object[] item : cases) {
            Map<String, Object> once = canonical(item[1], (String) item[0]);
            assertThat(canonical(once, (String) item[0])).isEqualTo(once);
        }
    }

    @Test
    void canonicalContainer_envFrom_alwaysPresentKey() {
        assertThat(canonical(map("{'image': 'x:1'}"), Containers.MAIN_ROLE)).containsEntry("env_from", null);
        assertThat(canonical(map("{'image': 'x:1', 'env_from': []}"), Containers.MAIN_ROLE))
            .containsEntry("env_from", null);
        Map<String, Object> out = canonical(
            map("{'name': 'b', 'image': 'x:1', 'env_from': [{'secret_ref': {'name': 's'}}]}"),
            Containers.SIDECAR_ROLE);
        assertThat(out.get("env_from"))
            .isEqualTo(maps("[{'prefix': null, 'secret_ref': {'name': 's', 'optional': false}}]"));
    }

    @Test
    void canonicalContainer_capabilities_sortedAndDeduped() {
        Map<String, Object> out = canonical(map("{'name': 'b', 'image': 'x:1', 'security_context':"
            + " {'capabilities_add': ['NET_ADMIN', 'SYS_ADMIN', 'NET_ADMIN']}}"), Containers.SIDECAR_ROLE);
        assertThat(((Map<?, ?>) out.get("security_context")).get("capabilities_add"))
            .isEqualTo(List.of("NET_ADMIN", "SYS_ADMIN"));
    }

    @Test
    void canonicalContainer_probePathWithoutSlash_getsLeadingSlash() {
        Map<String, Object> out = canonical(map("{'image': 'x:1', 'readiness_probe': {'path': 'api/v1/health'}}"),
            Containers.MAIN_ROLE);
        assertThat(((Map<?, ?>) out.get("readiness_probe")).get("path")).isEqualTo("/api/v1/health");
    }

    // -------------------------------------------------------------- restartPolicy / exec probe (2026-12)

    @ParameterizedTest
    @ValueSource(strings = {"Always", "OnFailure", "Never"})
    void canonicalContainer_restartPolicyValid_accepted(String value) {
        Map<String, Object> out = canonical(with(map("{'name': 'b', 'image': 'x:1'}"), "restart_policy", value),
            Containers.SIDECAR_ROLE);
        assertThat(out).containsEntry("restart_policy", value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"'always'", "'never'", "''", "'Foo'", "1"})
    void canonicalContainer_restartPolicyInvalid_rejected(String jsonValue) {
        Map<String, Object> item = map("{'name': 'b', 'image': 'x:1', 'restart_policy': " + jsonValue + "}");
        assertThatThrownBy(() -> canonical(item, Containers.SIDECAR_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("restart_policy");
    }

    @Test
    void canonicalContainer_restartPolicy_defaultsToNone() {
        assertThat(canonical(map("{'image': 'x:1'}"), Containers.MAIN_ROLE)).containsEntry("restart_policy", null);
    }

    @Test
    void canonicalContainer_execProbeSidecarWithoutPorts_accepted() {
        // Given an exec probe (no port is probed)
        Map<String, Object> out = canonical(map("{'name': 'b', 'image': 'x:1', 'readiness_probe':"
            + " {'probe_type': 'exec', 'command': ['test', '-S', '/s.sock']}}"), Containers.SIDECAR_ROLE);
        // Then
        Map<?, ?> probe = (Map<?, ?>) out.get("readiness_probe");
        assertThat(probe.get("probe_type")).isEqualTo("exec");
        assertThat(probe.get("command")).isEqualTo(List.of("test", "-S", "/s.sock"));
        assertThat(probe.get("path")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'probe_type': 'exec', 'command': null}", "{'probe_type': 'exec', 'command': []}",
        "{'probe_type': 'exec', 'command': ['ok', 42]}", "{'probe_type': 'exec'}"})
    void canonicalContainer_execProbeWithoutCommand_rejected(String probe) {
        Map<String, Object> item = with(map("{'name': 'b', 'image': 'x:1'}"), "readiness_probe", map(probe));
        assertThatThrownBy(() -> canonical(item, Containers.SIDECAR_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("command");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'probe_type': 'exec', 'command': ['a'], 'path': '/x'}",
        "{'probe_type': 'http', 'command': ['a']}", "{'probe_type': 'tcp', 'command': ['a']}"})
    void canonicalContainer_commandOnlyOnExecAndNoPath_rejected(String probe) {
        Map<String, Object> item = with(map("{'name': 'b', 'image': 'x:1'}"), "readiness_probe", map(probe));
        assertThatThrownBy(() -> canonical(item, Containers.SIDECAR_ROLE)).isInstanceOf(InvalidParams.class);
    }

    @Test
    void canonicalContainer_mainExecProbe_rejected() {
        // Main container is always httpGet (RM rendering invariant)
        assertThatThrownBy(() -> canonical(map("{'image': 'x:1', 'readiness_probe':"
            + " {'probe_type': 'exec', 'command': ['a']}}"), Containers.MAIN_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("main");
    }

    @Test
    void validatePodContainers_execSidecar_needsNoPorts() {
        Map<String, Object> box = with(jiuwenbox(), "readiness_probe", map("{'probe_type': 'exec', 'path': null,"
            + " 'initial_delay': 10, 'period': 5, 'timeout': 3, 'command': ['test', '-f', '/x']}"));
        PodContainers out = validate(null, List.of(box));
        assertThat(out.sidecars()).extracting(sc -> sc.get("name")).containsExactly("jiuwenbox");
    }

    @Test
    void normalizeInitContainers_order_preserved() {
        // Init containers start in list order: never sorted (unlike normalize_containers)
        assertThat(Containers.normalizeInitContainers(
            list("[{'name': 'zz', 'image': 'x:1'}, {'name': 'aa', 'image': 'y:1'}]")))
            .extracting(sc -> sc.get("name")).containsExactly("zz", "aa");
        assertThat(Containers.normalizeInitContainers(null)).isNull();
        assertThat(Containers.normalizeInitContainers(List.of())).isNull();
        assertThat(Containers.normalizeInitContainers("garbage")).isNull();
        // Bad items dropped, valid items keep their relative order
        assertThat(Containers.normalizeInitContainers(list("[{'name': 'zz', 'image': 'x:1'}, {'name': 'bad'},"
            + " 'junk', {'name': 'aa', 'image': 'y:1'}]")))
            .extracting(sc -> sc.get("name")).containsExactly("zz", "aa");
    }

    // -------------------------------------------------------------- role value domain (rejection matrix)

    @ParameterizedTest
    @ValueSource(strings = {"{'privileged': true}", "{'capabilities_add': ['SYS_ADMIN']}",
        "{'capabilities_drop': ['ALL']}", "{'seccomp_unconfined': true}", "{'apparmor_unconfined': true}"})
    void canonicalContainer_mainFullSecurity_accepted(String secctxExtra) {
        // Decision B (2026-09-11): the main container privilege surface equals the sidecar one
        Map<String, Object> extra = map(secctxExtra);
        Map<String, Object> out = canonical(with(map("{'image': 'x:1'}"), "security_context", extra),
            Containers.MAIN_ROLE);
        Map<?, ?> rendered = (Map<?, ?>) out.get("security_context");
        extra.forEach((key, value) -> assertThat(rendered.get(key)).isEqualTo(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'probe_type': 'tcp'}", "{'probe_type': null}", "{'timeout': 3}"})
    void canonicalContainer_mainNonHttpProbeOrTimeout_rejected(String probe) {
        Map<String, Object> item = with(map("{'image': 'x:1'}"), "readiness_probe", map(probe));
        assertThatThrownBy(() -> canonical(item, Containers.MAIN_ROLE)).isInstanceOf(InvalidParams.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // missing sse
        "[{'name': 'http', 'container_port': 9000}]",
        // two sse
        "[{'name': 'sse', 'container_port': 8086}, {'name': 'sse', 'container_port': 8087}]",
        // two http
        "[{'name': 'sse', 'container_port': 8086}, {'name': 'http', 'container_port': 9000},"
            + " {'name': 'http', 'container_port': 9001}]",
        // illegal name
        "[{'name': 'metrics', 'container_port': 9090}]"})
    void canonicalContainer_mainPortsContract_rejected(String ports) {
        Map<String, Object> item = with(map("{'image': 'x:1'}"), "ports", list(ports));
        assertThatThrownBy(() -> canonical(item, Containers.MAIN_ROLE)).isInstanceOf(InvalidParams.class);
    }

    @Test
    void canonicalContainer_mainPorts_fixedOrderSseFirst() {
        Map<String, Object> out = canonical(map("{'image': 'x:1', 'ports': [{'name': 'http', 'container_port': 9000},"
            + " {'name': 'sse', 'container_port': 8086}]}"), Containers.MAIN_ROLE);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ports = (List<Map<String, Object>>) out.get("ports");
        assertThat(ports).extracting(p -> p.get("name")).containsExactly("sse", "http");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // a sidecar port must be unnamed
        "[{'name': 'box', 'container_port': 8321}]",
        // at most one
        "[{'container_port': 8321}, {'container_port': 8322}]"})
    void canonicalContainer_sidecarNamedOrMultiplePorts_rejected(String ports) {
        Map<String, Object> item = with(map("{'name': 'b', 'image': 'x:1'}"), "ports", list(ports));
        assertThatThrownBy(() -> canonical(item, Containers.SIDECAR_ROLE)).isInstanceOf(InvalidParams.class);
    }

    @Test
    void canonicalContainer_sidecarNfsMounts_allowed() {
        // Sidecars may mount NFS (upstream bef82fc4: the fourth mount family is open to main and sidecars)
        Map<String, Object> out = canonical(map("{'name': 'b', 'image': 'x:1',"
            + " 'nfs_mounts': [{'server': 's', 'mount_path': '/m'}]}"), Containers.SIDECAR_ROLE);
        assertThat(out.get("nfs_mounts"))
            .isEqualTo(maps("[{'server': 's', 'path': null, 'mount_path': '/m', 'read_only': false}]"));
    }

    @Test
    void canonicalContainer_commandArgs_validated() {
        // None/[] mean None; non-string items are a 400
        Map<String, Object> out = canonical(map("{'image': 'x:1', 'command': [], 'args': null}"),
            Containers.MAIN_ROLE);
        assertThat(out).containsEntry("command", null).containsEntry("args", null);
        assertThatThrownBy(() -> canonical(map("{'image': 'x:1', 'command': [42]}"), Containers.MAIN_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("command");
        assertThatThrownBy(() -> canonical(map("{'image': 'x:1', 'args': 'x'}"), Containers.MAIN_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("args");
    }

    @Test
    void canonicalContainer_sidecarProbeWithoutPorts_rejected() {
        assertThatThrownBy(() -> canonical(map("{'name': 'b', 'image': 'x:1',"
            + " 'readiness_probe': {'probe_type': 'tcp'}}"), Containers.SIDECAR_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("requires ports");
    }

    @Test
    void canonicalContainer_unknownKeys_rejected() {
        assertThatThrownBy(() -> canonical(map("{'name': 'b', 'image': 'x:1', 'capabilites_add': ['X']}"),
            Containers.SIDECAR_ROLE))
            .isInstanceOf(InvalidParams.class).hasMessageFindingMatch("unknown keys.*capabilites_add");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // sidecar without name
        "{'image': 'x:1'}",
        // without image
        "{'name': 'b'}",
        // not DNS-1123
        "{'name': 'Jiuwen_Box', 'image': 'x:1'}"})
    void canonicalContainer_badNameOrImage_rejected(String item) {
        assertThatThrownBy(() -> canonical(map(item), Containers.SIDECAR_ROLE)).isInstanceOf(InvalidParams.class);
    }

    // -------------------------------------------------------------- validate_pod_containers

    @Test
    void validatePodContainers_valid_sortedCanonicalPair() {
        PodContainers out = validate(null, List.of(jiuwenbox(), map("{'name': 'a-box', 'image': 'x:1'}")));
        assertThat(out.main()).isEqualTo(mainFull());
        assertThat(out.sidecars()).extracting(sc -> sc.get("name")).containsExactly("a-box", "jiuwenbox");
        assertThat(validate(null, null).sidecars()).isNull();
    }

    @Test
    void validatePodContainers_oversizedSidecars_rejected() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < Containers.SIDECAR_MAX + 1; i++) {
            items.add(map("{'name': 'box-" + i + "', 'image': 'x:1'}"));
        }
        assertThatThrownBy(() -> validate(null, items))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("at most");
    }

    @Test
    void validatePodContainers_duplicateSidecarNames_rejected() {
        assertThatThrownBy(() -> validate(null, list("[{'name': 'box', 'image': 'x:1'},"
            + " {'name': 'box', 'image': 'y:2'}]")))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("duplicate container names");
    }

    @Test
    void validatePodContainers_portConflicts_rejectedOrAccepted() {
        // Given sidecar port equal to the sse port
        Map<String, Object> main1 = with(mainFull(), "ports", list("[{'name': 'sse', 'container_port': 8086}]"));
        assertThatThrownBy(() -> validate(main1, list("[{'name': 'b', 'image': 'x:1',"
            + " 'ports': [{'container_port': 8086}]}]")))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("conflicts with the main");
        // Given sidecar port equal to the http port
        Map<String, Object> main2 = with(mainFull(), "ports", list("[{'name': 'sse', 'container_port': 8086},"
            + " {'name': 'http', 'container_port': 9000}]"));
        assertThatThrownBy(() -> validate(main2, list("[{'name': 'b', 'image': 'x:1',"
            + " 'ports': [{'container_port': 9000}]}]")))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("conflicts with the main");
        // Given a distinct port: accepted
        validate(main1, list("[{'name': 'b', 'image': 'x:1', 'ports': [{'container_port': 8321}]}]"));
    }

    @Test
    void validatePodContainers_siblingPortConflict_rejected() {
        assertThatThrownBy(() -> validate(null, list("[{'name': 'a', 'image': 'x:1',"
            + " 'ports': [{'container_port': 8321}]}, {'name': 'b', 'image': 'x:1',"
            + " 'ports': [{'container_port': 8321}]}]")))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("differ from each other");
    }

    @Test
    void validatePodContainers_sidecarNameEqualsMain_rejected() {
        assertThatThrownBy(() -> validate(null, list("[{'name': 'agent', 'image': 'x:1'}]")))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("conflicts with the main");
    }

    @Test
    void validatePodContainers_mainMountPathConflictsInclNfs_rejected() {
        Map<String, Object> main = with(mainFull(), "host_path_mounts",
            list("[{'host_path': '/h', 'mount_path': '/mnt/nfs'}]"));
        assertThatThrownBy(() -> validate(main, null))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("mount_path");
        Map<String, Object> main2 = with(mainFull(), "configmap_mounts",
            list("[{'config_map_name': 'cm', 'mount_path': '/var/lib/agent'}]"));
        assertThatThrownBy(() -> validate(main2, null))
            .isInstanceOf(InvalidParams.class).hasMessageContaining("mount_path");
    }

    @Test
    void findContainerConflict_pure_predicate() {
        PodContainers valid = validate(null, List.of(jiuwenbox()));
        assertThat(Containers.findContainerConflict(valid.main(), valid.sidecars())).isEmpty();
        Map<String, Object> clash = with(valid.main(), "name", "jiuwenbox");
        assertThat(Containers.findContainerConflict(clash, valid.sidecars())).isPresent();
        List<Map<String, Object>> portClash = new ArrayList<>();
        for (Map<String, Object> sc : valid.sidecars()) {
            portClash.add(with(sc, "ports", list("[{'name': null, 'container_port': 8086}]")));
        }
        assertThat(Containers.findContainerConflict(valid.main(), portClash)).isPresent();
    }

    // -------------------------------------------------------------- lenient normalisation

    @Test
    void normalizeContainer_mainBadValues_fallBackToDefault() {
        Map<String, Object> defaults = Containers.defaultMainContainer();
        assertThat(Containers.normalizeContainer(null, Containers.MAIN_ROLE)).contains(defaults);
        assertThat(Containers.normalizeContainer("garbage", Containers.MAIN_ROLE)).contains(defaults);
        assertThat(Containers.normalizeContainer(map("{'image': ''}"), Containers.MAIN_ROLE)).contains(defaults);
        assertThat(Containers.normalizeContainer(map("{}"), Containers.MAIN_ROLE)).contains(defaults);
        // A valid value is canonicalised as usual
        assertThat(Containers.normalizeContainer(mainFull(), Containers.MAIN_ROLE)).contains(mainFull());
    }

    @Test
    void normalizeContainer_sidecarBadValues_dropped() {
        assertThat(Containers.normalizeContainer(null, Containers.SIDECAR_ROLE)).isEmpty();
        assertThat(Containers.normalizeContainer(map("{'name': 'b'}"), Containers.SIDECAR_ROLE)).isEmpty();
        assertThat(Containers.normalizeContainer(map("{'name': 'b', 'image': 'x:1'}"), Containers.SIDECAR_ROLE))
            .contains(Containers.canonicalContainer(map("{'name': 'b', 'image': 'x:1'}"), "sidecars[n]",
                Containers.SIDECAR_ROLE));
    }

    @Test
    void normalizeContainers_corruptInput_tolerated() {
        assertThat(Containers.normalizeContainers(null)).isNull();
        assertThat(Containers.normalizeContainers(List.of())).isNull();
        assertThat(Containers.normalizeContainers("garbage")).isNull();
        assertThat(Containers.normalizeContainers(list("[null, 'x', 42]"))).isNull();
        // Bad items dropped + sorted by name
        assertThat(Containers.normalizeContainers(list("[{'garbage': 1}, {'name': 'b', 'image': 'x:1'},"
            + " {'name': 'a', 'image': 'x:1'}]"))).extracting(sc -> sc.get("name")).containsExactly("a", "b");
    }

    @Test
    void defaultMainContainer_shape_fullKeysEmptyImage() {
        Map<String, Object> defaults = Containers.defaultMainContainer();
        assertThat(defaults.keySet()).containsExactlyInAnyOrderElementsOf(
            canonical(map("{'name': 'x', 'image': 'y'}"), Containers.MAIN_ROLE).keySet());
        assertThat(defaults).containsEntry("image", "").containsEntry("name", "agent");
        assertThat(defaults.get("ports")).isEqualTo(maps("[{'name': 'sse', 'container_port': 8080}]"));
    }

    // -------------------------------------------------------------- derivation helpers

    @Test
    void mainSsePortAndHealthPath_helpers_withFallbacks() {
        assertThat(Containers.mainSsePort(mainFull())).isEqualTo(8086);
        assertThat(Containers.mainHealthPath(mainFull())).isEqualTo("/api/v1/health");
        assertThat(Containers.mainSsePort(null)).isEqualTo(8080);
        assertThat(Containers.mainSsePort(map("{}"))).isEqualTo(8080);
        assertThat(Containers.mainHealthPath(null)).isEqualTo("/health");
        assertThat(Containers.mainHealthPath(map("{}"))).isEqualTo("/health");
    }

    // -------------------------------------------------------------- normalize_pod_spec (fingerprint bearing)

    @Test
    @SuppressWarnings("unchecked")
    void normalizePodSpec_missingKeys_filledWithoutChangingValues() {
        // Given a minimal spec and its full canonical form
        Map<String, Object> minimal = map("{'main_container': {'name': 'agent', 'image': 'img:1'},"
            + " 'sidecars': [{'name': 'b', 'image': 'y:1'}]}");
        Map<String, Object> fullForm = new LinkedHashMap<>();
        fullForm.put("main_container", canonical(map("{'name': 'agent', 'image': 'img:1'}"), Containers.MAIN_ROLE));
        fullForm.put("sidecars", List.of(canonical(map("{'name': 'b', 'image': 'y:1'}"),
            Containers.SIDECAR_ROLE)));
        // When / Then
        assertThat(ver(minimal)).isEqualTo(ver(fullForm));
        // Given an old cache from "before a future field was added": default-valued keys removed
        Map<String, Object> trimmedMain = new LinkedHashMap<>((Map<String, Object>) fullForm.get("main_container"));
        trimmedMain.keySet().removeAll(List.of("ports", "resources", "readiness_probe"));
        Map<String, Object> trimmedSc = new LinkedHashMap<>(
            ((List<Map<String, Object>>) fullForm.get("sidecars")).get(0));
        trimmedSc.remove("security_context");
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("main_container", trimmedMain);
        legacy.put("sidecars", List.of(trimmedSc));
        assertThat(ver(legacy)).isEqualTo(ver(fullForm));
    }

    @Test
    void normalizePodSpec_differentValues_differentFingerprints() {
        // Legal different values must never collide (over-normalisation would reuse old pods)
        String base = ver(spec(null, null));
        assertThat(base).isNotEqualTo(ver(spec(with(mainFull(), "image", "agentserver:2.2"), null)));
        assertThat(base).isNotEqualTo(ver(spec(null, list("[{'name': 'b', 'image': 'x:1'}]"))));
        Map<String, Object> probe = new LinkedHashMap<>(Containers.MAIN_PROBE_DEFAULT);
        probe.put("period", 7);
        assertThat(base).isNotEqualTo(ver(spec(with(mainFull(), "readiness_probe", probe), null)));
    }

    @Test
    void normalizePodSpec_keyAndListOrder_stable() {
        Map<String, Object> revMain = reversedKeys(mainFull());
        Map<String, Object> revSc = reversedKeys(jiuwenbox());
        assertThat(ver(spec(revMain, List.of(jiuwenbox(), map("{'name': 'a-box', 'image': 'x:1'}")))))
            .isEqualTo(ver(spec(null, List.of(map("{'name': 'a-box', 'image': 'x:1'}"), revSc))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void normalizePodSpec_garbage_toleratedAndUnknownKeysKept() {
        // Bad container sections do not explode; unknown keys are kept (visible in the fingerprint)
        Map<String, Object> out = Containers.normalizePodSpec(map("{'main_container': 'garbage',"
            + " 'sidecars': [{'name': 'b'}, 'x'], 'namespace': 'default'}"));
        assertThat(out).containsEntry("main_container", "garbage").containsEntry("namespace", "default");
        out = Containers.normalizePodSpec(map("{'main_container': {'name': 'agent', 'image': 'x:1',"
            + " 'future_key': 1}}"));
        assertThat((Map<String, Object>) out.get("main_container")).containsEntry("future_key", 1);
        // A bad sidecar item (no image) is dropped; valid items are filled
        out = Containers.normalizePodSpec(map("{'sidecars': [{'name': 'b', 'image': 'y'}, {'image': 'y'}]}"));
        List<Map<String, Object>> sidecars = (List<Map<String, Object>>) out.get("sidecars");
        assertThat(sidecars).extracting(sc -> sc.get("name")).containsExactly("b");
        assertThat(((Map<?, ?>) sidecars.get(0).get("readiness_probe")).get("period")).isEqualTo(10);
    }

    // -------------------------------------------------------------- deploy_ver baseline freeze (bearing)

    private static Template template(Map<String, Object> main, List<Map<String, Object>> sidecars) {
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", "x");
        kwargs.put("main_container", main);
        kwargs.put("sidecars", sidecars);
        return Template.fromKwargs(kwargs);
    }

    @Test
    void deployVer_canonicalBaseline_frozen() {
        // Frozen against the real fingerprints of unmodified develop f74cd06 (empty_dir_mounts included); a
        // drift here would be a non-additive formula change = a full fake A-class sunset.
        PodContainers plain = Containers.validatePodContainers(map("{'name': 'agent', 'image': 'img:1'}"),
            List.of(), "t");
        assertThat(template(plain.main(), null).deployVer()).isEqualTo("b898eaf85996a46f");
        PodContainers withSidecar = Containers.validatePodContainers(map("{'name': 'agent', 'image': 'img:1'}"),
            list("[{'name': 'jiuwenbox', 'image': 'box:1', 'ports': [{'name': null, 'container_port': 8321}],"
                + " 'env': {'A': 'b'}, 'host_path_mounts': [{'host_path': '/h', 'mount_path': '/m'}]}]"), "t");
        assertThat(template(withSidecar.main(), withSidecar.sidecars()).deployVer()).isEqualTo("b51b9b791b45e43c");
        PodContainers withEnv = Containers.validatePodContainers(
            map("{'name': 'agent', 'image': 'img:1', 'env': {'K': 'v'}}"), List.of(), "t");
        assertThat(template(withEnv.main(), null).deployVer()).isEqualTo("b60995704c5fbb11");
    }

    @Test
    void deployVer_sidecarChange_changes() {
        PodContainers one = Containers.validatePodContainers(map("{'name': 'agent', 'image': 'img:1'}"),
            list("[{'name': 'b', 'image': 'x:1'}]"), "t");
        Map<String, Object> changed = with(one.sidecars().get(0), "env", map("{'A': '1'}"));
        assertThat(template(one.main(), one.sidecars()).deployVer())
            .isNotEqualTo(template(new LinkedHashMap<>(one.main()), List.of(changed)).deployVer());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deployVer_keyOrderAndSidecarOrder_unchanged() {
        PodContainers pc = Containers.validatePodContainers(
            map("{'name': 'agent', 'image': 'img:1', 'env': {'A': '1', 'B': '2'}}"),
            list("[{'name': 'b', 'image': 'x:1'}, {'name': 'a', 'image': 'y:1'}]"), "t");
        Template t1 = template(pc.main(), pc.sidecars());
        Map<String, Object> mainRev = reversedKeys(pc.main());
        mainRev.put("env", reversedKeys((Map<String, Object>) pc.main().get("env")));
        List<Map<String, Object>> scRev = new ArrayList<>();
        for (Map<String, Object> sc : pc.sidecars()) {
            scRev.add(0, new LinkedHashMap<>(sc));
        }
        assertThat(t1.deployVer()).isEqualTo(template(mainRev, scRev).deployVer());
    }

    @Test
    void template_sidecarsEmptyList_normalisedToNone() {
        PodContainers pc = Containers.validatePodContainers(map("{'name': 'agent', 'image': 'img:1'}"),
            List.of(), "t");
        Template empty = template(new LinkedHashMap<>(pc.main()), List.of());
        Template none = template(new LinkedHashMap<>(pc.main()), null);
        assertThat(empty.sidecars()).isNull();
        assertThat(empty).isEqualTo(none);
        assertThat(empty.deployVer()).isEqualTo(none.deployVer());
    }
}
