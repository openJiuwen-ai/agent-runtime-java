/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.mainContainer;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.payload;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.podSpec;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.scope;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.seed;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.seedTemplate;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.splitPayload;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.splitTpl;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.tpl;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.InvalidParams;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Port of tests/session_manager/test_config_store.py, container cases: init sidecars, sidecars (multi-container),
 * node_name / run_as_user / run_as_group, mounts, {@code template_from_row} fail-closed hydration and the
 * three-part contract (container table split).
 *
 * @since 2026-12-18
 */
class ConfigStoreContainersTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private SmRuntimeFixture rt;

    @BeforeEach
    void setUp() {
        rt = SmRuntimeFixture.full();
    }

    @AfterEach
    void tearDown() {
        rt.close();
    }

    /** Python {@code _SIDECAR}. */
    private static Map<String, Object> sidecarBox() {
        return map(
                "name", "jiuwenbox",
                "image", "jiuwenbox-amd64:0.0.1",
                "port", 8321,
                "env", map("JIUWENBOX_LISTEN", "tcp://0.0.0.0:8321"),
                "privileged", true,
                "capabilities_add", List.of("SYS_ADMIN", "NET_ADMIN"),
                "seccomp_unconfined", true,
                "apparmor_unconfined", true,
                "host_path_mounts", List.of(map("host_path", "/sys/fs/cgroup", "mount_path", "/sys/fs/cgroup")),
                "readiness_probe_type", "tcp");
    }

    /** Python {@code _SIDECAR_CANONICAL}: wire to canonical with every default key filled. */
    private static Map<String, Object> sidecarCanonical() {
        return map(
                "name", "jiuwenbox",
                "image", "jiuwenbox-amd64:0.0.1",
                "image_pull_policy", "IfNotPresent",
                "command", null,
                "args", null,
                "ports", List.of(map("name", null, "container_port", 8321)),
                "env", map("JIUWENBOX_LISTEN", "tcp://0.0.0.0:8321"),
                "env_from", null,
                "resources", map("cpu_request", null, "memory_request", null, "cpu_limit", null,
                        "memory_limit", null),
                "security_context", map("run_as_user", null, "run_as_group", null, "privileged", true,
                        "capabilities_add", List.of("NET_ADMIN", "SYS_ADMIN"),
                        "capabilities_drop", List.of(),
                        "seccomp_unconfined", true,
                        "apparmor_unconfined", true),
                "host_path_mounts", List.of(map("host_path", "/sys/fs/cgroup", "mount_path", "/sys/fs/cgroup",
                        "read_only", false, "host_path_type", null)),
                "configmap_mounts", List.of(), "pvc_mounts", List.of(), "nfs_mounts", List.of(),
                "empty_dir_mounts", List.of(), "secret_mounts", List.of(), "csi_mounts", List.of(),
                "readiness_probe", map("probe_type", "tcp", "path", "/health", "initial_delay", 5, "period", 10,
                        "timeout", 3, "command", null),
                "restart_policy", null);
    }

    /** Python {@code _sidecar(name, port)}: minimal sidecar (tcp probe needs a port). */
    private static Map<String, Object> sidecar(String name, int port) {
        return map("name", name, "image", name + ":1", "port", port, "readiness_probe_type", "tcp");
    }

    /** Normalises a JSON-compatible structure (numbers as long) so Python-style equality holds. */
    private static Object norm(Object value) {
        try {
            return JSON.readValue(JSON.writeValueAsString(value), Object.class);
        } catch (JsonProcessingException exc) {
            throw new IllegalStateException(exc);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> templates(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("templates");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> containers(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("containers");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sidecarsOf(Map<String, Object> podSpec) {
        return (List<Map<String, Object>>) podSpec.get("sidecars");
    }

    private Template template(String templateId) {
        return rt.configStore.getTemplate(templateId).orElseThrow();
    }

    private Map<String, Object> lastDeployed() {
        return rt.k8s.deployedSpecs.get(rt.k8s.deployedSpecs.size() - 1);
    }

    // -------------------------------------------------------------- init sidecars

    private static Map<String, Object> initPayload(String tid, List<Map<String, Object>> sidecars) {
        Map<String, Object> body = payload(List.of(tpl(tid, "sidecars", sidecars)), List.of(scope(SCOPE, tid)));
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < sidecars.size(); i++) {
            ids.add("c-" + tid + "-sc" + i);
        }
        templates(body).get(0).put("init_sidecar_container_ids", ids);
        return body;
    }

    @Test
    void configSync_initSidecars_roundTripInDeclaredOrder() {
        // Given: init order (sc2, sc0) differs from the sidecar order
        Map<String, Object> body = payload(List.of(tpl("tpl-init", "sidecars",
                        List.of(sidecar("alpha", 9100), sidecar("beta", 9101), sidecar("gamma", 9102)))),
                List.of(scope(SCOPE, "tpl-init")));
        templates(body).get(0).put("init_sidecar_container_ids", List.of("c-tpl-init-sc2", "c-tpl-init-sc0"));
        for (Map<String, Object> container : containers(body)) {
            if (Set.of("c-tpl-init-sc2", "c-tpl-init-sc0").contains(container.get("container_id"))) {
                container.put("restartPolicy", "Always");
            }
        }

        // When
        rt.configStore.configSync(body);

        // Then
        Template t = template("tpl-init");
        assertThat(t.initSidecars()).extracting(sc -> sc.get("name")).containsExactly("gamma", "alpha");
        assertThat(t.initSidecars()).extracting(sc -> sc.get("restart_policy")).containsExactly("Always", "Always");
        assertThat(t.sidecars()).extracting(sc -> sc.get("name")).containsExactly("beta");
    }

    static Stream<Arguments> badInitIds() {
        return Stream.of(
                Arguments.of("c-tpl-init-sc0", "must be a list of container ids"),
                Arguments.of(List.of("c-tpl-init-sc0", "c-tpl-init-sc0"), "has duplicates"),
                Arguments.of(List.of("c-unbound"), "must also be listed in sidecar_container_ids"));
    }

    @ParameterizedTest
    @MethodSource("badInitIds")
    void configSync_badInitSidecarIds_throwsInvalidParams(Object initIds, String error) {
        // Given
        Map<String, Object> body = payload(List.of(tpl("tpl-init", "sidecars", List.of(sidecar("alpha", 9100)))),
                List.of(scope(SCOPE, "tpl-init")));
        templates(body).get(0).put("init_sidecar_container_ids", initIds);

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configSync(body))
                .isInstanceOf(InvalidParams.class).hasMessageContaining(error);
    }

    @Test
    void configSync_duplicateSidecarNamesWithInit_throwsInvalidParams() {
        // Given: two sidecars named "agent", only sc0 marked init
        Map<String, Object> body = payload(List.of(tpl("tpl-dup", "sidecars",
                        List.of(sidecar("agent", 9100), sidecar("agent", 9101)))),
                List.of(scope(SCOPE, "tpl-dup")));
        templates(body).get(0).put("init_sidecar_container_ids", List.of("c-tpl-dup-sc0"));

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configSync(body))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("duplicate container names");
    }

    @Test
    void configSync_nonAlwaysInitRestartPolicy_throwsInvalidParams() {
        // Given
        Map<String, Object> body = initPayload("tpl-rp", List.of(sidecar("helper", 9100)));
        for (Map<String, Object> container : containers(body)) {
            if ("c-tpl-rp-sc0".equals(container.get("container_id"))) {
                container.put("restartPolicy", "OnFailure");
            }
        }

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configSync(body))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("restart_policy");
    }

    // -------------------------------------------------------------- sidecars (multi-container)

    @Test
    void configSync_sidecars_persistAndRoundTripCanonical() throws JsonProcessingException {
        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-box", "sidecars", List.of(sidecarBox()))),
                List.of(scope(SCOPE, "tpl-box"))));

        // Then
        Template t = template("tpl-box");
        assertThat(norm(t.sidecars())).isEqualTo(norm(List.of(sidecarCanonical())));
        Map<String, Object> subset = t.deploySubset();
        assertThat(subset.get("sidecars")).isEqualTo(t.sidecars());
        Map<?, ?> roundTripped = JSON.readValue(JSON.writeValueAsString(subset), Map.class);
        assertThat(((Map<?, ?>) ((List<?>) roundTripped.get("sidecars")).get(0)).get("name")).isEqualTo("jiuwenbox");
        assertThat(rt.poolPushes).isNotEmpty();
        Object[] lastPush = rt.poolPushes.get(rt.poolPushes.size() - 1);
        assertThat(podSpec(lastPush)).isNotNull();
        assertThat(podSpec(lastPush).get("sidecars")).isEqualTo(t.sidecars());
    }

    @Test
    void configSync_invalidSidecarKey_throwsWithoutSideEffect() {
        // Given: misspelled securityContext key
        Map<String, Object> body = map(
                "containers", List.of(mainContainer(),
                        map("container_id", "c-bad-sc", "name", "box", "image", "x:1",
                                "securityContext", map("capabilitesAdd", List.of("SYS_ADMIN")))),
                "templates", List.of(splitTpl("tpl-bad", "c-main-1", List.of("c-bad-sc"))),
                "scopes", List.of(scope(SCOPE, "tpl-bad")));

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configSync(body))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("unknown keys");
        assertThat(rt.configStore.getTemplate("tpl-bad")).isEmpty();
    }

    // -------------------------------------------------------------- node_name / run_as_user / run_as_group

    @Test
    @SuppressWarnings("unchecked")
    void configSync_podPlacingFields_persistAndEnterDeploySubset() {
        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-pin", "node_name", "ecs-38b3-0001",
                "run_as_user", 1000, "run_as_group", 1000)), List.of(scope(SCOPE, "tpl-pin"))));

        // Then
        Template t = template("tpl-pin");
        Map<String, Object> secctx = (Map<String, Object>) t.mainContainer().get("security_context");
        assertThat(t.nodeName()).isEqualTo("ecs-38b3-0001");
        assertThat(((Number) secctx.get("run_as_user")).intValue()).isEqualTo(1000);
        assertThat(((Number) secctx.get("run_as_group")).intValue()).isEqualTo(1000);
        Map<String, Object> subset = t.deploySubset();
        assertThat(subset.get("node_name")).isEqualTo("ecs-38b3-0001");
        Map<String, Object> subsetMain = (Map<String, Object>) subset.get("main_container");
        assertThat(((Number) ((Map<String, Object>) subsetMain.get("security_context")).get("run_as_user"))
                .intValue()).isEqualTo(1000);
    }

    @Test
    void configSync_malformedPodPlacingFields_throwWithoutSideEffect() {
        Object[][] cases = {
            {"run_as_user", true, "must be an integer"},
            {"run_as_user", "abc", "must be an integer"},
            {"run_as_user", -1, "must be an integer"},
            {"run_as_group", -2, "must be an integer"},
            {"node_name", "bad node", "must be a hostname"},
            {"node_name", "a".repeat(254), "must be a hostname"},
            {"node_name", 123, "must be a hostname"},
        };
        for (Object[] c : cases) {
            // When / Then
            assertThatThrownBy(() -> rt.configStore.configSync(payload(List.of(tpl("tpl-bad", c[0], c[1])),
                    List.of(scope(SCOPE, "tpl-bad")))))
                    .as("%s=%s", c[0], c[1])
                    .isInstanceOf(InvalidParams.class).hasMessageContaining((String) c[2]);
            assertThat(rt.configStore.getTemplate("tpl-bad")).isEmpty();
        }
    }

    @Test
    void configSync_emptyNodeName_isUnset() {
        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-plain", "node_name", "")),
                List.of(scope(SCOPE, "tpl-plain"))));

        // Then
        Template t = template("tpl-plain");
        assertThat(t.nodeName()).isNull();
        assertThat(t.deploySubset().get("node_name")).isNull();
    }

    @Test
    void configSync_nodeNameChange_changesDeployVer() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-a", "node_name", "node-1")),
                List.of(scope(SCOPE, "tpl-a"))));
        String before = template("tpl-a").deployVer();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-a", "node_name", "node-2")),
                List.of(scope(SCOPE, "tpl-a"))));

        // Then
        assertThat(template("tpl-a").deployVer()).isNotEqualTo(before);
    }

    @Test
    void configSync_sidecarImageChange_classASunset() {
        // Given
        seed(rt, "sidecars", List.of(sidecarBox()));
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();
        rt.poolPushes.clear();
        Map<String, Object> upgraded = new LinkedHashMap<>(sidecarBox());
        upgraded.put("image", "jiuwenbox-amd64:0.0.2");

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1", "sidecars", List.of(upgraded))),
                List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        Map<String, String> cfg = rt.rmState.loadScopeConfig(SCOPE);
        assertThat(cfg.get("deploy_ver")).isNotEmpty();
        Map<String, Object> result = rt.route("sess_2");
        assertThat(rt.smState.podDeployVer(SCOPE, (String) result.get("pod_id"))).isEqualTo(cfg.get("deploy_ver"));
        assertThat(sidecarsOf(lastDeployed()).get(0).get("image")).isEqualTo("jiuwenbox-amd64:0.0.2");
    }

    @Test
    void configSync_sidecarsRemoved_classASunset() {
        // Given
        seed(rt, "sidecars", List.of(sidecarBox()));
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1")), List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        rt.route("sess_2");
        assertThat(lastDeployed().get("sidecars")).isNull();
    }

    // -------------------------------------------------------------- template_from_row (fail-closed)

    private static Map<String, Object> baseRow() {
        Map<String, Object> base = new HashMap<>();
        for (String column : ConfigStoreModule.COLUMN_OF.values()) {
            base.put(column, null);
        }
        return base;
    }

    @Test
    void templateFromRow_legacyInlineRow_returnsEmpty() {
        // Given: no main_container_id
        Map<String, Object> row = baseRow();
        row.put("template_id", "tpl-legacy");

        // When / Then
        assertThat(ConfigStoreModule.templateFromRow(row, null)).isEmpty();
    }

    @Test
    void templateFromRow_initRefNotInSidecars_returnsEmpty() {
        // Given: hand-edited init column referencing an existing but unbound container
        Map<String, Object> row = baseRow();
        row.put("template_id", "tpl-init");
        row.put("main_container_id", "c-main-1");
        row.put("sidecar_container_ids", List.of("c-side-1"));
        row.put(ConfigStoreModule.INIT_SIDECAR_CONTAINER_IDS_COLUMN, List.of("c-side-2"));
        Map<String, Map<String, Object>> byId = Map.of(
                "c-main-1", ContainerSpec.parseContainerSpec(map("container_id", "c-main-1", "image", "i:1"),
                        "c", "main"),
                "c-side-1", ContainerSpec.parseContainerSpec(
                        map("container_id", "c-side-1", "name", "box", "image", "i:1"), "c", "sidecar"),
                "c-side-2", ContainerSpec.parseContainerSpec(
                        map("container_id", "c-side-2", "name", "ghost", "image", "i:1"), "c", "sidecar"));

        // When / Then
        assertThat(ConfigStoreModule.templateFromRow(row, byId)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void templateFromRow_corruptContainerSection_returnsEmpty() {
        // Given
        Map<String, Object> row = baseRow();
        row.put("template_id", "tpl-x");
        row.put("main_container_id", "c-main-1");
        Map<String, Object> spec = ContainerSpec.parseContainerSpec(
                map("container_id", "c-main-1", "image", "i:1"), "c", "main");
        Map<String, Object> bad = new LinkedHashMap<>(spec);
        bad.put("volume_mounts", List.of(map("name", "ghost", "mount_path", "/g")));

        // When / Then: a mount referencing a missing volume fails canonical validation
        assertThat(ConfigStoreModule.templateFromRow(row, Map.of("c-main-1", bad))).isEmpty();
        Template out = ConfigStoreModule.templateFromRow(row, Map.of("c-main-1", new LinkedHashMap<>(spec)))
                .orElseThrow();
        assertThat((List<Object>) out.mainContainer().get("host_path_mounts")).isEmpty();
    }

    @Test
    void route_sidecarTemplate_carriesCanonicalSidecarsEndToEnd() throws JsonProcessingException {
        // Given
        seed(rt, "sidecars", List.of(sidecarBox()));

        // When
        Map<String, Object> result = rt.route("sess-e2e");

        // Then
        assertThat(result.get("pod_id")).isNotNull();
        assertThat(rt.k8s.deployedSpecs).isNotEmpty();
        assertThat(norm(rt.k8s.deployedSpecs.get(0).get("sidecars"))).isEqualTo(norm(List.of(sidecarCanonical())));
        Map<?, ?> cached = JSON.readValue(rt.rmState.loadScopeConfig(SCOPE).get("pod_spec_json"), Map.class);
        assertThat(cached.get("sidecars")).isEqualTo(norm(List.of(sidecarCanonical())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void configSync_agentAndSidecarMounts_roundTripCanonical() throws JsonProcessingException {
        // Given
        Map<String, Object> box = new LinkedHashMap<>(sidecarBox());
        box.put("configmap_mounts", List.of(map("config_map_name", "box-policy",
                "mount_path", "/etc/box/policy.yaml", "sub_path", "policy.yaml")));

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-mnt",
                "agent_host_path_mounts", List.of(map("host_path", "/host/c", "mount_path", "/etc/host")),
                "agent_configmap_mounts", List.of(map("config_map_name", "agent-cm",
                        "mount_path", "/etc/agent/config.yaml", "sub_path", "config.yaml")),
                "agent_pvc_mounts", List.of(map("claim_name", "agent-data", "mount_path", "/data")),
                "sidecars", List.of(box))), List.of(scope(SCOPE, "tpl-mnt"))));

        // Then
        Template t = template("tpl-mnt");
        Map<String, Object> main = t.mainContainer();
        assertThat(norm(main.get("host_path_mounts"))).isEqualTo(norm(List.of(map("host_path", "/host/c",
                "mount_path", "/etc/host", "read_only", false, "host_path_type", null))));
        List<Map<String, Object>> cm = (List<Map<String, Object>>) main.get("configmap_mounts");
        assertThat(cm.get(0).get("sub_path")).isEqualTo("config.yaml");
        assertThat(cm.get(0).get("read_only")).isEqualTo(true);
        assertThat(norm(main.get("pvc_mounts"))).isEqualTo(norm(List.of(map("claim_name", "agent-data",
                "mount_path", "/data", "read_only", false))));
        List<Map<String, Object>> scCm = (List<Map<String, Object>>) t.sidecars().get(0).get("configmap_mounts");
        assertThat(scCm.get(0).get("config_map_name")).isEqualTo("box-policy");
        Map<String, Object> subset = t.deploySubset();
        JSON.readValue(JSON.writeValueAsString(subset), Map.class);
        assertThat(((Map<String, Object>) subset.get("main_container")).get("pvc_mounts"))
                .isEqualTo(main.get("pvc_mounts"));
    }

    @Test
    void configSync_agentMountChange_classASunset() {
        // Given
        seed(rt, "agent_configmap_mounts", List.of(map("config_map_name", "cm-1", "mount_path", "/cfg")));
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1", "agent_configmap_mounts",
                List.of(map("config_map_name", "cm-2", "mount_path", "/cfg")))), List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
    }

    // -------------------------------------------------------------- three-part contract (container table split)

    @Test
    void configSync_splitContract_deployVerIdenticalToInlineTemplate() {
        // Given: three-part push with sidecar + env + resources + probe + mounts
        List<Map<String, Object>> containerList = List.of(
                mainContainer(
                        "env", List.of(map("name", "K", "value", "v")),
                        "resources", map("requests", map("cpu", "500m")),
                        "securityContext", map("runAsUser", 1000),
                        "readinessProbe", map("httpGet", map("path", "/api/v1/health"), "periodSeconds", 7),
                        "volumeMounts", List.of(map("name", "cfg", "mountPath", "/etc/agent"))),
                map("container_id", "c-box-1", "name", "jiuwenbox", "image", "box:1",
                        "ports", List.of(map("containerPort", 8321)), "securityContext", map("privileged", true),
                        "volumeMounts", List.of(map("name", "hp", "mountPath", "/m"))));
        List<Map<String, Object>> templateList = List.of(splitTpl("tpl-x", "c-main-1", List.of("c-box-1"),
                "volumes", List.of(map("name", "cfg", "configMap", map("name", "agent-cm")),
                        map("name", "hp", "hostPath", map("path", "/h")))));

        // When
        rt.configStore.configSync(splitPayload(containerList, templateList));
        Template split = template("tpl-x");
        Template inline = Template.fromKwargs(map(
                "template_id", "tpl-x",
                "main_container", map(
                        "name", "agent", "image", "agentserver:1.0",
                        "ports", List.of(map("name", "sse", "container_port", 8086)),
                        "env", map("K", "v"),
                        "resources", map("cpu_request", "500m"),
                        "security_context", map("run_as_user", 1000),
                        "readiness_probe", map("probe_type", "http", "path", "/api/v1/health", "period", 7),
                        "configmap_mounts", List.of(map("config_map_name", "agent-cm", "mount_path", "/etc/agent"))),
                "sidecars", List.of(map(
                        "name", "jiuwenbox", "image", "box:1",
                        "ports", List.of(map("name", null, "container_port", 8321)),
                        "security_context", map("privileged", true),
                        "host_path_mounts", List.of(map("host_path", "/h", "mount_path", "/m"))))));

        // Then
        assertThat(split.deployVer()).isEqualTo(inline.deployVer());
        assertThat(norm(Routing.templateToJson(split))).isEqualTo(norm(Routing.templateToJson(inline)));
    }

    @Test
    void configSync_splitPayload_persistsRowsAndRoutes() {
        // When
        Map<String, Object> result = rt.configStore.configSync(splitPayload(List.of(mainContainer()),
                List.of(splitTpl("tpl-s"))));

        // Then
        assertThat(result.get("containers_synced")).isEqualTo(1);
        assertThat(result.get("containers_deleted")).isEqualTo(0);
        Map<String, Object> row = rt.db.get(ConfigStoreModule.TEMPLATE_TABLE, Map.of("template_id", "tpl-s"))
                .orElseThrow();
        assertThat(row.get("main_container_id")).isEqualTo("c-main-1");
        assertThat(row.get("sidecar_container_ids")).isNull();
        assertThat(row.get("volumes")).isNull();
        Map<String, Object> crow = rt.db.get(ConfigStoreModule.CONTAINER_TABLE, Map.of("container_id", "c-main-1"))
                .orElseThrow();
        assertThat(crow.get("image")).isEqualTo("agentserver:1.0");
        assertThat((String) rt.route("s1").get("pod_sse_url")).startsWith("http://");
    }

    @Test
    @SuppressWarnings("unchecked")
    void configSync_secretVolume_reachesDatabaseAndRm() {
        // Given
        Map<String, Object> body = splitPayload(List.of(mainContainer(
                        "env", List.of(map("name", "SSL_CERT_FILE", "value", "/etc/ca/ca.pem")),
                        "volumeMounts", List.of(map("name", "ca", "mountPath", "/etc/ca")))),
                List.of(splitTpl("tpl-secret", "volumes", List.of(map("name", "ca", "secret", map(
                        "secretName", "shared-ca", "items", List.of(map("key", "root.pem", "path", "ca.pem"))))))));

        // When
        rt.configStore.configSync(body);

        // Then
        Map<String, Object> row = rt.db.get(ConfigStoreModule.TEMPLATE_TABLE, Map.of("template_id", "tpl-secret"))
                .orElseThrow();
        assertThat(((List<Map<String, Object>>) row.get("volumes")).get(0).get("secret_name")).isEqualTo("shared-ca");
        Template template = template("tpl-secret");
        rt.route("secret-session");
        Map<String, Object> spec = rt.k8s.deployedSpecs.get(0);
        Map<String, Object> specMain = (Map<String, Object>) spec.get("main_container");
        assertThat(norm(specMain.get("secret_mounts"))).isEqualTo(norm(template.mainContainer().get("secret_mounts")));
        assertThat(((List<Map<String, Object>>) specMain.get("secret_mounts")).get(0).get("read_only"))
                .isEqualTo(true);
        assertThat(((Map<String, Object>) specMain.get("env")).get("SSL_CERT_FILE")).isEqualTo("/etc/ca/ca.pem");
    }

    @Test
    @SuppressWarnings("unchecked")
    void configSync_containerImageChange_updatesDeployVerAndPushesNewSpec() {
        // Given
        rt.configStore.configSync(splitPayload(List.of(mainContainer()), List.of(splitTpl("tpl-a"))));
        Template old = template("tpl-a");

        // When
        rt.configStore.configSync(splitPayload(List.of(mainContainer("image", "agentserver:2.0")),
                List.of(splitTpl("tpl-a"))));

        // Then
        Template updated = template("tpl-a");
        assertThat(updated.deployVer()).isNotEqualTo(old.deployVer());
        assertThat(updated.agentImage()).isEqualTo("agentserver:2.0");
        Map<String, Object> spec = podSpec(rt.poolPushes.get(rt.poolPushes.size() - 1));
        assertThat(((Map<String, Object>) spec.get("main_container")).get("image")).isEqualTo("agentserver:2.0");
    }

    @Test
    void configSync_containerNoLongerReferenced_garbageCollected() {
        // Given: an unreferenced container rejects the whole payload
        assertThatThrownBy(() -> rt.configStore.configSync(splitPayload(
                List.of(mainContainer(), ConfigStoreTestSupport.mainContainerWithId("c-unused")), List.of(splitTpl("tpl-g")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("not referenced");
        rt.configStore.configSync(splitPayload(
                List.of(mainContainer(), map("container_id", "c-box-9", "name", "box9", "image", "b:1")),
                List.of(splitTpl("tpl-g", "c-main-1", List.of("c-box-9")))));

        // When: the sidecar reference is dropped
        Map<String, Object> result = rt.configStore.configSync(splitPayload(List.of(mainContainer()),
                List.of(splitTpl("tpl-g"))));

        // Then
        assertThat(result.get("containers_deleted")).isEqualTo(1);
        assertThat(rt.db.get(ConfigStoreModule.CONTAINER_TABLE, Map.of("container_id", "c-box-9"))).isEmpty();
    }

    @Test
    void configSync_containerSharedAcrossTemplates_hydratesEach() {
        // Given
        List<Map<String, Object>> containerList = List.of(
                mainContainer("volumeMounts", List.of(map("name", "hp", "mountPath", "/m"))),
                map("container_id", "c-s", "name", "sharer", "image", "s:1"));
        List<Map<String, Object>> volumes = List.of(map("name", "hp", "hostPath", map("path", "/h")));

        // When
        rt.configStore.configSync(splitPayload(containerList, List.of(
                splitTpl("tpl-1", "c-main-1", List.of("c-s"), "volumes", volumes),
                splitTpl("tpl-2", "c-main-1", List.of("c-s"), "volumes", volumes))));

        // Then
        for (String tid : List.of("tpl-1", "tpl-2")) {
            Template t = template(tid);
            assertThat(norm(t.mainContainer().get("host_path_mounts"))).isEqualTo(norm(List.of(map(
                    "host_path", "/h", "mount_path", "/m", "read_only", false, "host_path_type", null))));
            assertThat(t.sidecars()).extracting(sc -> sc.get("name")).containsExactly("sharer");
        }
    }

    @Test
    void configSync_splitFormRejections_zeroSideEffect() {
        // Given
        seedTemplate(rt, "tpl-base", SCOPE);
        String snapshotBefore = rt.redis.opsForValue().get(rt.smState.k().routingSnapshot());
        int templatesBefore = rt.db.listRecords(ConfigStoreModule.TEMPLATE_TABLE, null, 100, 0).size();
        Set<Object> containersBefore = containerIds();

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configSync(map("templates", List.of(tpl("tpl-m")),
                "scopes", List.of(scope(SCOPE, "tpl-m")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("three-part contract");
        assertThatThrownBy(() -> rt.configStore.configSync(map("templates", List.of(), "scopes", List.of())))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("three-part contract");
        assertThatThrownBy(() -> rt.configStore.configSync(splitPayload(List.of(mainContainer()),
                List.of(map("template_id", "tpl-m", "main_container_id", "c-main-1", "agent_image", "leak:1")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("mixes container references");
        assertThatThrownBy(() -> rt.configStore.configSync(splitPayload(List.of(),
                List.of(splitTpl("tpl-m", "c-ghost", null)))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("not present in the payload");
        assertThatThrownBy(() -> rt.configStore.configSync(splitPayload(List.of(mainContainer()),
                List.of(splitTpl("tpl-m", "c-main-1", List.of("c-main-1"))))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("both main and sidecar");
        assertThatThrownBy(() -> rt.configStore.configSync(map("containers", List.of(mainContainer()),
                "templates", List.of(tpl("tpl-m")), "scopes", List.of(scope(SCOPE, "tpl-m")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("requires a non-empty main_container_id");

        assertThat(rt.redis.opsForValue().get(rt.smState.k().routingSnapshot())).isEqualTo(snapshotBefore);
        assertThat(rt.db.listRecords(ConfigStoreModule.TEMPLATE_TABLE, null, 100, 0)).hasSize(templatesBefore);
        assertThat(containerIds()).isEqualTo(containersBefore);
    }

    private Set<Object> containerIds() {
        return rt.db.listRecords(ConfigStoreModule.CONTAINER_TABLE, null, 100, 0).stream()
                .map(r -> r.get("container_id")).collect(Collectors.toSet());
    }

    @Test
    void resolve_templateRowWithMissingContainer_skippedToWildcard() {
        // Given: a valid template plus a hand-inserted row referencing a ghost container and a scope on it
        seedTemplate(rt, "tpl-ok", "scope-ok");
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Map<String, Object> ghost = new LinkedHashMap<>(map(
                "template_id", "tpl-ghost", "cluster_id", "", "template_name", "", "namespace", "default",
                "pod_name", "agentserver", "sse_path", "/sse", "ready_timeout", 300, "ready_poll_interval", 2,
                "scope_concurrency", 3, "pod_concurrency", 2, "pod_ttl", 300, "session_ttl", 60,
                "min_idle_pods", 0, "main_container_id", "c-missing", "sidecar_container_ids", null,
                "volumes", null, "created_at", now, "updated_at", now));
        rt.db.create(ConfigStoreModule.TEMPLATE_TABLE, ghost);
        rt.db.create(ConfigStoreModule.ROUTING_SCOPE_TABLE, map(
                "cluster_id", "", "scope_id", "scope-ghost", "match_index", -1, "template_id", "tpl-ghost",
                "routing_rules", "user_id in ('ghost-u')", "created_at", now, "updated_at", now));

        // When
        rt.configStore.rebuildSnapshot();

        // Then
        assertThat(rt.configStore.getTemplate("tpl-ghost")).isEmpty();
        assertThat(rt.configStore.resolve("ghost-u", "g", "b").getValue().templateId()).isEqualTo("tpl-ok");
    }

    @Test
    void configSync_legacyPayloadAfterSplitRows_rejectedRowsKept() {
        // Given
        rt.configStore.configSync(splitPayload(List.of(mainContainer()), List.of(splitTpl("tpl-d"))));
        assertThat(rt.db.get(ConfigStoreModule.CONTAINER_TABLE, Map.of("container_id", "c-main-1"))).isPresent();

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configSync(map(
                "templates", List.of(tpl("tpl-d", "agent_image", "agentserver:9.9")),
                "scopes", List.of(scope(SCOPE, "tpl-d")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("three-part contract");
        assertThat(rt.db.get(ConfigStoreModule.CONTAINER_TABLE, Map.of("container_id", "c-main-1"))).isPresent();
        assertThat(template("tpl-d").agentImage()).isEqualTo("agentserver:1.0");
    }

    @Test
    void configSync_nodeNameWireAlias_appliedAndSnakeCaseRejected() {
        // When
        rt.configStore.configSync(splitPayload(List.of(mainContainer()),
                List.of(splitTpl("tpl-nn", "nodeName", "arm-master"))));

        // Then
        assertThat(template("tpl-nn").nodeName()).isEqualTo("arm-master");
        assertThatThrownBy(() -> rt.configStore.configSync(splitPayload(List.of(mainContainer()),
                List.of(splitTpl("tpl-nn2", "node_name", "arm-master")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("k8s wire spelling");
    }
}
