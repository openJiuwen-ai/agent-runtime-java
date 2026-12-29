/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Helpers of tests/session_manager/test_config_store.py ({@code _payload}, {@code _tpl}, {@code _scope},
 * {@code _main_container}, {@code _split_tpl}, {@code _split_payload}) shared by the config store suites.
 *
 * @since 2026-12-18
 */
final class ConfigStoreTestSupport {
    private static final DateTimeFormatter ISO_MICROS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'");

    private ConfigStoreTestSupport() {
    }

    /**
     * Python {@code _payload}: legacy inline templates to the three-part payload.
     *
     * @param templates legacy template dicts
     * @param scopes scope dicts
     * @return config_sync payload
     */
    static Map<String, Object> payload(List<Map<String, Object>> templates, List<Map<String, Object>> scopes) {
        return SplitSyncPayload.of(templates, scopes);
    }

    /**
     * Python {@code _tpl(template_id, **overrides)}.
     *
     * @param templateId template id
     * @param overrides alternating keys and values
     * @return mutable legacy template dict
     */
    static Map<String, Object> tpl(String templateId, Object... overrides) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template_id", templateId);
        out.put("agent_image", "agentserver:1.0");
        out.putAll(SmRuntimeFixture.map(overrides));
        return out;
    }

    /**
     * Python {@code _scope(scope_id, template_id, index, expr, **extra)}.
     *
     * @param scopeId scope id
     * @param templateId template id
     * @param index priority index
     * @param expr routing rules (null gives "")
     * @param extra alternating keys and values
     * @return mutable scope dict
     */
    static Map<String, Object> scope(String scopeId, String templateId, int index, String expr, Object... extra) {
        Map<String, Object> body = SmRuntimeFixture.scope(scopeId, index, templateId, expr == null ? "" : expr);
        body.putAll(SmRuntimeFixture.map(extra));
        return body;
    }

    /**
     * Wildcard scope with index 0.
     *
     * @param scopeId scope id
     * @param templateId template id
     * @return scope dict
     */
    static Map<String, Object> scope(String scopeId, String templateId) {
        return scope(scopeId, templateId, 0, null);
    }

    /**
     * Python {@code runtime.seed_template(template_id, scope_id, **overrides)} built with the full
     * {@link SplitSyncPayload} converter (supports sidecars and mounts).
     *
     * @param rt runtime harness
     * @param templateId template id
     * @param scopeId scope id
     * @param overrides alternating keys and values
     */
    static void seedTemplate(SmRuntimeFixture rt, String templateId, String scopeId, Object... overrides) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("template_id", templateId);
        template.put("agent_image", "agentserver:1.0");
        template.put("namespace", "default");
        template.put("scope_concurrency", 3);
        template.put("pod_concurrency", 2);
        template.put("session_ttl", 60);
        template.put("pod_ttl", 300);
        template.put("min_idle_pods", 0);
        template.putAll(SmRuntimeFixture.map(overrides));
        rt.configStore.configSync(payload(List.of(template), List.of(scope(scopeId, templateId))));
    }

    /**
     * Seeds {@code tpl-1} with scope {@code scope-main}.
     *
     * @param rt runtime harness
     * @param overrides alternating keys and values
     */
    static void seed(SmRuntimeFixture rt, Object... overrides) {
        seedTemplate(rt, "tpl-1", SCOPE, overrides);
    }

    /**
     * Python {@code _main_container(container_id, **overrides)}.
     *
     * @param containerId container id
     * @param overrides alternating keys and values
     * @return wire container
     */
    static Map<String, Object> mainContainerWithId(String containerId, Object... overrides) {
        Map<String, Object> out = SmRuntimeFixture.map(
                "container_id", containerId, "name", "agent", "image", "agentserver:1.0",
                "ports", List.of(SmRuntimeFixture.map("name", "sse", "containerPort", 8086)),
                "imagePullPolicy", "IfNotPresent");
        out.putAll(SmRuntimeFixture.map(overrides));
        return out;
    }

    /**
     * Python {@code _main_container()} with the default id {@code c-main-1}.
     *
     * @param overrides alternating keys and values
     * @return wire container
     */
    static Map<String, Object> mainContainer(Object... overrides) {
        return mainContainerWithId("c-main-1", overrides);
    }

    /**
     * Python {@code _split_tpl(template_id, main_cid, sidecars, **overrides)}.
     *
     * @param templateId template id
     * @param mainCid main container id
     * @param sidecars sidecar container ids (null gives [])
     * @param overrides alternating keys and values
     * @return split template dict
     */
    static Map<String, Object> splitTpl(String templateId, String mainCid, List<String> sidecars,
            Object... overrides) {
        Map<String, Object> out = SmRuntimeFixture.map(
                "template_id", templateId, "main_container_id", mainCid,
                "sidecar_container_ids", sidecars == null ? List.of() : sidecars,
                "namespace", "default");
        out.putAll(SmRuntimeFixture.map(overrides));
        return out;
    }

    /**
     * Split template on {@code c-main-1} without sidecars.
     *
     * @param templateId template id
     * @param overrides alternating keys and values
     * @return split template dict
     */
    static Map<String, Object> splitTpl(String templateId, Object... overrides) {
        return splitTpl(templateId, "c-main-1", null, overrides);
    }

    /**
     * Python {@code _split_payload(containers, templates, scopes=None)}.
     *
     * @param containers wire containers
     * @param templates split templates
     * @return payload with a default wildcard scope {@code scope-main} on the first template
     */
    static Map<String, Object> splitPayload(List<Map<String, Object>> containers,
            List<Map<String, Object>> templates) {
        List<Map<String, Object>> scopes = new ArrayList<>();
        scopes.add(SmRuntimeFixture.scope(SCOPE, 0, (String) templates.get(0).get("template_id"), ""));
        return SmRuntimeFixture.map("containers", containers, "templates", templates, "scopes", scopes);
    }

    /**
     * UTC timestamp offset from now, formatted like Python
     * {@code datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")}.
     *
     * @param offset offset from now
     * @return ISO-8601 text with a Z suffix
     */
    static String isoFromNow(Duration offset) {
        return ZonedDateTime.now(ZoneOffset.UTC).plus(offset).format(ISO_MICROS);
    }

    /**
     * Pushes recorded by the harness for one scope.
     *
     * @param rt runtime harness
     * @param scopeId scope id
     * @return pushes as {scope_id, pool, pod_spec}
     */
    static List<Object[]> pushesFor(SmRuntimeFixture rt, String scopeId) {
        return rt.poolPushes.stream().filter(p -> scopeId.equals(p[0])).toList();
    }

    /**
     * Pool map of a recorded push.
     *
     * @param push recorded push
     * @return pool parameters
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> pool(Object[] push) {
        return (Map<String, Object>) push[1];
    }

    /**
     * Pod spec of a recorded push.
     *
     * @param push recorded push
     * @return pod spec or null
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> podSpec(Object[] push) {
        return (Map<String, Object>) push[2];
    }

    /**
     * Mutable list literal.
     *
     * @param items items
     * @return mutable list
     */
    @SafeVarargs
    static <T> List<T> list(T... items) {
        return new ArrayList<>(Arrays.asList(items));
    }
}
