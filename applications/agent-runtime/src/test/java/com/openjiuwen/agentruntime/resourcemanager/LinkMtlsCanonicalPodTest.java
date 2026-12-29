/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static com.openjiuwen.agentruntime.resourcemanager.K8sPodBodyTest.map;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.LinkMtls;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.MTLSDeploymentIdentity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Port of agent_runtime tests/resource_manager/test_link_mtls_canonical_pod.py.
 *
 * <p>Serializes the real Kubernetes model objects (fabric8 here, the Python SDK there) without contacting a
 * cluster: the canonical container settings survive the certificate injection. Python reads {@code to_dict()} where
 * unset fields are {@code None}; the fabric8 JSON omits unset/empty fields, so "is None" maps to "absent".
 */
class LinkMtlsCanonicalPodTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static Stream<Arguments> cases() {
        List<Arguments> out = new ArrayList<>();
        for (String mode : List.of("off", "observe", "enforce")) {
            out.add(Arguments.of(mode, 0, null));
            out.add(Arguments.of(mode, 0, 0));
            out.add(Arguments.of(mode, 1000, 1000));
        }
        return out.stream();
    }

    @ParameterizedTest
    @MethodSource("cases")
    void buildPodBody_certificateInjection_canonicalContainerSettingsSurvive(String mode, int uid, Integer group)
            throws JsonProcessingException {
        // Given
        List<Map<String, Object>> shared = List.of(map("claim_name", "business-data", "mount_path", "/data",
                "read_only", false));
        Map<String, Object> main = map(
                "name", "agent",
                "image", "agentserver:21s",
                "command", List.of("python"),
                "args", List.of("-m", "agent"),
                "ports", List.of(map("name", "sse", "container_port", 8766)),
                "env", map("BUSINESS", "unchanged", "JIUWENSWARM_LINK_MTLS_MODE", "off"),
                "env_from", List.of(map("secret_ref", map("name", "business-secret"))),
                "security_context", map("run_as_user", uid, "run_as_group", uid),
                "pvc_mounts", shared);
        Map<String, Object> box = map("name", "jiuwenbox", "image", "box:21s", "pvc_mounts", shared);
        Map<String, Object> spec = map("namespace", "test", "main_container", main, "sidecars", List.of(box),
                "fs_group", group);
        Object original = deepCopy(spec);
        LinkMTLSConfig config = new LinkMTLSConfig(LinkMTLSMode.fromValue(mode), null, null, null, null,
                new MTLSDeploymentIdentity("instance", "binding", 1), "agentserver-tls",
                LinkMtls.DEFAULT_HEADLESS_SERVICE, LinkMtls.DEFAULT_CLUSTER_DOMAIN, LinkMtls.DEFAULT_MOUNT_DIR);
        RealK8sPodClient renderer = new RealK8sPodClient(null, "default", config, K8s.HEALTH_PROBE_TIMEOUT,
                name -> null);

        // When: serialize to the wire JSON and read it back
        String json = MAPPER.writeValueAsString(renderer.buildPodBody("pod-test", spec));
        Map<String, Object> pod = asMap(MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { })
                .get("spec"));

        // Then: the input spec is not mutated
        assertThat(spec).isEqualTo(original);
        List<Map<String, Object>> containers = asList(pod.get("containers"));
        Map<String, Object> agent = containers.get(0);
        Map<String, Object> sandbox = containers.get(1);
        assertThat(agent.get("command")).isEqualTo(main.get("command"));
        assertThat(agent.get("args")).isEqualTo(main.get("args"));
        assertThat(asMap(asList(agent.get("envFrom")).get(0).get("secretRef")).get("name"))
                .isEqualTo("business-secret");
        assertThat(asMap(agent.get("securityContext")).get("runAsUser")).isEqualTo(uid);
        Map<String, Object> podSecurity = pod.get("securityContext") == null ? Map.of()
                : asMap(pod.get("securityContext"));
        assertThat(podSecurity.get("fsGroup")).isEqualTo(group);
        assertThat(asList(pod.get("volumes")).stream().filter(v -> v.get("persistentVolumeClaim") != null))
                .hasSize(1);
        // business PVC only
        assertThat(asList(sandbox.get("volumeMounts"))).hasSize(1);
        Map<String, Object> env = new LinkedHashMap<>();
        for (Map<String, Object> item : asList(agent.get("env"))) {
            env.put((String) item.get("name"), item.get("value"));
        }
        assertThat(env).containsEntry("BUSINESS", "unchanged");
        assertThat(env.get("JIUWENSWARM_LINK_MTLS_MODE")).isEqualTo("enforce".equals(mode) ? "enforce" : "off");
        if (!"enforce".equals(mode)) {
            assertThat(containers).hasSize(2);
            assertThat(pod.get("initContainers")).isNull();
            assertThat(pod.get("hostname")).isNull();
            return;
        }
        assertThat(pod.get("hostname")).isEqualTo("pod-test");
        assertThat(asMap(asMap(agent.get("readinessProbe")).get("tcpSocket")).get("port")).isEqualTo(8766);
        boolean privateCopy = uid != 0 || group != null;
        assertThat(containers).hasSize(2);
        Map<String, Object> secret = asList(pod.get("volumes")).stream().filter(v -> v.get("secret") != null)
                .map(v -> asMap(v.get("secret"))).findFirst().orElseThrow();
        assertThat(secret.get("defaultMode")).isEqualTo(privateCopy ? 0444 : 0400);
        if (privateCopy) {
            List<Map<String, Object>> initContainers = asList(pod.get("initContainers"));
            assertThat(initContainers).hasSize(1);
            Map<String, Object> helper = initContainers.get(0);
            assertThat(helper.get("envFrom")).isNull();
            assertThat(helper.get("env")).isNull();
            assertThat(asMap(helper.get("securityContext")).get("allowPrivilegeEscalation")).isEqualTo(false);
            assertThat((String) env.get("JIUWENSWARM_LINK_MTLS_KEY_FILE")).endsWith("/private/identity/tls.key");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asList(Object value) {
        return (List<Map<String, Object>>) value;
    }

    /** Python {@code copy.deepcopy} of nested dicts/lists. */
    private static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(k, deepCopy(v)));
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            list.forEach(item -> out.add(deepCopy(item)));
            return out;
        }
        return value;
    }
}
