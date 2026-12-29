/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import com.openjiuwen.manager.server.core.template.RuntimeValidation;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.configcontract.Validate;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/instance_resource/runtime_config_sync.py.
 *
 * <p>Manager instance resources to Agent Runtime template/scope full sync. Aligned with the Runtime
 * {@code config_sync} three-part exclusive contract {@code {containers, templates, scopes}}:
 * <ul>
 *     <li>a template holds only reference keys plus template-level fields (mixing with inline container keys is
 *     forbidden);</li>
 *     <li>{@code nodeName} uses the K8s wire spelling;</li>
 *     <li>{@code routing_rules} is a boolean expression string (not a structured list).</li>
 * </ul>
 *
 * <p>Functions that read the DB, the environment or call the Runtime are instance methods; pure functions are
 * {@code static}. DB rows are {@code Map<String, Object>} keyed by column name.
 *
 * @since 2026-12-18
 */
@Service
public class RuntimeConfigSync {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeConfigSync.class);

    private static final int CAP = 100_000;

    /** Aligned with Runtime TEMPLATE_LEVEL_FIELDS plus reference keys (no inline container columns). */
    private static final List<String> TEMPLATE_WIRE_KEYS = List.of(
            "template_id",
            "template_name",
            "description",
            "enabled",
            "data",
            "namespace",
            "pod_name",
            "sse_path",
            "ready_timeout",
            "ready_poll_interval",
            "kubeconfig",
            "scope_concurrency",
            "pod_concurrency",
            "session_ttl",
            "pod_ttl",
            "min_idle_pods",
            "message_timeout",
            "pod_labels",
            "periodic_refresh_enabled",
            "periodic_refresh_times",
            "periodic_refresh_timezone",
            // Ordered subset of init-form sidecars (initContainer assembly marker; list order = start order).
            "init_sidecar_container_ids");

    /** Whitelist of keys kept on the template wire, to rule out mixed payloads. */
    private static final Set<String> ALLOWED_WIRE_KEYS;

    static {
        Set<String> allowed = new LinkedHashSet<>(TEMPLATE_WIRE_KEYS);
        allowed.addAll(List.of("main_container_id", "sidecar_container_ids", "init_sidecar_container_ids",
                "volumes", "nodeName", "fsGroup"));
        ALLOWED_WIRE_KEYS = Collections.unmodifiableSet(allowed);
    }

    private static final Pattern SCOPE_SAFE = Pattern.compile("[^0-9A-Za-z._-]+");

    /** Python {@code uuid.NAMESPACE_URL}. */
    private static final UUID NAMESPACE_URL = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");

    private final ServiceConfigContainer serviceConfigContainer;
    private final Client client;
    private final Environment environment;
    private final Clock clock;

    /**
     * Creates the bean with the system UTC clock.
     *
     * @param serviceConfigContainer container wire loader ({@code load_wires_for_template})
     * @param client Manager config push client ({@code runtime_request})
     * @param environment Spring environment (process env vars)
     */
    @Autowired
    public RuntimeConfigSync(ServiceConfigContainer serviceConfigContainer, Client client, Environment environment) {
        this(serviceConfigContainer, client, environment, Clock.systemUTC());
    }

    /**
     * Creates the bean with an explicit clock (tests).
     *
     * @param serviceConfigContainer container wire loader
     * @param client Manager config push client
     * @param environment Spring environment
     * @param clock clock used for expiry checks
     */
    RuntimeConfigSync(ServiceConfigContainer serviceConfigContainer, Client client, Environment environment,
            Clock clock) {
        this.serviceConfigContainer = serviceConfigContainer;
        this.client = client;
        this.environment = environment;
        this.clock = clock;
    }

    /**
     * Port of the Python {@code (template wire, containers)} tuple returned by {@code service_template_wire}.
     *
     * @param wire split-form template wire
     * @param containers containers used by the template (main first, then sidecars)
     */
    public record TemplateWire(Map<String, Object> wire, List<Map<String, Object>> containers) {
    }

    // ------------------------------------------------------------------ small Python helpers

    /** Python {@code row.get(key, default)}: the default applies only when the key is absent. */
    private static Object g(Map<String, ?> row, String key, Object defaultValue) {
        if (row == null) {
            return defaultValue;
        }
        return row.containsKey(key) ? row.get(key) : defaultValue;
    }

    private static Object g(Map<String, ?> row, String key) {
        return g(row, key, null);
    }

    /** Python {@code str(value)} (with {@code None} rendered as {@code "None"}). */
    private static String str(Object value) {
        return PyCompat.str(value);
    }

    /** Python {@code str(value or "")}. */
    private static String strOr(Object value, String fallback) {
        return PyCompat.str(PyCompat.or(value, fallback));
    }

    /**
     * Python {@code int(value)}.
     *
     * @throws IllegalArgumentException where Python raises {@code ValueError} / {@code TypeError}
     */
    private static Number pyInt(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        Optional<Number> converted = PyCompat.pyIntConvert(value);
        if (converted.isEmpty()) {
            throw new IllegalArgumentException("invalid literal for int() with base 10: " + PyCompat.repr(value));
        }
        return converted.get();
    }

    /** Python {@code int(value or fallback)}. */
    private static Number intOr(Object value, int fallback) {
        return pyInt(PyCompat.or(value, fallback));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    // ------------------------------------------------------------------ datetime helpers

    /**
     * Python {@code datetime} view of a DB value: naive values are kept as {@link LocalDateTime}, aware ones as
     * {@link OffsetDateTime}. Strings are parsed like {@code datetime.fromisoformat}.
     */
    private static Optional<Object> toDateTime(Object value) {
        if (value instanceof LocalDateTime || value instanceof OffsetDateTime) {
            return Optional.of(value);
        }
        if (value instanceof ZonedDateTime) {
            return Optional.of(((ZonedDateTime) value).toOffsetDateTime());
        }
        if (value instanceof Instant) {
            return Optional.of(((Instant) value).atOffset(ZoneOffset.UTC));
        }
        if (value instanceof java.sql.Timestamp) {
            return Optional.of(LocalDateTime.ofInstant(((java.sql.Timestamp) value).toInstant(), ZoneOffset.UTC));
        }
        if (value instanceof Date && !(value instanceof java.sql.Date)) {
            return Optional.of(((Date) value).toInstant().atOffset(ZoneOffset.UTC));
        }
        if (value instanceof String) {
            return parseIsoDateTime((String) value);
        }
        return Optional.empty();
    }

    private static Optional<Object> parseIsoDateTime(String raw) {
        // No strip(): Python datetime.fromisoformat rejects surrounding whitespace (the value then never expires).
        String text = raw;
        if (text.length() > 10 && text.charAt(10) == ' ') {
            text = text.substring(0, 10) + 'T' + text.substring(11);
        }
        try {
            return Optional.of(OffsetDateTime.parse(text));
        } catch (DateTimeParseException ignoredAware) {
            // Not an offset-aware timestamp; try the naive forms below (Python fromisoformat accepts both).
            LOG.trace("not an aware ISO datetime: {}", text);
        }
        try {
            return Optional.of(LocalDateTime.parse(text));
        } catch (DateTimeParseException ignoredNaive) {
            LOG.trace("not a naive ISO datetime: {}", text);
        }
        try {
            return Optional.of(LocalDate.parse(text).atStartOfDay());
        } catch (DateTimeParseException exc) {
            LOG.trace("not an ISO date: {}", text, exc);
            return Optional.empty();
        }
    }

    /** Python {@code _is_expired}: naive datetimes are UTC; unparsable values never expire. */
    private boolean isExpired(Object value) {
        if (value == null) {
            return false;
        }
        Optional<Object> parsed = toDateTime(value);
        if (parsed.isEmpty()) {
            return false;
        }
        Object dt = parsed.get();
        Instant at = dt instanceof LocalDateTime
                ? ((LocalDateTime) dt).toInstant(ZoneOffset.UTC)
                : ((OffsetDateTime) dt).toInstant();
        return !at.isAfter(clock.instant());
    }

    // ------------------------------------------------------------------ scope id

    /** Python {@code _scope_id}: {@code service-<safe resource id>} capped at 128 characters. */
    static String scopeId(String resourceId) {
        String safe = stripDashes(SCOPE_SAFE.matcher(resourceId).replaceAll("-"));
        if (safe.isEmpty()) {
            safe = uuid5(NAMESPACE_URL, resourceId).toString().replace("-", "");
        }
        String full = "service-" + safe;
        return full.length() > 128 ? full.substring(0, 128) : full;
    }

    private static String stripDashes(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == '-') {
            start++;
        }
        while (end > start && text.charAt(end - 1) == '-') {
            end--;
        }
        return text.substring(start, end);
    }

    /** Python {@code uuid.uuid5(namespace, name)}. */
    private static UUID uuid5(UUID namespace, String name) {
        MessageDigest sha1;
        try {
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-1 is not available", exc);
        }
        byte[] ns = new byte[16];
        long msb = namespace.getMostSignificantBits();
        long lsb = namespace.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) {
            ns[i] = (byte) (msb >>> (8 * (7 - i)));
            ns[8 + i] = (byte) (lsb >>> (8 * (7 - i)));
        }
        sha1.update(ns);
        sha1.update(name.getBytes(StandardCharsets.UTF_8));
        byte[] hash = sha1.digest();
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
        long hi = 0;
        long lo = 0;
        for (int i = 0; i < 8; i++) {
            hi = (hi << 8) | (hash[i] & 0xff);
            lo = (lo << 8) | (hash[8 + i] & 0xff);
        }
        return new UUID(hi, lo);
    }

    // ------------------------------------------------------------------ scope index (user console)

    /**
     * Builds the runtime scope index for one instance.
     *
     * <p>Mirrors the filters in {@link #buildRuntimeConfig} so the resolved template matches what is actually
     * synced to Runtime: skip disabled/expired resources, missing/disabled service templates, and templates unable
     * to form a split payload. Entries are sorted by {@code (priority, scope_id)}, the same first-fit order Runtime
     * uses.
     *
     * @param handler DB handler
     * @param clusterId instance id
     * @return entries {@code {scope_id, priority, ref_template_id, match_expr}}
     */
    public List<Map<String, Object>> buildServiceScopeIndex(DbHandler handler, String clusterId) {
        Map<String, Object> filters = new HashMap<>();
        filters.put("cluster_id", clusterId);
        List<Map<String, Object>> resources = handler.listRecords(
                InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName(), filters, CAP, 0);

        Map<String, Boolean> usable = new HashMap<>();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Map<String, Object> resource : resources) {
            String rid = strOr(g(resource, "resource_id"), "").strip();
            if (rid.isEmpty()) {
                continue;
            }
            if (!PyCompat.truthy(g(resource, "enabled", true)) || isExpired(g(resource, "expires_at"))) {
                continue;
            }

            String templateId = strOr(g(resource, "ref_template_id"), "").strip();
            if (templateId.isEmpty()) {
                continue;
            }

            if (!usable.containsKey(templateId)) {
                Map<String, Object> templateFilter = new HashMap<>();
                templateFilter.put("template_id", templateId);
                Optional<Map<String, Object>> service = handler.get(
                        TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName(), templateFilter);
                boolean ok = service.isPresent() && PyCompat.truthy(g(service.get(), "enabled", true));
                if (ok) {
                    ok = serviceTemplateWire(handler, service.get(), null).isPresent();
                }
                usable.put(templateId, ok);
            }
            if (!usable.get(templateId)) {
                LOG.warn("runtime scope skipped for agent name: unusable service template {}", templateId);
                continue;
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("scope_id", scopeId(rid));
            entry.put("priority", intOr(g(resource, "priority", 0), 0));
            entry.put("ref_template_id", templateId);
            entry.put("match_expr", g(resource, "match_expr"));
            entries.add(entry);
        }

        entries.sort(Comparator
                .comparing((Map<String, Object> item) -> PyCompat.bigInt(item.get("priority")), BigInteger::compareTo)
                .thenComparing(item -> (String) item.get("scope_id")));
        return entries;
    }

    /**
     * Returns the first matching runtime template id, or {@code ""} when none match.
     *
     * @param entries scope index from {@link #buildServiceScopeIndex}
     * @param userId request user id
     * @param groupId request group id
     * @param botId request bot id
     * @return matching {@code ref_template_id} or empty string
     */
    public static String resolveServiceTemplateId(List<Map<String, Object>> entries, String userId, String groupId,
            String botId) {
        for (Map<String, Object> entry : entries) {
            if (MatchExpr.evaluateMatchExpr(entry.get("match_expr"), userId, groupId, botId)) {
                return strOr(entry.get("ref_template_id"), "").strip();
            }
        }
        return "";
    }

    // ------------------------------------------------------------------ routing rules

    private static String escapeExprValue(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static String exprAtom(String field, String op, List<String> values) {
        List<String> quoted = new ArrayList<>();
        for (String v : values) {
            quoted.add("'" + escapeExprValue(v) + "'");
        }
        String joined = String.join(", ", quoted);
        if ("not_in".equals(op)) {
            return field + " not in (" + joined + ")";
        }
        return field + " in (" + joined + ")";
    }

    /**
     * Structured match groups to the Runtime {@code routing_rules} expression string.
     *
     * <p>Expressions inside a group are joined by {@code and}, groups by {@code or}; empty yields the wildcard
     * empty string. With several {@code or} groups, groups containing {@code and} are parenthesised to keep
     * precedence.
     *
     * @param rules rule groups {@code [{expressions: [{field, op, values}]}]}
     * @return routing rules expression
     */
    public static String ruleGroupsToRoutingRules(List<?> rules) {
        List<String> groups = new ArrayList<>();
        List<Boolean> groupNeedsParen = new ArrayList<>();
        for (Object rule : rules) {
            Object exprs = rule instanceof Map ? ((Map<?, ?>) rule).get("expressions") : null;
            if (!(exprs instanceof List) || ((List<?>) exprs).isEmpty()) {
                continue;
            }
            List<String> parts = new ArrayList<>();
            for (Object item : (List<?>) exprs) {
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<?, ?> expr = (Map<?, ?>) item;
                String field = strOr(expr.get("field"), "");
                String op = strOr(expr.get("op"), "in");
                Object values = expr.get("values");
                if (field.isEmpty() || !(values instanceof List) || ((List<?>) values).isEmpty()) {
                    continue;
                }
                List<String> texts = new ArrayList<>();
                for (Object v : (List<?>) values) {
                    texts.add(str(v));
                }
                parts.add(exprAtom(field, op, texts));
            }
            if (parts.isEmpty()) {
                continue;
            }
            groups.add(String.join(" and ", parts));
            groupNeedsParen.add(parts.size() > 1);
        }
        if (groups.isEmpty()) {
            return "";
        }
        if (groups.size() == 1) {
            return groups.get(0);
        }
        List<String> rendered = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            rendered.add(groupNeedsParen.get(i) ? "(" + groups.get(i) + ")" : groups.get(i));
        }
        return String.join(" or ", rendered);
    }

    // ------------------------------------------------------------------ template wire

    /**
     * Template row to (split-form template wire, containers), loading the containers from the DB.
     *
     * @param handler DB handler
     * @param row service config template row
     * @param containerOverrides container_id to target wire not yet persisted (see
     *     {@code ServiceConfigContainer#loadWiresForTemplate}); may be {@code null}
     * @return the wire and its containers, or empty when the template cannot form a split payload
     */
    public Optional<TemplateWire> serviceTemplateWire(DbHandler handler, Map<String, Object> row,
            Map<String, Map<String, Object>> containerOverrides) {
        return serviceTemplateWireFromContainers(row,
                serviceConfigContainer.loadWiresForTemplate(handler, row, containerOverrides));
    }

    /**
     * Template row plus a given container set to (split-form template wire, containers).
     *
     * <p>Pure function: does not read the DB, so the pre-save check can replace old DB values with the in-memory
     * target containers (issue #203: on container template update the new values are not persisted yet).
     *
     * @param row service config template row
     * @param containers container wires available to the template
     * @return the wire and its containers, or empty when the template cannot form a split payload
     */
    public static Optional<TemplateWire> serviceTemplateWireFromContainers(Map<String, Object> row,
            List<Map<String, Object>> containers) {
        String tid = strOr(g(row, "template_id"), "");
        if (tid.isEmpty()) {
            return Optional.empty();
        }

        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> c : containers) {
            if (!c.containsKey("container_id")) {
                // Python c["container_id"] raises KeyError.
                throw new NoSuchElementException("'container_id'");
            }
            byId.put(str(c.get("container_id")), c);
        }

        Object mainCidRaw = g(row, "main_container_id");
        List<String> sidecarIds = stringIds(g(row, "sidecar_container_ids"));
        // init-form marker (ordered subset): invalid (out of range / duplicate) makes the template unusable.
        List<String> initSidecarIds = stringIds(g(row, TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN));

        if (!(mainCidRaw instanceof String) || ((String) mainCidRaw).strip().isEmpty()) {
            LOG.warn("runtime sync skip template {}: missing main_container_id", tid);
            return Optional.empty();
        }
        String mainCid = ((String) mainCidRaw).strip();

        if (!byId.containsKey(mainCid)) {
            LOG.warn("runtime sync skip template {}: main container {} not in container table "
                    + "(save full containers via Manager edit page / import)", tid, mainCid);
            return Optional.empty();
        }

        List<String> missingSidecars = new ArrayList<>();
        for (String cid : sidecarIds) {
            if (!byId.containsKey(cid)) {
                missingSidecars.add(cid);
            }
        }
        if (!missingSidecars.isEmpty()) {
            LOG.warn("runtime sync skip template {}: missing sidecar containers {} "
                    + "(save full containers via Manager edit page / import)", tid, PyCompat.repr(missingSidecars));
            return Optional.empty();
        }

        List<String> invalidInit = new ArrayList<>();
        for (String cid : initSidecarIds) {
            if (!sidecarIds.contains(cid) || Collections.frequency(initSidecarIds, cid) > 1) {
                invalidInit.add(cid);
            }
        }
        if (!invalidInit.isEmpty()) {
            LOG.warn("runtime sync skip template {}: init_sidecar_container_ids must be "
                    + "a duplicate-free subset of sidecar_container_ids, invalid entries {}", tid,
                    PyCompat.repr(invalidInit));
            return Optional.empty();
        }

        if (strOr(byId.get(mainCid).get("image"), "").strip().isEmpty()) {
            LOG.warn("runtime sync skip template {}: empty main container image", tid);
            return Optional.empty();
        }

        List<Map<String, Object>> usedContainers = new ArrayList<>();
        List<String> usedIds = new ArrayList<>();
        usedIds.add(mainCid);
        usedIds.addAll(sidecarIds);
        for (String cid : usedIds) {
            Map<String, Object> container = new LinkedHashMap<>(byId.get(cid));
            if (cid.equals(mainCid) && container.get("readinessProbe") instanceof Map) {
                // Runtime derives the main-container probe timeout and rejects this otherwise valid catalog
                // field. Keep the stored template unchanged so the same container can still be used as a
                // sidecar elsewhere.
                Map<String, Object> probe = new LinkedHashMap<>(asMap(container.get("readinessProbe")));
                probe.remove("timeoutSeconds");
                container.put("readinessProbe", probe);
            }
            usedContainers.add(container);
        }

        Map<String, Object> data = g(row, "data") instanceof Map ? asMap(g(row, "data")) : new LinkedHashMap<>();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("template_id", tid);
        wire.put("template_name", strOr(g(row, "template_name"), ""));
        wire.put("description", strOr(g(row, "description"), ""));
        wire.put("enabled", PyCompat.truthy(g(row, "enabled", true)));
        wire.put("data", data);
        // The namespace is no longer configured by the management plane (the Web UI entry was removed): always
        // send an empty string = inherit, so the AgentServer follows the runtime's own namespace (Runtime-side
        // POD_NAMESPACE fallback chain; stored row values are not passed through).
        wire.put("namespace", "");
        wire.put("pod_name", strOr(g(row, "pod_name"), "agentserver"));
        wire.put("sse_path", str(PyCompat.or(PyCompat.or(g(row, "sse_path"), data.get("sse_path")),
                "/api/v1/events/stream")));
        wire.put("ready_timeout", intOr(g(row, "ready_timeout"), 300));
        wire.put("ready_poll_interval", intOr(g(row, "ready_poll_interval"), 2));
        wire.put("scope_concurrency", intOr(g(row, "scope_concurrency"), 3));
        wire.put("pod_concurrency", intOr(g(row, "pod_concurrency"), 2));
        wire.put("session_ttl", intOr(g(row, "session_ttl"), 60));
        wire.put("pod_ttl", intOr(g(row, "pod_ttl"), 300));
        wire.put("min_idle_pods", intOr(g(row, "min_idle_pods"), 0));
        wire.put("message_timeout", intOr(g(row, "message_timeout"), 600));
        wire.put("periodic_refresh_enabled", PyCompat.truthy(g(row, "periodic_refresh_enabled", false)));
        Object refreshTimes = g(row, "periodic_refresh_times");
        wire.put("periodic_refresh_times",
                refreshTimes instanceof List ? new ArrayList<>((List<?>) refreshTimes) : new ArrayList<>());
        wire.put("periodic_refresh_timezone", strOr(g(row, "periodic_refresh_timezone"), "Asia/Shanghai"));
        wire.put("main_container_id", mainCid);
        Object nodeName = g(row, "node_name");
        if (nodeName instanceof String && !((String) nodeName).strip().isEmpty()) {
            wire.put("nodeName", ((String) nodeName).strip());
        }
        Object fsGroup = g(row, "fs_group");
        if (fsGroup != null) {
            wire.put("fsGroup", pyInt(fsGroup));
        }
        Object kubeconfig = g(row, "kubeconfig");
        if (PyCompat.truthy(kubeconfig)) {
            wire.put("kubeconfig", kubeconfig);
        }
        if (!sidecarIds.isEmpty()) {
            wire.put("sidecar_container_ids", sidecarIds);
        }
        if (!initSidecarIds.isEmpty()) {
            wire.put("init_sidecar_container_ids", initSidecarIds);
        }
        Object volumes = g(row, "volumes");
        if (volumes instanceof List && !((List<?>) volumes).isEmpty()) {
            wire.put("volumes", volumes);
        }
        Object podLabels = g(row, "pod_labels");
        if (podLabels instanceof Map && !((Map<?, ?>) podLabels).isEmpty()) {
            Map<String, Object> labels = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) podLabels).entrySet()) {
                if (e.getKey() instanceof String && e.getValue() instanceof String) {
                    labels.put((String) e.getKey(), e.getValue());
                }
            }
            wire.put("pod_labels", labels);
        }

        // Keep only whitelisted keys to rule out mixed payloads.
        wire.keySet().retainAll(ALLOWED_WIRE_KEYS);
        return Optional.of(new TemplateWire(wire, usedContainers));
    }

    /** {@code [str(x) for x in ids if isinstance(x, str) and x.strip()]}; non-lists become {@code []}. */
    private static List<String> stringIds(Object raw) {
        List<String> out = new ArrayList<>();
        if (!(raw instanceof List)) {
            return out;
        }
        for (Object x : (List<?>) raw) {
            if (x instanceof String && !((String) x).strip().isEmpty()) {
                out.add((String) x);
            }
        }
        return out;
    }

    /**
     * Local pre-save check of one "template + containers" combination (shares the foundation validation with
     * Runtime).
     *
     * <p>Reads no DB and no network; an invalid combination raises, and callers must call this before persisting.
     * Disabled templates are not in the pushed projection and are skipped (otherwise they would be treated as
     * "unreferenced containers").
     *
     * @param templateRow service config template row
     * @param containers target container wires
     * @throws RuntimeException the error raised by {@code RuntimeValidation#raiseFromValidationErrors}
     */
    public static void preflightTemplateBinding(Map<String, Object> templateRow,
            List<Map<String, Object>> containers) {
        if (Boolean.FALSE.equals(g(templateRow, "enabled", true))) {
            return;
        }
        Optional<TemplateWire> wired = serviceTemplateWireFromContainers(templateRow, containers);
        if (wired.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("containers", wired.get().containers());
        payload.put("templates", new ArrayList<>(List.of(wired.get().wire())));
        payload.put("scopes", new ArrayList<>());
        List<Map<String, String>> errors = Validate.validateServiceConfigPayload(payload);
        if (!errors.isEmpty()) {
            String tid = strOr(g(templateRow, "template_id"), "");
            RuntimeValidation.raiseFromValidationErrors(errors, tid);
        }
    }

    // ------------------------------------------------------------------ full projection and sync

    /**
     * Projects all Service Resources of an instance into Runtime {@code {containers, templates, scopes}}
     * (reading everything from the DB).
     *
     * @param handler DB handler
     * @param clusterId instance id
     * @return the projection
     */
    public Map<String, List<Map<String, Object>>> buildRuntimeConfig(DbHandler handler, String clusterId) {
        return buildRuntimeConfig(handler, clusterId, null, null, null);
    }

    /**
     * Projects all Service Resources of an instance into Runtime {@code {containers, templates, scopes}}.
     *
     * <p>{@code resourceRows} / {@code templateOverrides} (template_id to template row; a {@code null} value
     * means "template does not exist") / {@code containerOverrides} (container_id to wire) may carry the target
     * state not yet persisted, for "sync first, then write the DB".
     *
     * @param handler DB handler
     * @param clusterId instance id
     * @param resourceRows target resource rows, or {@code null} to read them from the DB
     * @param templateOverrides target template rows by id, or {@code null}
     * @param containerOverrides target container wires by id, or {@code null}
     * @return the projection
     */
    public Map<String, List<Map<String, Object>>> buildRuntimeConfig(DbHandler handler, String clusterId,
            List<Map<String, Object>> resourceRows, Map<String, Map<String, Object>> templateOverrides,
            Map<String, Map<String, Object>> containerOverrides) {
        List<Map<String, Object>> resources;
        if (resourceRows == null) {
            Map<String, Object> filters = new HashMap<>();
            filters.put("cluster_id", clusterId);
            resources = handler.listRecords(
                    InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName(), filters, CAP, 0);
        } else {
            resources = resourceRows;
        }

        Map<String, Map<String, Object>> templates = new LinkedHashMap<>();
        Map<String, Map<String, Object>> containersById = new LinkedHashMap<>();
        List<Map<String, Object>> scopes = new ArrayList<>();

        for (Map<String, Object> resource : resources) {
            String rid = strOr(g(resource, "resource_id"), "").strip();
            if (rid.isEmpty()) {
                continue;
            }
            if (!PyCompat.truthy(g(resource, "enabled", true)) || isExpired(g(resource, "expires_at"))) {
                continue;
            }

            String serviceId = strOr(g(resource, "ref_template_id"), "").strip();
            Map<String, Object> service = null;
            if (templateOverrides != null && !templateOverrides.isEmpty()
                    && templateOverrides.containsKey(serviceId)) {
                service = templateOverrides.get(serviceId);
            } else if (!serviceId.isEmpty()) {
                Map<String, Object> templateFilter = new HashMap<>();
                templateFilter.put("template_id", serviceId);
                service = handler.get(TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName(), templateFilter)
                        .orElse(null);
            }
            if (service == null || !PyCompat.truthy(g(service, "enabled", true))) {
                LOG.warn("runtime sync skipped resource without enabled service template: {}", rid);
                continue;
            }

            Optional<TemplateWire> wired = serviceTemplateWire(handler, service, containerOverrides);
            if (wired.isEmpty()) {
                LOG.warn("runtime sync skipped resource {}: template {} cannot form split payload", rid, serviceId);
                continue;
            }
            templates.put(serviceId, wired.get().wire());
            for (Map<String, Object> container : wired.get().containers()) {
                String cid = strOr(container.get("container_id"), "");
                if (!cid.isEmpty()) {
                    containersById.put(cid, container);
                }
            }

            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("scope_id", scopeId(rid));
            scope.put("index", intOr(g(resource, "priority", 0), 0));
            scope.put("template_id", serviceId);
            scope.put("routing_rules", ruleGroupsToRoutingRules(
                    ScopeMatchExprParser.matchExprToRuleGroups(g(resource, "match_expr"))));
            scope.put("enabled", PyCompat.truthy(g(resource, "enabled", true)));
            scope.put("expires_at", Utils.isoDatetime(g(resource, "expires_at")));
            scope.put("data", g(resource, "data") instanceof Map ? g(resource, "data") : null);
            scopes.add(scope);
        }

        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        out.put("containers", new ArrayList<>(containersById.values()));
        out.put("templates", new ArrayList<>(templates.values()));
        out.put("scopes", scopes);
        return out;
    }

    /**
     * Local pre-check of the projection to push to Runtime (no network, no DB writes).
     *
     * <p>The validation comes from {@code foundation.config_contract}, the same rules as Runtime
     * {@code config_sync}, so Manager never accepts a save that Runtime then rejects with a whole-payload 400
     * (issue #203).
     *
     * @param rawdata projection {@code {containers, templates, scopes}}
     * @return validation errors ({@code path}, {@code message}); empty when valid
     */
    public static List<Map<String, String>> validateRuntimeConfigPayload(Map<String, ?> rawdata) {
        return Validate.validateServiceConfigPayload(rawdata);
    }

    /**
     * Full sync of the Service Resource projection to the instance's Runtime (reading everything from the DB).
     *
     * @param handler DB handler
     * @param clusterId instance id
     * @return the Runtime response body, or {@code {skipped: true}} without a runtime endpoint
     */
    public Map<String, Object> syncRuntimeConfig(DbHandler handler, String clusterId) {
        return syncRuntimeConfig(handler, clusterId, null, null, null);
    }

    /**
     * Full sync of the Service Resource projection to the instance's Runtime.
     *
     * <p>The target address is the instance's {@code runtime_host} (symmetric with the Gateway push). Callers
     * should pass {@code resourceRows} / {@code templateOverrides} / {@code containerOverrides} (target state)
     * before writing the Manager DB, to avoid Manager/Runtime divergence. Without a runtime endpoint the sync is
     * skipped (returns {@code {skipped: true}}); other HTTP errors propagate. The projection is validated locally
     * with foundation first, so invalid configuration is rejected before the Manager DB is written (issue #203,
     * same rules as Runtime config_sync).
     *
     * @param handler DB handler
     * @param clusterId instance id
     * @param resourceRows target resource rows, or {@code null}
     * @param templateOverrides target template rows by id, or {@code null}
     * @param containerOverrides target container wires by id, or {@code null}
     * @return the Runtime response body, or {@code {skipped: true}}
     */
    public Map<String, Object> syncRuntimeConfig(DbHandler handler, String clusterId,
            List<Map<String, Object>> resourceRows, Map<String, Map<String, Object>> templateOverrides,
            Map<String, Map<String, Object>> containerOverrides) {
        Map<String, List<Map<String, Object>>> rawdata = buildRuntimeConfig(handler, clusterId, resourceRows,
                templateOverrides, containerOverrides);
        List<Map<String, String>> errors = validateRuntimeConfigPayload(rawdata);
        if (!errors.isEmpty()) {
            RuntimeValidation.raiseFromValidationErrors(errors, clusterId == null ? "" : clusterId);
        }
        Map<String, Object> envelope = envelope("config_sync", "manager-", clusterId, rawdata);
        Map<String, Object> body;
        try {
            body = client.runtimeRequest(clusterId, "POST", "/api/session/config_sync", envelope, handler);
        } catch (IllegalArgumentException exc) {
            String msg = String.valueOf(exc.getMessage());
            if (msg.contains("no runtime_host") || msg.contains("instance not found")) {
                LOG.info("no runtime endpoint for cluster_id={}; runtime sync skipped", clusterId);
                Map<String, Object> skipped = new LinkedHashMap<>();
                skipped.put("skipped", true);
                return skipped;
            }
            throw exc;
        }
        LOG.info("runtime config synced cluster_id={} containers={} templates={} scopes={}", clusterId,
                rawdata.get("containers").size(), rawdata.get("templates").size(), rawdata.get("scopes").size());
        // routing mode: register external AgentServers by the instance's static Pod count (idempotent).
        // Pod names are fixed {prefix}-{0..N-1} (StatefulSet stable naming), host is the headless service DNS
        // (the name heals after Pod rebuild). Pending pods are healed by the runtime background adopt loop.
        try {
            registerExternalPods(handler, clusterId, rawdata);
        } catch (RuntimeException exc) {
            // Mirrors the Python `except Exception`: registration failure must not fail the config sync.
            LOG.error("register external pods failed cluster_id={}", clusterId, exc);
        }
        return body;
    }

    private static Map<String, Object> envelope(String type, String requestPrefix, String clusterId,
            Object rawdata) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("group_id", clusterId);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", requestPrefix + UUID.randomUUID().toString().replace("-", ""));
        metadata.put("session_id", null);
        metadata.put("user_id", "manager");
        metadata.put("bot_id", "manager");
        metadata.put("extra", extra);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", type);
        envelope.put("metadata", metadata);
        envelope.put("rawdata", rawdata);
        return envelope;
    }

    /**
     * routing mode: registers external AgentServer Pods (idempotent; pending pods are healed by adopt).
     *
     * <p>The Pod list comes from the deployment-injected {@code AGENTSERVER_POD_DNS_LIST} (comma-separated headless
     * service DNS names, same source as the StatefulSet replica count); the Pod name is the first DNS label.
     * Returns empty outside routing mode, without an injected list, or when there is nothing to register.
     *
     * @param handler DB handler
     * @param clusterId instance id
     * @param rawdata projection already built by the caller, or {@code null} to build it from the DB
     * @return {@code {pods: n, scopes: {scope_id: runtime response}}}, or empty
     */
    public Optional<Map<String, Object>> registerExternalPods(DbHandler handler, String clusterId,
            Map<String, List<Map<String, Object>>> rawdata) {
        String mode = environment.getProperty("AGENT_RUNTIME_DEPLOY_MODE", "").strip().toLowerCase(Locale.ROOT);
        if (!"routing".equals(mode)) {
            return Optional.empty();
        }
        String dnsEnv = environment.getProperty("AGENTSERVER_POD_DNS_LIST", "").strip();
        if (dnsEnv.isEmpty()) {
            LOG.info("register external pods skipped: AGENTSERVER_POD_DNS_LIST not set cluster_id={}", clusterId);
            return Optional.empty();
        }
        Map<String, List<Map<String, Object>>> projection = rawdata == null
                ? buildRuntimeConfig(handler, clusterId) : rawdata;
        List<String> scopeIds = new ArrayList<>();
        for (Map<String, Object> s : projection.getOrDefault("scopes", List.of())) {
            if (PyCompat.truthy(s.get("scope_id"))) {
                scopeIds.add(str(s.get("scope_id")));
            }
        }
        if (scopeIds.isEmpty()) {
            return Optional.empty();
        }
        List<Map<String, Object>> pods = new ArrayList<>();
        for (String entry : dnsEnv.split(",", -1)) {
            String host = entry.strip();
            if (!host.isEmpty()) {
                Map<String, Object> pod = new LinkedHashMap<>();
                int dot = host.indexOf('.');
                pod.put("name", dot >= 0 ? host.substring(0, dot) : host);
                pod.put("host", host);
                pods.add(pod);
            }
        }
        if (pods.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> scopesResult = new LinkedHashMap<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pods", pods.size());
        result.put("scopes", scopesResult);
        for (String scopeId : scopeIds) {
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("scope_id", scopeId);
            raw.put("pods", pods);
            Map<String, Object> envelope = envelope("register_pods", "manager-register-", clusterId, raw);
            scopesResult.put(scopeId,
                    client.runtimeRequest(clusterId, "POST", "/api/session/register_pods", envelope, handler));
            LOG.info("external agentserver pods registered cluster_id={} scope_id={} pods={}", clusterId, scopeId,
                    pods.size());
        }
        return Optional.of(result);
    }
}
