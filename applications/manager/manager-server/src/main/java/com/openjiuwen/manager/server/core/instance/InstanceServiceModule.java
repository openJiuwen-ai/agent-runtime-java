/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.core.quota.QuotaPolicySyncResult;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.manager.server.schemas.InstanceDetail;
import com.openjiuwen.manager.server.security.Keys;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/instance/instance_service.py.
 *
 * <p>Module-level functions of the Python module: instance onboarding and Gateway / Runtime liveness (health probe
 * results). Functions that touch the database are instance methods of this bean; pure helpers are static.
 *
 * <p>The Python module imports several collaborators lazily inside the functions (log masking, config push
 * endpoint, data lifecycle, runtime config sync, cluster identity, keys) to break import cycles. The Java bean
 * resolves the same collaborators lazily through {@link ObjectProvider} so that Spring does not see a constructor
 * cycle either.
 *
 * @since 2026-12-18
 */
@Component
public class InstanceServiceModule {
    /** {@code ServiceSide = "gateway"}. */
    public static final String SIDE_GATEWAY = "gateway";

    /** {@code ServiceSide = "runtime"}. */
    public static final String SIDE_RUNTIME = "runtime";

    /** Sort fields the database may order instances by. */
    public static final Set<String> DB_INSTANCE_SORT_FIELDS = Set.of(
            "cluster_name",
            "namespace",
            "gateway_status",
            "gateway_last_alive",
            "runtime_status",
            "runtime_last_alive",
            "updated_at");

    /** Default instance ordering: {@code updated_at DESC}. */
    public static final List<Map.Entry<String, Boolean>> DEFAULT_INSTANCE_ORDER_BY =
            List.of(Map.entry("updated_at", Boolean.TRUE));

    /** {@code _INSTANCE_TABLE}. */
    public static final String INSTANCE_TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();

    /** {@code _LOG_MASKING_SEEDED_KEY}: data flag set once the builtin log masking seed ran. */
    public static final String LOG_MASKING_SEEDED_KEY = "log_masking_seeded";

    /**
     * Stored only inside {@code instance_info.data}; API responses strip it. When pushing the name / namespace fails
     * transiently, the next successful Gateway probe pushes it again. 4xx is not recorded, so an old Gateway or a
     * standalone deployment without that endpoint is not hit by every heartbeat.
     */
    public static final String CLUSTER_IDENTITY_PUSH_PENDING_KEY = "cluster_identity_push_pending";

    /** Retired fields once written into the data JSON; stripped on read and write. */
    static final List<String> RETIRED_DATA_KEYS = List.of(
            "user_web_host",
            "user_web_status",
            "user_web_last_alive",
            "gateway_web_http_host",
            "gateway_web_ws_host");

    private static final Logger LOG = LoggerFactory.getLogger(InstanceServiceModule.class);

    private static final int MAX_CLUSTER_ID_ATTEMPTS = 10;

    private static final Pattern CLUSTER_ID_RE = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9_-]{0,62}[A-Za-z0-9])?$");

    private static final Pattern HTTP_PUSH_REJECTED_RE = Pattern.compile("HTTP push rejected status=(\\d+)");

    private static final int HOST_MAX_LEN = 512;

    private static final int NAMESPACE_MAX_LEN = 64;

    /** gateway_status values that trigger a full config push when switching to online. */
    private static final Set<String> GATEWAY_STATUS_NEEDS_FULL_SYNC = Set.of("pending", "offline");

    /** runtime_status values that trigger a full config push when switching to online. */
    private static final Set<String> RUNTIME_STATUS_NEEDS_FULL_SYNC = Set.of("pending", "offline");

    private static final int CONFLICT_LOOKUP_LIMIT = 10;

    private final ObjectProvider<LogMaskingRule> logMaskingRule;

    private final ObjectProvider<Endpoint> endpoint;

    private final ObjectProvider<InstanceDataLifecycle> instanceDataLifecycle;

    private final ObjectProvider<RuntimeConfigSync> runtimeConfigSync;

    private final ObjectProvider<ClusterIdentity> clusterIdentity;

    private final ObjectProvider<Keys> keys;

    /**
     * Creates the module bean.
     *
     * @param logMaskingRule log masking rule module (lazy, Python imports it inside the function)
     * @param endpoint config push endpoint resolver (lazy)
     * @param instanceDataLifecycle instance data lifecycle (lazy)
     * @param runtimeConfigSync runtime config sync (lazy)
     * @param clusterIdentity cluster identity push (lazy)
     * @param keys security keys module (lazy)
     */
    public InstanceServiceModule(
            ObjectProvider<LogMaskingRule> logMaskingRule,
            ObjectProvider<Endpoint> endpoint,
            ObjectProvider<InstanceDataLifecycle> instanceDataLifecycle,
            ObjectProvider<RuntimeConfigSync> runtimeConfigSync,
            ObjectProvider<ClusterIdentity> clusterIdentity,
            ObjectProvider<Keys> keys) {
        this.logMaskingRule = logMaskingRule;
        this.endpoint = endpoint;
        this.instanceDataLifecycle = instanceDataLifecycle;
        this.runtimeConfigSync = runtimeConfigSync;
        this.clusterIdentity = clusterIdentity;
        this.keys = keys;
    }

    // ------------------------------------------------------------------ pure helpers

    /**
     * {@code _norm_namespace}: trimmed namespace cut to 64 characters, {@code "default"} when blank.
     *
     * @param value raw namespace
     * @return normalised namespace
     */
    static String normNamespace(Object value) {
        String text = value == null ? "" : String.valueOf(value).strip();
        if (text.isEmpty()) {
            return "default";
        }
        return text.length() > NAMESPACE_MAX_LEN ? text.substring(0, NAMESPACE_MAX_LEN) : text;
    }

    /**
     * {@code _norm_host}: trimmed host without trailing slashes, cut to 512 characters; empty when blank or null.
     *
     * @param value raw host
     * @return normalised host or empty
     */
    static Optional<String> normHost(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        String text = rstripSlash(String.valueOf(value).strip());
        if (text.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(text.length() > HOST_MAX_LEN ? text.substring(0, HOST_MAX_LEN) : text);
    }

    private static String rstripSlash(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * Python {@code str(getattr(row, key, "") or "")}.
     *
     * @param row DB row
     * @param key column
     * @return string value, empty when missing/falsy
     */
    static String text(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null || Boolean.FALSE.equals(value) || "".equals(value)) {
            return "";
        }
        return String.valueOf(value);
    }

    static boolean matchesInstanceSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        List<String> fields = List.of(
                text(row, "cluster_id"),
                text(row, "cluster_name"),
                text(row, "gateway_status"),
                text(row, "runtime_status"),
                text(row, "namespace"));
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code _instance_row_to_summary}: the {@code InstanceSummary.model_dump()} dict of a row.
     *
     * @param row instance_info row
     * @return summary dict in InstanceSummary field order
     */
    static Map<String, Object> instanceRowToSummary(Map<String, Object> row) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("cluster_id", row.get("cluster_id"));
        summary.put("cluster_name", row.get("cluster_name"));
        String namespace = text(row, "namespace");
        summary.put("namespace", namespace.isEmpty() ? "default" : namespace);
        summary.put("space_id", row.get("space_id"));
        summary.put("gateway_host", text(row, "gateway_host"));
        summary.put("gateway_status", row.get("gateway_status"));
        summary.put("gateway_last_alive", Utils.isoDatetime(row.get("gateway_last_alive")));
        summary.put("runtime_host", text(row, "runtime_host"));
        summary.put("runtime_status", row.get("runtime_status"));
        summary.put("runtime_last_alive", Utils.isoDatetime(row.get("runtime_last_alive")));
        summary.put("created_at", Utils.isoDatetime(row.get("created_at")));
        summary.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return summary;
    }

    /**
     * {@code _public_instance_data}: responses never carry the push-retry marker, so the frontend cannot write it
     * back with the whole blob.
     *
     * @param data raw data column value
     * @return data without the marker (null when it becomes empty)
     */
    public static Object publicInstanceData(Object data) {
        if (!(data instanceof Map<?, ?> map) || !map.containsKey(CLUSTER_IDENTITY_PUSH_PENDING_KEY)) {
            return data;
        }
        Map<String, Object> pub = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!CLUSTER_IDENTITY_PUSH_PENDING_KEY.equals(entry.getKey())) {
                pub.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return pub.isEmpty() ? null : pub;
    }

    /**
     * {@code _instance_row_to_detail}.
     *
     * @param row instance_info row
     * @return detail model
     */
    @SuppressWarnings("unchecked")
    static InstanceDetail instanceRowToDetail(Map<String, Object> row) {
        Map<String, Object> s = instanceRowToSummary(row);
        Object data = publicInstanceData(row.get("data"));
        return new InstanceDetail(
                (String) s.get("cluster_id"),
                (String) s.get("cluster_name"),
                (String) s.get("namespace"),
                (String) s.get("space_id"),
                (String) s.get("gateway_host"),
                (String) s.get("gateway_status"),
                (String) s.get("gateway_last_alive"),
                (String) s.get("runtime_host"),
                (String) s.get("runtime_status"),
                (String) s.get("runtime_last_alive"),
                (String) s.get("created_at"),
                (String) s.get("updated_at"),
                (String) row.get("description"),
                data instanceof Map ? (Map<String, Object>) data : null,
                (String) row.get("created_by"),
                (String) row.get("updated_by"));
    }

    /**
     * {@code _instance_data_dict}: a copy of the data column when it is a dict, otherwise an empty dict.
     *
     * @param row instance row or null
     * @return mutable copy
     */
    static Map<String, Object> instanceDataDict(Map<String, Object> row) {
        Object data = row == null ? null : row.get("data");
        Map<String, Object> out = new LinkedHashMap<>();
        if (data instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    static boolean clusterIdentityPushPending(Map<String, Object> row) {
        return Boolean.TRUE.equals(instanceDataDict(row).get(CLUSTER_IDENTITY_PUSH_PENDING_KEY));
    }

    /**
     * {@code _cluster_identity_failure_is_transient}: timeouts and 5xx are retried. 4xx (including an old Gateway
     * or standalone deployment without the endpoint) is not.
     *
     * @param exc push failure
     * @return whether a retry marker should be kept
     */
    static boolean clusterIdentityFailureIsTransient(Throwable exc) {
        String message = exc.getMessage() == null ? "" : exc.getMessage();
        if (message.contains("HTTP push failed")) {
            return true;
        }
        Matcher matched = HTTP_PUSH_REJECTED_RE.matcher(message);
        return matched.find() && matched.group(1).startsWith("5");
    }

    /**
     * {@code _instance_data_for_store}: drops the retry marker sent by the client; an existing pending state is kept
     * by the server.
     *
     * @param incoming data value from the request
     * @param pushPending whether to keep the pending marker
     * @return cleaned dict or null when empty
     */
    static Map<String, Object> instanceDataForStore(Object incoming, boolean pushPending) {
        Map<String, Object> cleaned = new LinkedHashMap<>();
        if (incoming instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                cleaned.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            cleaned = stripRetiredDataKeys(cleaned);
            cleaned.remove(CLUSTER_IDENTITY_PUSH_PENDING_KEY);
        }
        if (pushPending) {
            cleaned.put(CLUSTER_IDENTITY_PUSH_PENDING_KEY, Boolean.TRUE);
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    /**
     * {@code _strip_retired_data_keys}: removes retired fields so they do not linger in the data JSON.
     *
     * @param data data dict
     * @return copy without retired keys
     */
    static Map<String, Object> stripRetiredDataKeys(Map<String, Object> data) {
        Map<String, Object> cleaned = new LinkedHashMap<>(data);
        for (String key : RETIRED_DATA_KEYS) {
            cleaned.remove(key);
        }
        return cleaned;
    }

    /**
     * {@code normalize_requested_cluster_id}: a cluster ID given at creation must be 1-64 letters, digits,
     * underscores or hyphens.
     *
     * @param raw requested ID
     * @return trimmed ID
     * @throws IllegalArgumentException when invalid (Python ValueError)
     */
    public static String normalizeRequestedClusterId(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (!CLUSTER_ID_RE.matcher(text).matches()) {
            throw new IllegalArgumentException(
                    "cluster_id must be 1-64 characters of letters, digits, '_' or '-'");
        }
        return text;
    }

    /**
     * {@code _resolve_service_side}.
     *
     * @param serviceType "gateway" (default when blank) or "runtime"
     * @return the side
     * @throws IllegalArgumentException when unsupported
     */
    static String resolveServiceSide(String serviceType) {
        String st = (serviceType == null ? SIDE_GATEWAY : serviceType).strip().toLowerCase(Locale.ROOT);
        if (st.isEmpty() || SIDE_GATEWAY.equals(st)) {
            return SIDE_GATEWAY;
        }
        if (SIDE_RUNTIME.equals(st)) {
            return SIDE_RUNTIME;
        }
        throw new IllegalArgumentException("unsupported service_type: " + pyRepr(serviceType));
    }

    private static String pyRepr(String value) {
        if (value == null) {
            return "None";
        }
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private static String stripOrEmpty(String value) {
        return value == null ? "" : value.strip();
    }

    // ------------------------------------------------------------------ DB functions

    /**
     * {@code _find_config_host_conflict}: the row of another instance already using {@code host} in the same
     * config host column.
     *
     * @param handler DB handler
     * @param host host to check
     * @param column {@code gateway_host} or {@code runtime_host}
     * @return the conflicting row or empty
     */
    public Optional<Map<String, Object>> findConfigHostConflict(DbHandler handler, String host, String column) {
        return findConfigHostConflict(handler, host, column, null);
    }

    /**
     * {@code _find_config_host_conflict} with {@code exclude_cluster_id}.
     *
     * @param handler DB handler
     * @param host host to check
     * @param column {@code gateway_host} or {@code runtime_host}
     * @param excludeClusterId instance to ignore, may be null
     * @return the conflicting row or empty
     */
    public Optional<Map<String, Object>> findConfigHostConflict(DbHandler handler, String host, String column,
            String excludeClusterId) {
        Optional<String> normalized = normHost(host);
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        String exclude = stripOrEmpty(excludeClusterId);
        List<Map<String, Object>> rows = handler.listRecords(
                INSTANCE_TABLE, Map.of(column, normalized.get()), CONFLICT_LOOKUP_LIMIT, 0);
        for (Map<String, Object> row : rows) {
            String jid = text(row, "cluster_id");
            if (!exclude.isEmpty() && jid.equals(exclude)) {
                continue;
            }
            return Optional.of(row);
        }
        return Optional.empty();
    }

    /**
     * {@code _assert_config_host_available}: rejects a config host already used by another instance in the same
     * column.
     *
     * @param handler DB handler
     * @param host host to check
     * @param column {@code gateway_host} or {@code runtime_host}
     * @param excludeClusterId instance to ignore (the one being updated), may be null
     * @throws IllegalArgumentException when the host is taken
     */
    public void assertConfigHostAvailable(DbHandler handler, String host, String column, String excludeClusterId) {
        Optional<Map<String, Object>> conflict = findConfigHostConflict(handler, host, column, excludeClusterId);
        if (conflict.isPresent()) {
            throw new IllegalArgumentException(
                    column + " already in use by instance " + text(conflict.get(), "cluster_id"));
        }
    }

    /**
     * {@code is_log_masking_seeded}: true when {@code instance_info.data.log_masking_seeded} says the builtin seed
     * already ran.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @return whether seeded
     */
    public boolean isLogMaskingSeeded(DbHandler handler, String clusterId) {
        String jid = stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            return false;
        }
        Object seeded = instanceDataDict(getInstanceRow(handler, jid).orElse(null)).get(LOG_MASKING_SEEDED_KEY);
        return pyTruthy(seeded);
    }

    private static boolean pyTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0;
        }
        if (value instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        return true;
    }

    /**
     * {@code create_instance_row}: inserts an instance row with server defaults.
     *
     * @param handler DB handler
     * @param rowData column values
     * @return the created row
     * @throws IllegalArgumentException when the cluster_id primary key is already taken
     */
    public Map<String, Object> createInstanceRow(DbHandler handler, Map<String, Object> rowData) {
        Object now = Utils.utcNow();
        Map<String, Object> payload = new LinkedHashMap<>(rowData);
        setDefault(payload, "created_at", now);
        setDefault(payload, "updated_at", now);
        setDefault(payload, "namespace", "default");
        setDefault(payload, "gateway_status", "pending");
        setDefault(payload, "gateway_last_alive", null);
        setDefault(payload, "runtime_status", "pending");
        setDefault(payload, "runtime_last_alive", null);
        // The columns stay for now; business code no longer writes them, so give defaults to avoid NOT NULL
        // insert failures.
        setDefault(payload, "user_web_host", "");
        setDefault(payload, "user_web_status", "pending");
        setDefault(payload, "user_web_last_alive", null);
        setDefault(payload, "space_id", "default");
        try {
            return handler.create(INSTANCE_TABLE, payload);
        } catch (DataIntegrityViolationException exc) {
            // There is no mutual exclusion between the duplicate check and the insert. A primary key conflict is
            // the final verdict that the ID could not be taken.
            Object clusterId = payload.get("cluster_id");
            throw new IllegalArgumentException(
                    "cluster_id already exists: " + (clusterId == null ? "" : clusterId), exc);
        }
    }

    /** Python {@code dict.setdefault(key, value)}: keeps an explicit None. */
    private static void setDefault(Map<String, Object> payload, String key, Object value) {
        if (!payload.containsKey(key)) {
            payload.put(key, value);
        }
    }

    /**
     * {@code get_instance_row}.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @return the instance_info row or empty
     */
    public Optional<Map<String, Object>> getInstanceRow(DbHandler handler, String clusterId) {
        return handler.get(INSTANCE_TABLE, byClusterId(clusterId));
    }

    /**
     * Filter dict {@code {"cluster_id": clusterId}} (null-safe, unlike {@code Map.of}).
     *
     * @param clusterId instance ID
     * @return filter map
     */
    static Map<String, Object> byClusterId(String clusterId) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        return filters;
    }

    /**
     * {@code generate_unique_cluster_id}: a {@code cluster_id} not used in {@code instance_info} yet.
     *
     * @param handler DB handler
     * @return fresh UUID string
     * @throws IllegalStateException after 10 collisions (Python RuntimeError)
     */
    public String generateUniqueClusterId(DbHandler handler) {
        for (int i = 0; i < MAX_CLUSTER_ID_ATTEMPTS; i++) {
            String clusterId = Utils.newUuid4();
            if (getInstanceRow(handler, clusterId).isEmpty()) {
                return clusterId;
            }
        }
        throw new IllegalStateException("failed to generate unique cluster_id after retries");
    }

    /**
     * {@code resolve_cluster_id}: the ID used to create an instance. A requested value is claimed, otherwise a
     * UUID is generated.
     *
     * @param handler DB handler
     * @param requested requested ID or null
     * @return the cluster ID
     * @throws IllegalArgumentException when invalid or already taken
     */
    public String resolveClusterId(DbHandler handler, String requested) {
        String text = stripOrEmpty(requested);
        if (text.isEmpty()) {
            return generateUniqueClusterId(handler);
        }
        String clusterId = normalizeRequestedClusterId(text);
        if (getInstanceRow(handler, clusterId).isPresent()) {
            throw new IllegalArgumentException("cluster_id already exists: " + clusterId);
        }
        return clusterId;
    }

    /**
     * {@code bootstrap_gateway_log_masking}: first Gateway online: MDB builtin seed plus a bulk push to GDB
     * ({@code op=sync}). Failures are only logged.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     */
    public void bootstrapGatewayLogMasking(DbHandler handler, String clusterId) {
        String jid = stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            return;
        }
        try {
            LogMaskingRule rules = logMaskingRule.getObject();
            if (!isLogMaskingSeeded(handler, jid)) {
                int seeded = rules.seedBuiltinLogMaskingRules(handler, jid);
                mergeInstanceData(handler, jid, Map.of(LOG_MASKING_SEEDED_KEY, Boolean.TRUE));
                if (seeded != 0) {
                    LOG.info("[Instance] seeded {} builtin log_masking_rule row(s) for {}", seeded, jid);
                } else {
                    LOG.info("[Instance] log_masking builtin seed completed for {} (no new rows)", jid);
                }
            }
            Map<String, Object> syncAck = rules.pushLogMaskingRulesSyncToGateway(handler, jid);
            LOG.info("[Instance] log_masking_rule sync on gateway online cluster_id={} success={}",
                    jid, syncAck.get("success_flag"));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": the bootstrap is best-effort and must not fail the caller.
            LOG.warn("[Instance] log_masking_rule bootstrap failed for {}", jid, exc);
        }
    }

    /**
     * {@code maybe_full_sync_gateway_on_online}: full config push when {@code gateway_status} goes from
     * pending/offline to online. Failures are only logged and never affect the heartbeat / status update itself.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @param previousGatewayStatus status before the update
     */
    public void maybeFullSyncGatewayOnOnline(DbHandler handler, String clusterId, String previousGatewayStatus) {
        String prev = stripOrEmpty(previousGatewayStatus).toLowerCase(Locale.ROOT);
        if (!GATEWAY_STATUS_NEEDS_FULL_SYNC.contains(prev)) {
            return;
        }
        String jid = stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            return;
        }
        try {
            endpoint.getObject().requireGatewayEndpoint(jid);
        } catch (IllegalArgumentException exc) {
            LOG.info("[Instance] skip full sync on online: no gateway_host cluster_id={} prev_status={}", jid, prev);
            return;
        }
        try {
            Map<String, Object> results = instanceDataLifecycle.getObject().syncDataToGatewayOnRegister(handler, jid);
            if (quotaSyncPartiallyFailed(results.get("quota_policies"))) {
                LOG.warn("Gateway configuration sync partially failed cluster_id={}", jid);
                return;
            }
            LOG.info("[Instance] full sync after gateway online cluster_id={} prev_status={}", jid, prev);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": the sync is best-effort after a successful probe.
            LOG.warn("[Instance] full sync failed after gateway online cluster_id={} prev_status={}", jid, prev, exc);
        }
    }

    /**
     * {@code any(outcome["failed_policy_ids"] for outcome in quota_results.values())}. The Java quota sync returns
     * {@link QuotaPolicySyncResult} records (the Python TypedDict); dict-shaped outcomes are accepted as well.
     */
    static boolean quotaSyncPartiallyFailed(Object quotaResults) {
        if (!(quotaResults instanceof Map<?, ?> map)) {
            return false;
        }
        for (Object outcome : map.values()) {
            if (outcome instanceof QuotaPolicySyncResult result && !result.failedPolicyIds().isEmpty()) {
                return true;
            }
            if (outcome instanceof Map<?, ?> o && pyTruthy(o.get("failed_policy_ids"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code maybe_full_sync_runtime_on_online}: full {@code config_sync} when {@code runtime_status} goes from
     * pending/offline to online. Symmetric with the Gateway variant: template changes made while the Runtime was
     * offline are not pushed to it, so they must be caught up when it comes back. Failures are only logged.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @param previousRuntimeStatus status before the update
     */
    public void maybeFullSyncRuntimeOnOnline(DbHandler handler, String clusterId, String previousRuntimeStatus) {
        String prev = stripOrEmpty(previousRuntimeStatus).toLowerCase(Locale.ROOT);
        if (!RUNTIME_STATUS_NEEDS_FULL_SYNC.contains(prev)) {
            return;
        }
        String jid = stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> result = runtimeConfigSync.getObject().syncRuntimeConfig(handler, jid);
            if (result != null && pyTruthy(result.get("skipped"))) {
                LOG.info("[Instance] skip runtime full sync on online: no runtime endpoint cluster_id={} "
                        + "prev_status={}", jid, prev);
                return;
            }
            LOG.info("[Instance] full sync after runtime online cluster_id={} prev_status={}", jid, prev);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": the sync is best-effort after a successful probe.
            LOG.warn("[Instance] full sync failed after runtime online cluster_id={} prev_status={}", jid, prev, exc);
        }
    }

    /**
     * {@code apply_health_probe_result}: updates status / last_alive of one side from a Manager probe.
     *
     * <ul>
     *   <li>alive: set online and refresh last_alive; Gateway / Runtime going pending/offline to online triggers
     *       their full push (Gateway: bootstrap; Runtime: config_sync)</li>
     *   <li>failure: set offline only when currently online; pending stays unchanged</li>
     * </ul>
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @param serviceType "gateway" or "runtime"
     * @param alive probe result
     * @return whether the row was changed
     */
    public boolean applyHealthProbeResult(DbHandler handler, String clusterId, String serviceType, boolean alive) {
        String jid = stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            return false;
        }
        Optional<Map<String, Object>> found = getInstanceRow(handler, jid);
        if (found.isEmpty()) {
            return false;
        }
        Map<String, Object> row = found.get();
        String side = resolveServiceSide(serviceType);
        Object now = Utils.utcNow();

        String statusKey = side + "_status";
        String prevStatus = text(row, statusKey);

        if (alive) {
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(statusKey, "online");
            updates.put(side + "_last_alive", now);
            updates.put("updated_at", now);
            updates.put("updated_by", "health-probe");
            handler.update(INSTANCE_TABLE, byClusterId(jid), updates);
            if (SIDE_GATEWAY.equals(side)) {
                maybeFullSyncGatewayOnOnline(handler, jid, prevStatus);
                // Decide with the row read when the probe started. The status update does not touch data, so no
                // extra read is needed when there is no marker.
                if (clusterIdentityPushPending(row)) {
                    pushClusterIdentity(handler, jid);
                }
            } else if (SIDE_RUNTIME.equals(side)) {
                maybeFullSyncRuntimeOnOnline(handler, jid, prevStatus);
            } else {
                LOG.debug("[Instance] no online hook for side={}", side);
            }
            return true;
        }

        if ("online".equals(prevStatus)) {
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(statusKey, "offline");
            updates.put("updated_at", now);
            updates.put("updated_by", "health-probe");
            handler.update(INSTANCE_TABLE, byClusterId(jid), updates);
            return true;
        }
        return false;
    }

    /**
     * {@code _write_cluster_identity_push_pending}: records or clears the pending-push marker. Only touches data,
     * not updated_at. Failures are only logged.
     */
    private void writeClusterIdentityPushPending(DbHandler handler, String clusterId, boolean pending) {
        try {
            String jid = stripOrEmpty(clusterId);
            if (jid.isEmpty()) {
                return;
            }
            Optional<Map<String, Object>> row = getInstanceRow(handler, jid);
            if (row.isEmpty()) {
                return;
            }
            Map<String, Object> data = instanceDataDict(row.get());
            if (Boolean.TRUE.equals(data.get(CLUSTER_IDENTITY_PUSH_PENDING_KEY)) == pending) {
                return;
            }
            if (pending) {
                data.put(CLUSTER_IDENTITY_PUSH_PENDING_KEY, Boolean.TRUE);
            } else {
                data.remove(CLUSTER_IDENTITY_PUSH_PENDING_KEY);
            }
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("data", data.isEmpty() ? null : data);
            handler.update(INSTANCE_TABLE, byClusterId(jid), updates);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": the marker is best-effort bookkeeping.
            LOG.warn("[Instance] cluster identity push marker update failed cluster_id={}", clusterId, exc);
        }
    }

    /**
     * {@code _push_cluster_identity}: pushes name / namespace after a change. Failures are only logged and never
     * roll back the instance update. Timeouts or 5xx leave the pending marker so the next successful Gateway probe
     * retries; 4xx clears it, so a standalone or old Gateway without the endpoint is not called on every heartbeat.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     */
    void pushClusterIdentity(DbHandler handler, String clusterId) {
        try {
            clusterIdentity.getObject().pushClusterIdentityToGateway(handler, clusterId);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": a push failure only updates the retry marker.
            LOG.warn("[Instance] cluster identity push failed cluster_id={}", clusterId, exc);
            writeClusterIdentityPushPending(handler, clusterId, clusterIdentityFailureIsTransient(exc));
            return;
        }
        writeClusterIdentityPushPending(handler, clusterId, false);
    }

    /**
     * {@code mark_instance_offline}: marks one side offline (can be called directly when a probe fails).
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @param side "gateway" or "runtime"
     */
    public void markInstanceOffline(DbHandler handler, String clusterId, String side) {
        applyHealthProbeResult(handler, clusterId, side, false);
    }

    /**
     * {@code mark_instance_offline} with the default side {@code "gateway"}.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     */
    public void markInstanceOffline(DbHandler handler, String clusterId) {
        markInstanceOffline(handler, clusterId, SIDE_GATEWAY);
    }

    /**
     * {@code list_instance_rows}: one DB page of instances plus the filtered total.
     *
     * @param handler DB handler
     * @param filter status filters, paging and sort options
     * @return rows and total
     */
    public InstanceRows listInstanceRows(DbHandler handler, InstanceRowsFilter filter) {
        Map<String, Object> filters = new LinkedHashMap<>();
        if (filter.gatewayStatus() != null && !filter.gatewayStatus().isEmpty()) {
            filters.put("gateway_status", filter.gatewayStatus());
        }
        if (filter.runtimeStatus() != null && !filter.runtimeStatus().isEmpty()) {
            filters.put("runtime_status", filter.runtimeStatus());
        }
        long total = handler.countRecords(INSTANCE_TABLE, filters);
        String dbSort = filter.sortBy() != null && DB_INSTANCE_SORT_FIELDS.contains(filter.sortBy())
                ? filter.sortBy() : null;
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(
                dbSort, filter.sortOrder(), DB_INSTANCE_SORT_FIELDS, DEFAULT_INSTANCE_ORDER_BY);
        List<Map<String, Object>> rows = handler.listRecords(
                INSTANCE_TABLE, filters, filter.limit(), filter.offset(), orderBy);
        return new InstanceRows(new ArrayList<>(rows), (int) total);
    }

    /**
     * {@code delete_instance_row}: deletes the link binding, the instance row and the instance encryption public
     * key.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     */
    public void deleteInstanceRow(DbHandler handler, String clusterId) {
        handler.delete(LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF.tableName(),
                byClusterId(clusterId));
        handler.delete(INSTANCE_TABLE, byClusterId(clusterId));
        keys.getObject().deleteInstanceEncPubkey(handler, clusterId);
    }

    /**
     * {@code merge_instance_data}: merges a patch into the {@code instance_info.data} JSON column only.
     *
     * @param handler DB handler
     * @param clusterId instance ID
     * @param patch keys to merge
     * @return the updated row or empty when the instance does not exist
     */
    public Optional<Map<String, Object>> mergeInstanceData(DbHandler handler, String clusterId,
            Map<String, ?> patch) {
        Optional<Map<String, Object>> row = getInstanceRow(handler, clusterId);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> merged = stripRetiredDataKeys(instanceDataDict(row.get()));
        merged.putAll(patch);
        merged = stripRetiredDataKeys(merged);
        Object now = Utils.utcNow();
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("data", merged);
        updates.put("updated_at", now);
        updates.put("updated_by", "system");
        return handler.update(INSTANCE_TABLE, byClusterId(clusterId), updates);
    }

    /**
     * Port of manager_server/core/instance/instance_service.py ({@code list_instance_rows} keyword arguments).
     *
     * @param gatewayStatus gateway_status filter or null
     * @param runtimeStatus runtime_status filter or null
     * @param offset row offset
     * @param limit page size
     * @param sortBy sort field or null
     * @param sortOrder "asc"/"desc" or null
     */
    public record InstanceRowsFilter(String gatewayStatus, String runtimeStatus, int offset, int limit,
            String sortBy, String sortOrder) {
    }

    /**
     * Port of manager_server/core/instance/instance_service.py ({@code list_instance_rows} return tuple).
     *
     * @param rows page rows
     * @param total filtered total
     */
    public record InstanceRows(List<Map<String, Object>> rows, int total) {
    }
}
