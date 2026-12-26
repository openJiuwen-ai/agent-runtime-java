/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.repr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of foundation/config_contract/validate.py.
 *
 * <p>Aggregated validation of the three-part config_sync payload (used by the Manager pre-save check). It uses
 * the same foundation parse functions as the Runtime {@code ConfigStore._parse_payload} (containers /
 * container_spec / template_spec); the only difference is that all errors are collected instead of failing on the
 * first one, so the Manager can report every problem to the page at once (issue #203).
 *
 * <p>The scopes section is validated by the Runtime itself (scopes projected by the Manager only reference stored
 * templates); only the critical containers/templates combination is checked here.
 *
 * @since 2026-12-18
 */
public final class Validate {
    private Validate() {
    }

    private static Map<String, String> error(String path, String message) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("path", path);
        item.put("message", message);
        return item;
    }

    private static String errorMessage(Throwable exc) {
        // Python str(exc): the message, or an empty string when there is none.
        return exc.getMessage() == null ? "" : exc.getMessage();
    }

    /**
     * Validates a {@code {containers, templates, scopes}} payload and returns the error list.
     *
     * <p>An empty list means valid; each item looks like {@code {"path": "templates[0].volumes", "message": ...}}.
     *
     * @param payload decoded JSON payload
     * @return errors (empty when valid)
     */
    public static List<Map<String, String>> validateServiceConfigPayload(Object payload) {
        List<Map<String, String>> errors = new ArrayList<>();
        if (!isDict(payload)) {
            return List.of(error("", "payload must be an object"));
        }
        Map<String, Object> body = asDict(payload);
        if (body.containsKey("kind") || body.containsKey("op")) {
            return List.of(error("", "legacy kind/op payload no longer supported; send "
                    + "{containers: [...], templates: [...], scopes: [...]}"));
        }
        if (!body.containsKey("containers")) {
            return List.of(error("", "payload requires the three-part contract {containers, templates, scopes}"));
        }
        Object templatesRaw = body.get("templates");
        Object scopesRaw = body.get("scopes");
        Object containersRaw = body.get("containers");
        if (!isList(templatesRaw) || !isList(scopesRaw)) {
            return List.of(error("", "templates and scopes must both be lists"));
        }
        if (!isList(containersRaw)) {
            return List.of(error("", "containers must be a list"));
        }

        // ---- stage 1: template references (same rules as _parse_payload)
        Map<String, String> mainRefs = new LinkedHashMap<>();
        Map<String, List<String>> sidecarRefs = new LinkedHashMap<>();
        Set<String> dropped = new HashSet<>();
        List<Object> templates = asList(templatesRaw);
        for (int i = 0; i < templates.size(); i++) {
            String where = "templates[" + i + "]";
            Object raw = templates.get(i);
            if (!isDict(raw)) {
                errors.add(error(where, "template item must be an object"));
                continue;
            }
            Map<String, Object> item = asDict(raw);
            String tid = PyCompat.str(PyCompat.or(item.get("template_id"), ""));
            if (tid.isEmpty()) {
                errors.add(error(where, "template item missing template_id"));
                continue;
            }
            if (Boolean.FALSE.equals(item.get("enabled"))) {
                dropped.add(tid);
                continue;
            }
            if (mainRefs.containsKey(tid) || dropped.contains(tid)) {
                errors.add(error(where, "duplicate template_id " + repr(tid)));
                continue;
            }
            Object mainCid = item.get("main_container_id");
            if (!(mainCid instanceof String) || PyCompat.isBlank((String) mainCid)) {
                errors.add(error(where + ".main_container_id", "requires a non-empty main_container_id"));
                continue;
            }
            Object side = PyCompat.or(item.get("sidecar_container_ids"), new ArrayList<>());
            if (!isStringList(side)) {
                errors.add(error(where + ".sidecar_container_ids", "must be a list of container ids"));
                continue;
            }
            mainRefs.put(tid, (String) mainCid);
            List<String> sideIds = new ArrayList<>();
            for (Object cid : asList(side)) {
                sideIds.add((String) cid);
            }
            sidecarRefs.put(tid, sideIds);
            // init-shape marker (ordered subset; the subset relation is checked by template_split_kwargs)
            Object init = item.get("init_sidecar_container_ids");
            if (init != null && !isStringList(init)) {
                errors.add(error(where + ".init_sidecar_container_ids", "must be a list of container ids"));
            }
        }

        // ---- stage 2: containers validated one by one by role
        Set<String> mainIds = new LinkedHashSet<>(mainRefs.values());
        Set<String> sidecarIds = new LinkedHashSet<>();
        for (List<String> ids : sidecarRefs.values()) {
            sidecarIds.addAll(ids);
        }
        TreeSet<String> dual = new TreeSet<>(mainIds);
        dual.retainAll(sidecarIds);
        if (!dual.isEmpty()) {
            errors.add(error("containers", "containers cannot be both main and sidecar referenced: "
                    + repr(new ArrayList<>(dual))));
        }
        Set<String> referenced = new LinkedHashSet<>(mainIds);
        referenced.addAll(sidecarIds);
        Map<String, Map<String, Object>> containerSpecs = new LinkedHashMap<>();
        Set<String> seenCids = new HashSet<>();
        List<Object> containers = asList(containersRaw);
        for (int i = 0; i < containers.size(); i++) {
            String where = "containers[" + i + "]";
            Object raw = containers.get(i);
            if (!isDict(raw)) {
                errors.add(error(where, "container item must be an object"));
                continue;
            }
            Object cid = asDict(raw).get("container_id");
            if (!(cid instanceof String) || ((String) cid).isEmpty()) {
                errors.add(error(where + ".container_id", "must be a non-empty string"));
                continue;
            }
            if (seenCids.contains(cid)) {
                errors.add(error(where + ".container_id", "duplicate container_id " + repr(cid)));
                continue;
            }
            seenCids.add((String) cid);
            if (!referenced.contains(cid)) {
                errors.add(error(where + ".container_id", "not referenced by any template: " + repr(cid)));
                continue;
            }
            String role = mainIds.contains(cid) ? Containers.MAIN_ROLE : Containers.SIDECAR_ROLE;
            try {
                containerSpecs.put((String) cid, ContainerSpec.parseContainerSpec(raw, where, role));
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception: if not is_contract_error(exc): raise".
                if (!Errors.isContractError(exc)) {
                    throw exc;
                }
                errors.add(error(where, errorMessage(exc)));
            }
        }
        TreeSet<String> missing = new TreeSet<>(referenced);
        missing.removeAll(containerSpecs.keySet());
        for (String cid : missing) {
            errors.add(error("containers[" + cid + "]", "referenced container not present in the containers section"));
        }

        // ---- stage 3: template construction (volumes cross-check / hydration included)
        for (Object raw : templates) {
            if (!isDict(raw)) {
                continue;
            }
            Map<String, Object> item = asDict(raw);
            String tid = PyCompat.str(PyCompat.or(item.get("template_id"), ""));
            if (tid.isEmpty() || dropped.contains(tid) || !mainRefs.containsKey(tid)) {
                continue;
            }
            try {
                TemplateSpec.templateSplitKwargs(tid, item, containerSpecs);
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception: if not is_contract_error(exc): raise".
                if (!Errors.isContractError(exc)) {
                    throw exc;
                }
                errors.add(error("templates[" + tid + "]", errorMessage(exc)));
            }
        }
        return errors;
    }

    private static boolean isStringList(Object value) {
        return isList(value) && asList(value).stream().allMatch(x -> x instanceof String);
    }

    /**
     * Error list to a single-line message (shown directly when the Manager refuses to save).
     *
     * @param errors errors from {@link #validateServiceConfigPayload(Object)}
     * @return joined message
     */
    public static String formatValidationErrors(List<Map<String, String>> errors) {
        List<String> parts = new ArrayList<>();
        for (Map<String, String> item : errors) {
            String path = PyCompat.str(PyCompat.or(item.get("path"), "")).strip();
            String message = PyCompat.str(PyCompat.or(item.get("message"), "")).strip();
            parts.add(path.isEmpty() ? message : path + ": " + message);
        }
        List<String> nonEmpty = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) {
                nonEmpty.add(part);
            }
        }
        return String.join("; ", nonEmpty);
    }
}
