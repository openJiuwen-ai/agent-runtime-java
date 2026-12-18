/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.models.DeploymentModels;
import com.openjiuwen.manager.server.schemas.DeploymentCreateBody;
import com.openjiuwen.manager.server.schemas.DeploymentListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Port of manager_server/core/deployment/service.py {@code DeploymentService}.
 *
 * <p>Deployment task service: task lifecycle, default parameters, pre-created product databases and automatic
 * instance registration after success.
 *
 * <p>Execution model: {@link Service} runs the resident background executor loop (mounted at application start,
 * modelled on the heartbeat scanner) that periodically claims pending tasks; a claim is a conditional update
 * ({@code status=pending -> running}, atomic in the DB layer, so naturally safe with several replicas).
 *
 * @since 2026-12-18
 */
@Component
public class DeploymentService {
    private static final Logger LOG = LoggerFactory.getLogger(DeploymentService.class);

    private static final String TASK_TABLE = DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF.tableName();
    private static final String LOG_TABLE = DeploymentModels.DEPLOYMENT_LOG_TABLE_DEF.tableName();
    private static final String DEFAULTS_TABLE = DeploymentModels.DEPLOYMENT_DEFAULT_ENV_TABLE_DEF.tableName();
    private static final String DEFAULTS_ROW_ID = "default";
    private static final String MASK = "******";
    private static final int SCAN_LIMIT = 10_000;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_LOG_LIMIT = 2000;
    private static final int DEPLOYMENT_ID_HEX_LEN = 20;

    private final DbHandler handler;
    private final EnvBuilder envBuilder;
    private final Toolkit toolkit;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler manager database handler
     * @param envBuilder env builder (settings-dependent parts of env_builder.py)
     * @param toolkit tool tree helper
     * @param clockProvider optional clock bean, UTC system clock when absent
     */
    public DeploymentService(DbHandler handler, EnvBuilder envBuilder, Toolkit toolkit,
            ObjectProvider<Clock> clockProvider) {
        this.handler = handler;
        this.envBuilder = envBuilder;
        this.toolkit = toolkit;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
    }

    // ---------- Task lifecycle ----------

    /**
     * Creates a pending deployment task.
     *
     * @param body create request
     * @param actor acting user id
     * @return {@code {deployment_id, status: "pending"}}
     * @throws DeploymentError 503 when deployments are unavailable, 409 when the namespace already has an active
     *     task, 400 for an invalid cluster id
     * @throws IllegalArgumentException when the merged env is invalid (Python {@code ValueError})
     */
    public Map<String, Object> createTask(DeploymentCreateBody body, String actor) {
        Toolkit.ToolAvailability availability = toolkit.checkToolAvailable();
        if (!availability.available()) {
            throw new DeploymentError("部署功能不可用: " + availability.reason(), 503);
        }
        String namespace = Service.strip(body.namespace());
        Map<String, String> stored = getDefaults();
        // Manager-plane completion of the defaults (fills manager DB facts when running in-cluster, only for
        // missing keys; explicit values win)
        Map<String, String> defaults = new LinkedHashMap<>(envBuilder.managerPlaneDefaults(stored));
        defaults.putAll(stored);
        // Full .env.custom text import: parsed keys form the override base, explicit env keys win over text keys
        Map<String, String> parsedText = new LinkedHashMap<>(
                EnvBuilder.parseEnvCustomText(body.envCustomText() == null ? "" : body.envCustomText()));
        Map<String, String> bodyEnv = body.env() == null ? new LinkedHashMap<>() : body.env();
        Map<String, String> overrides = new LinkedHashMap<>(parsedText);
        overrides.putAll(bodyEnv);
        String rawMode = Service.strip(body.deployMode());
        String deployMode = rawMode.isEmpty() ? "full" : rawMode;
        overrides.putIfAbsent("AGENT_RUNTIME_DEPLOY_MODE", deployMode);
        Map<String, String> merged = envBuilder.mergeEnv(defaults, overrides);
        EnvBuilder.validateMergedEnv(merged, namespace);

        Map<String, Object> activeFilter = new LinkedHashMap<>();
        activeFilter.put("namespace", namespace);
        activeFilter.put("status", Service.ACTIVE_STATUSES);
        List<Map<String, Object>> active = handler.listRecords(TASK_TABLE, activeFilter, 10, 0);
        if (!active.isEmpty()) {
            Object activeId = active.get(0).getOrDefault("deployment_id", "?");
            throw new DeploymentError("命名空间 " + namespace + " 已有进行中的部署任务 (" + Service.pyStr(activeId)
                    + ")，待其结束后再发", 409);
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        String deploymentId = "dp-" + newHexId();
        // deploy_mode must be persisted into params.env: when _execute_task claims the task it re-merges
        // defaults_snapshot + params.env to render .env.custom; storing only the top-level field would make the
        // actual run fall back to the mode in the defaults (regression found in E2E).
        Map<String, Object> params = dumpBody(body);
        // Keys imported from text must be folded into the persisted params.env: _execute_task re-merges
        // defaults_snapshot + params.env when claiming, storing only the explicit env would lose imported values
        // (same class of issue as the deploy_mode persistence); the raw text is not stored (one less sensitive
        // plaintext copy).
        params.remove("env_custom_text");
        Map<String, Object> persistedEnv = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : parsedText.entrySet()) {
            if (!EnvBuilder.FORCED_KEY_NAMES.contains(entry.getKey())) {
                persistedEnv.put(entry.getKey(), entry.getValue());
            }
        }
        persistedEnv.putAll(bodyEnv);
        persistedEnv.put("AGENT_RUNTIME_DEPLOY_MODE", deployMode);
        params.put("env", persistedEnv);
        String actionValue = body.action() == null || body.action().isEmpty() ? "up" : body.action();
        params.put("action", actionValue);
        // The cluster id is only used for the auto-registration after success and is never passed to deploy.sh.
        // When empty the registration generates a UUID.
        params.remove("cluster_id");
        String requestedId = Service.strip(body.clusterId());
        if (!requestedId.isEmpty() && !"down".equals(actionValue)) {
            try {
                requestedId = InstanceServiceModule.normalizeRequestedClusterId(requestedId);
            } catch (IllegalArgumentException exc) {
                throw new DeploymentError(exc.getMessage(), 400, exc);
            }
            params.put("cluster_id", requestedId);
        }
        String clusterName = Service.strip(body.clusterName());
        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("deployment_id", deploymentId);
        rowData.put("namespace", namespace);
        rowData.put("cluster_name", clusterName.isEmpty() ? namespace : clusterName);
        rowData.put("deploy_mode", deployMode);
        rowData.put("status", "pending");
        rowData.put("phase", "pending");
        rowData.put("params", params);
        rowData.put("defaults_snapshot", defaults);
        rowData.put("tool_version", toolkit.readToolVersion());
        rowData.put("created_by", actor == null || actor.isEmpty() ? "system" : actor);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        handler.create(TASK_TABLE, rowData);
        LOG.info("deployment_created deployment_id={} namespace={} deploy_mode={} actor={}",
                deploymentId, namespace, deployMode, actor);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deployment_id", deploymentId);
        result.put("status", "pending");
        return result;
    }

    /**
     * Lists tasks (newest first) with optional filters, fuzzy search and paging.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTasks(DeploymentListQuery query) {
        // Boxed reads accept both int and Integer record components; Python uses `x or default`
        Integer rawPage = query.page();
        Integer rawPageSize = query.pageSize();
        int page = Math.max(rawPage == null || rawPage == 0 ? 1 : rawPage, 1);
        int pageSize = Math.min(Math.max(rawPageSize == null || rawPageSize == 0 ? 20 : rawPageSize, 1),
                MAX_PAGE_SIZE);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.status() != null && !query.status().isEmpty()) {
            filters.put("status", query.status());
        }
        if (query.namespace() != null && !query.namespace().isEmpty()) {
            filters.put("namespace", query.namespace());
        }
        List<Map<String, Object>> rows = new ArrayList<>(handler.listRecords(TASK_TABLE,
                filters.isEmpty() ? null : filters, SCAN_LIMIT, 0, List.of(Map.entry("created_at", true))));
        String search = Service.strip(query.search()).toLowerCase(Locale.ROOT);
        if (!search.isEmpty()) {
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (containsLower(row, "deployment_id", search) || containsLower(row, "namespace", search)
                        || containsLower(row, "cluster_name", search) || containsLower(row, "status", search)) {
                    matched.add(row);
                }
            }
            rows = matched;
        }
        int total = rows.size();
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = offset; i < Math.min(offset + pageSize, total); i++) {
            items.add(Service.summaryOf(Service.rowToDict(rows.get(i))));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    /**
     * Reads one task (API view; the defaults snapshot is never exposed).
     *
     * @param deploymentId task id
     * @return task view or empty when missing
     */
    public Optional<Map<String, Object>> getTask(String deploymentId) {
        return handler.get(TASK_TABLE, Map.of("deployment_id", deploymentId)).map(Service::rowToDict);
    }

    /**
     * Incrementally reads task logs after the {@code after_seq} cursor.
     *
     * @param deploymentId task id
     * @param afterSeq cursor (exclusive)
     * @param limit maximum lines, clamped to 1..2000
     * @return {@code {items, last_seq, truncated}} or empty when the task does not exist
     */
    public Optional<Map<String, Object>> listLogs(String deploymentId, int afterSeq, int limit) {
        Optional<Map<String, Object>> row = handler.get(TASK_TABLE, Map.of("deployment_id", deploymentId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        int effectiveLimit = Math.min(Math.max(limit, 1), MAX_LOG_LIMIT);
        List<Map<String, Object>> logs = handler.listRecords(LOG_TABLE, Map.of("deployment_id", deploymentId),
                SCAN_LIMIT, 0, List.of(Map.entry("seq", false)));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> log : logs) {
            if (items.size() >= effectiveLimit) {
                break;
            }
            Object seq = log.getOrDefault("seq", 0);
            if (Service.toLong(seq) <= afterSeq) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("seq", seq);
            item.put("content", log.getOrDefault("content", ""));
            item.put("created_at", Service.isoDatetime(log.get("created_at")));
            items.add(item);
        }
        Object lastSeq = items.isEmpty() ? (Object) afterSeq : items.get(items.size() - 1).get("seq");
        Map<String, Object> progress = Service.asMap(row.get().get("progress"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("last_seq", lastSeq);
        result.put("truncated", Service.truthy(progress.getOrDefault("log_truncated", false)));
        return Optional.of(result);
    }

    /**
     * Requests cancellation: a pending task is cancelled directly, a running one gets the cancel flag (the
     * runner sends SIGTERM to the process group).
     *
     * @param deploymentId task id
     * @return {@code {deployment_id, status}} with status {@code cancelled} or {@code cancelling}
     * @throws DeploymentError 404 when missing, 409 when already terminal
     */
    public Map<String, Object> requestCancel(String deploymentId) {
        Optional<Map<String, Object>> row = handler.get(TASK_TABLE, Map.of("deployment_id", deploymentId));
        if (row.isEmpty()) {
            throw new DeploymentError("任务不存在", 404);
        }
        String status = Service.pyStr(row.get().getOrDefault("status", ""));
        if ("pending".equals(status)) {
            Map<String, Object> filter = new LinkedHashMap<>();
            filter.put("deployment_id", deploymentId);
            filter.put("status", "pending");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "cancelled");
            data.put("finished_at", OffsetDateTime.now(clock));
            data.put("updated_at", OffsetDateTime.now(clock));
            Optional<Map<String, Object>> updated = handler.update(TASK_TABLE, filter, data);
            if (updated.isEmpty()) {
                // Claimed concurrently: treat it as running
                status = "running";
            } else {
                return statusResult(deploymentId, "cancelled");
            }
        }
        if ("running".equals(status)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("cancel_requested", true);
            data.put("updated_at", OffsetDateTime.now(clock));
            handler.update(TASK_TABLE, Map.of("deployment_id", deploymentId), data);
            return statusResult(deploymentId, "cancelling");
        }
        throw new DeploymentError("任务已处于终态（" + status + "），无法取消", 409);
    }

    // ---------- Default deployment parameters ----------

    /**
     * Reads the default deployment parameters, seeding them on first use.
     *
     * <p>First seeding: {@code .env.custom} (versioned deployment configuration including this version's image
     * tags) is the only source of truth. Mixing global_vars tool defaults / .env.example placeholders with the
     * versioned list would yield defaults that look complete but have inconsistent versions, so better nothing
     * than wrong: keys missing from .env.custom are not seeded and the operator completes them explicitly through
     * the defaults API (deploy.sh derives its own defaults for unset keys at run time). Empty values are not
     * stored: writing {@code KEY=""} would override the deploy tool's built-in default (such as the root
     * password).
     *
     * @return defaults (plaintext; callers mask them for API output)
     */
    public Map<String, String> getDefaults() {
        Optional<Map<String, Object>> row = handler.get(DEFAULTS_TABLE, Map.of("id", DEFAULTS_ROW_ID));
        if (row.isPresent()) {
            Object stored = row.get().get("env_json");
            if (stored instanceof Map) {
                return Service.toStringMap((Map<?, ?>) stored);
            }
        }
        Map<String, String> seeded = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : toolkit.parseEnvCustom().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (!EnvBuilder.ALLOWED_ENV_KEYS.contains(key) || value == null || value.strip().isEmpty()) {
                continue;
            }
            try {
                seeded.put(key, EnvBuilder.validateEnvValue(key, value));
            } catch (IllegalArgumentException exc) {
                LOG.debug("deployment_seed_skip_invalid key={}", key);
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", DEFAULTS_ROW_ID);
        data.put("env_json", seeded);
        data.put("updated_at", OffsetDateTime.now(clock));
        data.put("updated_by", "system-seed");
        try {
            handler.create(DEFAULTS_TABLE, data);
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception: pass`: concurrent seeding hit the unique key, the first writer wins
            LOG.debug("deployment_defaults_seed_conflict error={}", exc.getMessage());
        }
        return seeded;
    }

    /**
     * Updates the default deployment parameters (allow-listed keys; masked values echoed back are ignored).
     *
     * @param patch keys to update
     * @param actor acting user id
     * @return the stored defaults after the update (plaintext)
     * @throws IllegalArgumentException for unsupported keys or invalid values
     */
    public Map<String, String> updateDefaults(Map<String, String> patch, String actor) {
        Map<String, String> current = getDefaults();
        // Masked values echoed back by the frontend do not overwrite
        Map<String, String> incoming = new LinkedHashMap<>();
        if (patch != null) {
            for (Map.Entry<String, String> entry : patch.entrySet()) {
                String value = entry.getValue();
                if (value != null && !MASK.equals(value)) {
                    incoming.put(Service.pyStr(entry.getKey()).strip().toUpperCase(Locale.ROOT), value);
                }
            }
        }
        Map<String, String> validated = envBuilder.mergeEnv(new LinkedHashMap<>(), incoming);
        Map<String, String> merged = new LinkedHashMap<>(current);
        merged.putAll(validated);
        // Forced keys are pinned by the server on every deployment and must never be stored (historical bug: the
        // return value of merge_env contains FORCED_ENV and used to be written by this API, so later task
        // creation failed with "unsupported configuration key")
        for (String forcedKey : EnvBuilder.FORCED_KEY_NAMES) {
            merged.remove(forcedKey);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("env_json", merged);
        data.put("updated_at", OffsetDateTime.now(clock));
        data.put("updated_by", actor);
        handler.update(DEFAULTS_TABLE, Map.of("id", DEFAULTS_ROW_ID), data);
        return merged;
    }

    /**
     * {@code body.model_dump(exclude_none=True)} with the pydantic defaults applied.
     *
     * @param body create request
     * @return snake_case field map without null values
     */
    private static Map<String, Object> dumpBody(DeploymentCreateBody body) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("action", body.action() == null ? "up" : body.action());
        putIfNotNull(params, "namespace", body.namespace());
        putIfNotNull(params, "cluster_name", body.clusterName());
        putIfNotNull(params, "cluster_id", body.clusterId());
        params.put("deploy_mode", body.deployMode() == null ? "full" : body.deployMode());
        params.put("env", body.env() == null ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(body.env()));
        putIfNotNull(params, "env_custom_text", body.envCustomText());
        putIfNotNull(params, "wait_timeout_secs", body.waitTimeoutSecs());
        return params;
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static boolean containsLower(Map<String, Object> row, String key, String search) {
        return Service.pyStr(row.getOrDefault(key, "")).toLowerCase(Locale.ROOT).contains(search);
    }

    private static Map<String, Object> statusResult(String deploymentId, String status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deployment_id", deploymentId);
        result.put("status", status);
        return result;
    }

    /**
     * {@code uuid.uuid4().hex[:20]}.
     *
     * @return 20 lowercase hex characters
     */
    private static String newHexId() {
        UUID uuid = UUID.randomUUID();
        String hex = HexFormat.of().toHexDigits(uuid.getMostSignificantBits())
                + HexFormat.of().toHexDigits(uuid.getLeastSignificantBits());
        return hex.substring(0, DEPLOYMENT_ID_HEX_LEN);
    }
}
