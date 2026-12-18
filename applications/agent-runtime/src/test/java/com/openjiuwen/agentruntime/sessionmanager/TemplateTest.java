/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.Fixtures.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.SpecFields;

/**
 * Tests of agent_runtime/session_manager/models.py {@code Template}: the {@code __post_init__} normalisation and
 * the derived values (max_pods, deploy subset, pool config). Expected values follow the Python dataclass.
 *
 * @since 2026-12-18
 */
class TemplateTest {

    @Test
    void withDefaults_pythonDataclassDefaults() {
        // Given / When
        Template t = Template.withDefaults("t");
        // Then
        assertThat(t.scopeConcurrency()).isEqualTo(3);
        assertThat(t.podConcurrency()).isEqualTo(2);
        assertThat(t.sessionTtl()).isEqualTo(60);
        assertThat(t.podTtl()).isEqualTo(300);
        assertThat(t.minIdlePods()).isZero();
        assertThat(t.periodicRefreshTimezone()).isEqualTo("Asia/Shanghai");
        assertThat(t.namespace()).isEqualTo("default");
        assertThat(t.podName()).isEqualTo("agentserver");
        assertThat(t.ssePath()).isEqualTo("/sse");
        assertThat(t.readyTimeout()).isEqualTo(300);
        assertThat(t.readyPollInterval()).isEqualTo(2);
        assertThat(t.mainContainer()).isEqualTo(Containers.defaultMainContainer());
        assertThat(t.sidecars()).isNull();
        assertThat(t.agentImage()).isEmpty();
        assertThat(t.containerName()).isEqualTo("agent");
        assertThat(t.ssePort()).isEqualTo(8080);
    }

    @Test
    void constructor_dirtyFields_normalisedLikePostInit() {
        // Given
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", "t");
        kwargs.put("sse_path", "events");
        kwargs.put("periodic_refresh_enabled", null);
        kwargs.put("periodic_refresh_times", Arrays.asList("03:00", null, 4));
        kwargs.put("periodic_refresh_timezone", "   ");
        Map<Object, Object> labels = new LinkedHashMap<>();
        labels.put("team", "a");
        labels.put("bad", 1);
        labels.put(2, "x");
        kwargs.put("pod_labels", labels);
        kwargs.put("sidecars", List.of());
        // When
        Template t = Template.fromKwargs(kwargs);
        // Then
        assertThat(t.ssePath()).isEqualTo("/events");
        assertThat(t.periodicRefreshEnabled()).isFalse();
        assertThat(t.periodicRefreshTimes()).containsExactly("03:00", "4");
        assertThat(t.periodicRefreshTimezone()).isEqualTo("Asia/Shanghai");
        assertThat(t.podLabels()).containsExactly(Map.entry("team", "a"));
        // [] and None both normalise to None (the fingerprint only filters None)
        assertThat(t.sidecars()).isNull();
    }

    @Test
    void maxPods_ceilOfScopeOverPodConcurrency_atLeastOne() {
        assertThat(kw(5, 2).maxPods()).isEqualTo(3);
        assertThat(kw(4, 2).maxPods()).isEqualTo(2);
        assertThat(kw(0, 2).maxPods()).isEqualTo(1);
        assertThat(kw(3, 0).maxPods()).isEqualTo(3);
        assertThat(kw(-4, 1).maxPods()).isEqualTo(1);
    }

    @Test
    void poolConfig_pythonKeysAndOrder() {
        // Given / When
        Map<String, Object> pool = kw(5, 2).poolConfig();
        // Then
        assertThat(List.copyOf(pool.keySet()))
                .containsExactly("min_idle_pods", "max_pods", "pod_ttl", "pod_concurrency", "session_ttl");
        assertThat(pool).containsEntry("max_pods", 3).containsEntry("pod_concurrency", 2);
    }

    @Test
    void deploySubset_deployVerFieldsPlusKubeconfig_kubeconfigNotInFingerprint() {
        // Given
        Template plain = Template.withDefaults("t");
        Template withKube = Template.fromKwargs(Map.of("template_id", "t", "kubeconfig", "/k"));
        // When
        Map<String, Object> subset = withKube.deploySubset();
        // Then
        List<String> expected = new java.util.ArrayList<>(SpecFields.DEPLOY_VER_FIELDS);
        expected.add("kubeconfig");
        assertThat(List.copyOf(subset.keySet())).isEqualTo(expected);
        assertThat(withKube.deployVer()).isEqualTo(plain.deployVer());
        // a policy (class B) change does not move deploy_ver; a class A change does
        assertThat(kw(9, 9).deployVer()).isEqualTo(plain.deployVer());
        assertThat(Template.fromKwargs(Map.of("template_id", "t", "namespace", "other")).deployVer())
                .isNotEqualTo(plain.deployVer());
    }

    @Test
    void fromKwargs_unknownKeyOrMissingId_typeError() {
        assertThatThrownBy(() -> Template.fromKwargs(Map.of("template_id", "t", "enabled", true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unexpected keyword argument 'enabled'");
        assertThatThrownBy(() -> Template.fromKwargs(Map.of("namespace", "n")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template_id");
    }

    @Test
    void mainContainer_badSpec_fallsBackToDefault() {
        // Given an image but an invalid key: normalize_container logs and falls back to the default
        Template t = Template.fromKwargs(Map.of("template_id", "t",
                "main_container", map("{'name': 'agent', 'image': 'i:1', 'bogus': 1}")));
        // Then
        assertThat(t.mainContainer()).isEqualTo(Containers.defaultMainContainer());
    }

    private static Template kw(int scopeConcurrency, int podConcurrency) {
        return Template.fromKwargs(Map.of("template_id", "t", "scope_concurrency", scopeConcurrency,
                "pod_concurrency", podConcurrency));
    }
}
