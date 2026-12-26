/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.approval;

import static com.openjiuwen.manager.server.core.approval.Service.CAP;
import static com.openjiuwen.manager.server.core.approval.Service.FALLBACK_LIMIT_BYTES;
import static com.openjiuwen.manager.server.core.approval.Service.FALLBACK_POLICY_ID;
import static com.openjiuwen.manager.server.core.approval.Service.SKILL_UPLOAD;
import static com.openjiuwen.manager.server.core.approval.Service.SUBMIT_TRANSACTION_ATTEMPTS;
import static com.openjiuwen.manager.server.core.approval.Service.VALID_ACTIONS;
import static com.openjiuwen.manager.server.core.approval.Service.VALID_STATUSES;
import static com.openjiuwen.manager.server.core.approval.Service.WORKSPACE_QUOTA_EXPAND;
import static com.openjiuwen.manager.server.core.approval.Service.g;
import static com.openjiuwen.manager.server.core.approval.Service.intOrZero;
import static com.openjiuwen.manager.server.core.approval.Service.isoDatetime;
import static com.openjiuwen.manager.server.core.approval.Service.jsonDict;
import static com.openjiuwen.manager.server.core.approval.Service.jsonValue;
import static com.openjiuwen.manager.server.core.approval.Service.pyStr;
import static com.openjiuwen.manager.server.core.approval.Service.strOrEmpty;
import static com.openjiuwen.manager.server.core.approval.Service.truthy;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicyService;
import com.openjiuwen.manager.server.infrastructure.HttpxUrl;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.ApprovalModels;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/approval/service.py {@code ApprovalService}.
 *
 * <p>Workspace quota expansion requests, the approval state machine and policy enforcement after approval; also the
 * skill upload approval orders. Python {@code ValueError} maps to {@link IllegalArgumentException} (HTTP 400 in the
 * routers) and {@code PermissionError} to {@link SecurityException} (HTTP 403).
 *
 * @since 2026-12-18
 */
@Component
public class ApprovalService {
    private static final Logger LOG = LoggerFactory.getLogger(ApprovalService.class);

    private static final String ORDER_TABLE = ApprovalModels.APPROVAL_ORDER_TABLE_DEF.tableName();
    private static final String RECORD_TABLE = ApprovalModels.APPROVAL_RECORD_TABLE_DEF.tableName();
    private static final String POLICY_TABLE = QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF.tableName();
    private static final String DIALECT_SQLITE = "sqlite";
    private static final String DIALECT_POSTGRESQL = "postgresql";
    private static final String APPROVAL_ACT = "approval:act";
    private static final String PENDING = "pending";
    private static final String APPROVED = "approved";
    private static final String REJECTED = "rejected";
    private static final String CANCELLED = "cancelled";
    private static final String EXPIRED = "expired";
    private static final String STATUS = "status";
    private static final String ORDER_NUM = "order_num";
    private static final String UPDATED_AT = "updated_at";
    private static final String UPDATED_BY = "updated_by";
    private static final String RESULT_DATA = "result_data";
    private static final String EXPIRES_AT = "expires_at";
    private static final String SYSTEM_OPERATOR = "system";
    private static final String PUBLIC_KEY_SUFFIX = "/v1/auth/public_key";
    private static final String GATEWAY_POLICY_PATH = "/api/v1/workspace-quota/policies";
    private static final Duration IDENTITY_TIMEOUT = Duration.ofSeconds(5);
    private static final long RETRY_BASE_DELAY_MS = 20L;

    private final DbHandler handler;
    private final ObjectProvider<AuthzService> authzService;
    private final ObjectProvider<WorkspaceQuotaPolicyService> quotaPolicyService;
    private final Client configPushClient;
    private final Environment env;
    private final Clock clock;

    /**
     * Creates the service. The authz and quota services are resolved lazily (Python imports them inside the
     * methods to avoid import cycles).
     *
     * @param handler database handler
     * @param authzService authorization service provider
     * @param quotaPolicyService workspace quota policy service provider
     * @param configPushClient Manager to Gateway config push client ({@code gateway_request})
     * @param env Spring environment (IDENTITY_PUBLIC_KEY_URL / MANAGER_WEB_IDP_TARGET)
     * @param clock clock provider; {@link Clock#systemUTC()} when no clock bean exists
     */
    public ApprovalService(DbHandler handler, ObjectProvider<AuthzService> authzService,
            ObjectProvider<WorkspaceQuotaPolicyService> quotaPolicyService, Client configPushClient,
            Environment env, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.authzService = authzService;
        this.quotaPolicyService = quotaPolicyService;
        this.configPushClient = configPushClient;
        this.env = env;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    private OffsetDateTime utcNow() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
    }

    private static String newHexId() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    private static String strip(String value) {
        return value == null ? "" : value.strip();
    }

    // ------------------------------------------------------------------ workspace quota expansion

    /**
     * Submits a workspace expansion request. The quota snapshot should be resolved on the server; a limit or
     * policy forged by the browser must not be trusted.
     *
     * @param applicantId applicant
     * @param groupId group
     * @param botId bot
     * @param clusterId cluster
     * @param workspaceKey workspace key
     * @param currentLimitBytes current limit
     * @param requestedLimitBytes requested limit
     * @param usedBytes used bytes
     * @param sourcePolicyId currently effective policy
     * @param reason reason
     * @param approverId designated approver
     * @return {@code {"order_num", "status"}}
     * @throws IllegalArgumentException for invalid input (Python ValueError)
     * @throws PendingWorkspaceExpandExistsError when a pending expansion already exists in the cluster
     */
    public Map<String, Object> submitWorkspaceQuotaExpand(String applicantId, String groupId, String botId,
            String clusterId, String workspaceKey, long currentLimitBytes, long requestedLimitBytes, long usedBytes,
            String sourcePolicyId, String reason, String approverId) {
        String applicant = strip(applicantId);
        String group = strip(groupId);
        String bot = strip(botId);
        String cluster = strip(clusterId);
        String workspace = strip(workspaceKey);
        String sourcePolicy = strip(sourcePolicyId);
        String why = strip(reason);
        String approver = strip(approverId);
        if (applicant.isEmpty() || bot.isEmpty() || cluster.isEmpty() || workspace.isEmpty()
                || sourcePolicy.isEmpty() || why.isEmpty() || approver.isEmpty()) {
            throw new IllegalArgumentException(
                    "applicant, bot, cluster, workspace, source policy, reason and approver are required");
        }
        if (currentLimitBytes < 0) {
            throw new IllegalArgumentException("unlimited quota does not need expansion");
        }
        if (requestedLimitBytes <= currentLimitBytes) {
            throw new IllegalArgumentException("requested_limit_bytes must be greater than current_limit_bytes");
        }
        if (usedBytes < 0) {
            throw new IllegalArgumentException("used_bytes must be greater than or equal to 0");
        }
        if (approver.equals(applicant)) {
            throw new IllegalArgumentException("applicant cannot designate self as approver");
        }
        ensureValidApprover(approver);

        double usagePercent = currentLimitBytes > 0
                ? (double) usedBytes / (double) currentLimitBytes * 100 : 100.0;
        Map<String, Object> applyData = new LinkedHashMap<>();
        applyData.put("workspace_key", workspace);
        applyData.put("current_limit_bytes", currentLimitBytes);
        applyData.put("requested_limit_bytes", requestedLimitBytes);
        applyData.put("used_bytes", usedBytes);
        applyData.put("usage_percent", usagePercent);
        applyData.put("source_policy_id", sourcePolicy);
        ExpandSubmission submission = new ExpandSubmission(applicant, group, bot, cluster, why, applyData, approver);
        return submitTransactionally(tx -> submitWorkspaceQuotaExpandInTransaction(tx, submission));
    }

    /**
     * User-console submission: the server resolves the effective quota and workspace_key; used_bytes defaults to
     * 0.
     *
     * @param applicantId applicant
     * @param groupId group
     * @param botId bot
     * @param clusterId cluster
     * @param requestedLimitBytes requested limit
     * @param reason reason
     * @param usedBytes used bytes or null
     * @param approverId designated approver
     * @return {@code {"order_num", "status"}}
     */
    public Map<String, Object> submitFromUserConsole(String applicantId, String groupId, String botId,
            String clusterId, long requestedLimitBytes, String reason, Long usedBytes, String approverId) {
        Optional<Map<String, Object>> effective = quotaPolicyService.getObject()
                .effective(clusterId, applicantId, groupId, botId);
        long currentLimitBytes;
        String sourcePolicyId;
        if (effective.isEmpty()) {
            currentLimitBytes = FALLBACK_LIMIT_BYTES;
            sourcePolicyId = FALLBACK_POLICY_ID;
        } else {
            currentLimitBytes = intOrZero(effective.get().get("limit_bytes"));
            sourcePolicyId = strOrEmpty(effective.get().get("source_policy_id")).strip();
            if (sourcePolicyId.isEmpty()) {
                sourcePolicyId = FALLBACK_POLICY_ID;
            }
        }
        return submitWorkspaceQuotaExpand(applicantId, groupId, botId, clusterId,
                Service.hashedWorkspaceKey(groupId, botId, applicantId), currentLimitBytes, requestedLimitBytes,
                usedBytes == null ? 0L : usedBytes, sourcePolicyId, reason, approverId);
    }

    private Map<String, Object> submitWorkspaceQuotaExpandInTransaction(Tx tx, ExpandSubmission s) {
        List<Object> args = new ArrayList<>();
        String where = tx.eq("applicant_id", s.applicantId(), args) + " AND " + tx.eq("cluster_id", s.clusterId(), args)
                + " AND " + tx.eq("business_type", WORKSPACE_QUOTA_EXPAND, args)
                + " AND " + tx.in(STATUS, List.of(PENDING, REJECTED, CANCELLED), args);
        List<Map<String, Object>> unfinished = tx.selectOrders(where, args, " ORDER BY " + tx.q("id"));
        for (Map<String, Object> row : unfinished) {
            if (PENDING.equals(row.get(STATUS))) {
                // Only one unfinished expansion per cluster at a time; a resubmission must fail explicitly so the
                // frontend does not think a new one was created. The existing order number is returned so a timeout
                // retry / double click can locate the original order instead of seeing a generic 400.
                throw new PendingWorkspaceExpandExistsError(pyStr(row.get(ORDER_NUM)));
            }
        }

        OffsetDateTime now = utcNow();
        // Correction after rejection or withdrawal: the same order goes back to pending (prefer rejected,
        // otherwise the latest cancelled).
        Map<String, Object> reusable = null;
        for (Map<String, Object> row : unfinished) {
            if (REJECTED.equals(row.get(STATUS))) {
                reusable = row;
                break;
            }
        }
        if (reusable == null) {
            for (ListIterator<Map<String, Object>> it = unfinished.listIterator(unfinished.size());
                    it.hasPrevious();) {
                Map<String, Object> row = it.previous();
                if (CANCELLED.equals(row.get(STATUS))) {
                    reusable = row;
                    break;
                }
            }
        }
        if (reusable != null) {
            String orderNum = pyStr(reusable.get(ORDER_NUM));
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("approver_id", s.approverId());
            values.put(STATUS, PENDING);
            values.put("finished_at", null);
            values.put("reason", s.reason());
            values.put("apply_data", s.applyData());
            values.put(RESULT_DATA, null);
            values.put(UPDATED_AT, now);
            values.put(UPDATED_BY, s.applicantId());
            List<Object> whereArgs = new ArrayList<>();
            tx.updateOrders(values, tx.eq(ORDER_NUM, orderNum, whereArgs), whereArgs);
            return orderStatus(orderNum, PENDING);
        }

        String orderNum = "apr_" + newHexId();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("cluster_id", s.clusterId());
        values.put(ORDER_NUM, orderNum);
        values.put("title", "Workspace expansion");
        values.put("applicant_id", s.applicantId());
        values.put("approver_id", s.approverId());
        values.put("group_id", s.groupId());
        values.put("bot_id", s.botId());
        values.put(STATUS, PENDING);
        values.put("finished_at", null);
        values.put("business_type", WORKSPACE_QUOTA_EXPAND);
        values.put("reason", s.reason());
        values.put("apply_data", s.applyData());
        values.put(RESULT_DATA, null);
        values.put("data", null);
        values.put("created_at", now);
        values.put("created_by", s.applicantId());
        values.put(UPDATED_AT, now);
        values.put(UPDATED_BY, s.applicantId());
        tx.insertOrder(values);
        return orderStatus(orderNum, PENDING);
    }

    private static Map<String, Object> orderStatus(String orderNum, String status) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ORDER_NUM, orderNum);
        out.put(STATUS, status);
        return out;
    }

    // ------------------------------------------------------------------ skill upload

    /**
     * Pre-check after staging an upload: when an in-progress order exists for the same skill name or package,
     * returns it. Only a hint; the real duplicate check runs inside the order-creating transaction.
     *
     * @param applicantId applicant
     * @param clusterId cluster
     * @param skillName skill name
     * @param digest package directory tree digest
     * @return {@code {"order_num", "status", "reused": true, "approver_id"}} or empty
     */
    public Optional<Map<String, Object>> findActiveSkillUpload(String applicantId, String clusterId,
            String skillName, String digest) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("applicant_id", applicantId);
        filters.put("cluster_id", clusterId);
        filters.put("business_type", SKILL_UPLOAD);
        filters.put(STATUS, List.of(PENDING, APPROVED));
        // Approval orders are kept forever and installed history keeps piling up; take the newest batch by
        // primary key descending so in-progress orders are not pushed out of the limit window (the real
        // duplicate check still runs in the order-creating transaction).
        List<Map<String, Object>> rows = handler.listRecords(ORDER_TABLE, filters, 100, 0,
                List.of(Map.entry("id", Boolean.TRUE)));
        Instant now = clock.instant();
        for (Map<String, Object> row : rows) {
            if (!Service.skillUploadOrderActive(row, now)) {
                continue;
            }
            if (!Service.skillUploadOrderMatches(row, skillName, digest)) {
                continue;
            }
            return Optional.of(reusedOut(pyStr(g(row, ORDER_NUM)), pyStr(g(row, STATUS)), g(row, "approver_id")));
        }
        return Optional.empty();
    }

    private static Map<String, Object> reusedOut(String orderNum, String status, Object approverId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ORDER_NUM, orderNum);
        out.put(STATUS, status);
        out.put("reused", Boolean.TRUE);
        out.put("approver_id", approverId);
        return out;
    }

    /**
     * Creates a per-package upload approval order: the order number is derived from upload_id, so the call is
     * naturally idempotent.
     *
     * @param applicantId applicant
     * @param groupId group (may be null)
     * @param botId bot
     * @param clusterId cluster
     * @param reason reason
     * @param approverId designated approver
     * @param applyData apply data (skill_name, digest, ...)
     * @param orderNum order number
     * @param expiresAt expiry
     * @return {@code {"order_num", "status", "reused", "approver_id"}}
     * @throws SecurityException when the order number belongs to another user (Python PermissionError)
     * @throws ApprovalOrderExpiredError when the existing order has expired
     */
    public Map<String, Object> submitSkillUpload(String applicantId, String groupId, String botId,
            String clusterId, String reason, String approverId, Map<String, Object> applyData, String orderNum,
            OffsetDateTime expiresAt) {
        String applicant = strip(applicantId);
        String group = strip(groupId);
        String bot = strip(botId);
        String cluster = strip(clusterId);
        String why = strip(reason);
        String approver = strip(approverId);
        String order = strip(orderNum);
        if (applicant.isEmpty() || bot.isEmpty() || cluster.isEmpty() || why.isEmpty() || approver.isEmpty()
                || order.isEmpty()) {
            throw new IllegalArgumentException("applicant, bot, cluster, reason, approver and order are required");
        }
        if (approver.equals(applicant)) {
            throw new IllegalArgumentException("applicant cannot designate self as approver");
        }
        ensureValidApprover(approver);
        SkillSubmission submission = new SkillSubmission(applicant, group, bot, cluster, why, approver,
                applyData == null ? Map.of() : applyData, order, expiresAt);
        return submitTransactionally(tx -> submitSkillUploadInTransaction(tx, submission));
    }

    private Map<String, Object> submitSkillUploadInTransaction(Tx tx, SkillSubmission s) {
        List<Object> args = new ArrayList<>();
        List<Map<String, Object>> existingRows = tx.selectOrders(tx.eq(ORDER_NUM, s.orderNum(), args), args, "");
        if (!existingRows.isEmpty()) {
            Map<String, Object> existing = existingRows.get(0);
            if (!pyStr(existing.get("applicant_id")).equals(s.applicantId())) {
                throw new SecurityException("approval request belongs to another user");
            }
            if (Service.skillUploadOrderExpired(existing, clock.instant())) {
                throw new ApprovalOrderExpiredError("approval request has expired; please upload again");
            }
            return reusedOut(s.orderNum(), pyStr(existing.get(STATUS)), existing.get("approver_id"));
        }

        String skillName = strOrEmpty(s.applyData().get("skill_name"));
        String digest = strOrEmpty(s.applyData().get("digest"));
        List<Object> activeArgs = new ArrayList<>();
        String where = tx.eq("applicant_id", s.applicantId(), activeArgs)
                + " AND " + tx.eq("cluster_id", s.clusterId(), activeArgs)
                + " AND " + tx.eq("business_type", SKILL_UPLOAD, activeArgs)
                + " AND " + tx.in(STATUS, List.of(PENDING, APPROVED), activeArgs);
        List<Map<String, Object>> activeRows = tx.selectOrders(where, activeArgs, "");
        Instant instant = clock.instant();
        for (Map<String, Object> row : activeRows) {
            if (!Service.skillUploadOrderActive(row, instant)) {
                continue;
            }
            if (!Service.skillUploadOrderMatches(row, skillName, digest)) {
                continue;
            }
            return reusedOut(pyStr(row.get(ORDER_NUM)), pyStr(row.get(STATUS)), row.get("approver_id"));
        }

        OffsetDateTime now = utcNow();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("cluster_id", s.clusterId());
        values.put(ORDER_NUM, s.orderNum());
        values.put("title", "Upload skill " + skillName);
        values.put("applicant_id", s.applicantId());
        values.put("approver_id", s.approverId());
        values.put("group_id", s.groupId());
        values.put("bot_id", s.botId());
        values.put(STATUS, PENDING);
        values.put("finished_at", null);
        values.put("business_type", SKILL_UPLOAD);
        values.put("reason", s.reason());
        values.put("apply_data", s.applyData());
        values.put(RESULT_DATA, null);
        values.put("data", null);
        values.put(EXPIRES_AT, s.expiresAt());
        values.put("created_at", now);
        values.put("created_by", s.applicantId());
        values.put(UPDATED_AT, now);
        values.put(UPDATED_BY, s.applicantId());
        tx.insertOrder(values);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ORDER_NUM, s.orderNum());
        out.put(STATUS, PENDING);
        out.put("reused", Boolean.FALSE);
        out.put("approver_id", s.approverId());
        return out;
    }

    // ------------------------------------------------------------------ serialised submission transactions

    /**
     * Serialises the check-then-write of a submission. SQLite's default deferred transaction lets two requests
     * both read "no record"; {@code BEGIN IMMEDIATE} takes the database write lock before reading so check and
     * write are atomic. Other databases use a SERIALIZABLE transaction with {@code SELECT ... FOR UPDATE}.
     * Retryable conflicts (serialization failure, deadlock, lock timeout, "database is locked") are retried with
     * exponential backoff.
     */
    private <T> T submitTransactionally(Function<Tx, T> work) {
        if (!(handler instanceof SQLAlchemyHandler)) {
            // Python raises TypeError (HTTP 500), not ValueError.
            throw new IllegalStateException("approval submission requires a SQLAlchemy database handler");
        }
        SQLAlchemyHandler sql = (SQLAlchemyHandler) handler;
        DataSource engine;
        try {
            engine = sql.getEngine();
        } catch (IllegalStateException e) {
            throw new IllegalStateException("database must be connected before submitting approval", e);
        }
        TableDefinition table = sql.getTable(ORDER_TABLE);
        boolean sqlite = DIALECT_SQLITE.equals(sql.getDialectName());

        for (int attempt = 0; attempt < SUBMIT_TRANSACTION_ATTEMPTS; attempt++) {
            try {
                return runSerialized(sql, engine, table, sqlite, work);
            } catch (SQLException | DataAccessException e) {
                Optional<SQLException> original = findSqlException(e);
                if (attempt + 1 >= SUBMIT_TRANSACTION_ATTEMPTS || original.isEmpty()
                        || !Service.isRetryableTransactionError(original.get())) {
                    if (e instanceof DataAccessException) {
                        throw (DataAccessException) e;
                    }
                    throw new UncategorizedSQLException("approval submission", null, (SQLException) e);
                }
                sleepBackoff(attempt, e);
            }
        }
        throw new IllegalStateException("approval submission transaction retries exhausted");
    }

    private static void sleepBackoff(int attempt, Exception cause) {
        try {
            Thread.sleep(RETRY_BASE_DELAY_MS << attempt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            IllegalStateException failure = new IllegalStateException(
                    "approval submission interrupted while retrying", interrupted);
            failure.addSuppressed(cause);
            throw failure;
        }
    }

    private static Optional<SQLException> findSqlException(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Throwable current = error;
        while (current != null && seen.add(current)) {
            if (current instanceof SQLException) {
                return Optional.of((SQLException) current);
            }
            current = current.getCause();
        }
        return Optional.empty();
    }

    private <T> T runSerialized(SQLAlchemyHandler sql, DataSource engine, TableDefinition table, boolean sqlite,
            Function<Tx, T> work) throws SQLException {
        try (Connection con = engine.getConnection()) {
            Tx tx = new Tx(sql, table, new JdbcTemplate(new SingleConnectionDataSource(con, true)), !sqlite);
            if (sqlite) {
                return runSqliteImmediate(con, tx, work);
            }
            boolean autoCommit = con.getAutoCommit();
            int isolation = con.getTransactionIsolation();
            con.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            con.setAutoCommit(false);
            try {
                T result = work.apply(tx);
                con.commit();
                return result;
            } catch (SQLException | RuntimeException | Error e) {
                rollbackQuietly(con, e);
                throw e;
            } finally {
                restoreConnection(con, autoCommit, isolation);
            }
        }
    }

    private static <T> T runSqliteImmediate(Connection con, Tx tx, Function<Tx, T> work) throws SQLException {
        if (!con.getAutoCommit()) {
            con.setAutoCommit(true);
        }
        execute(con, "BEGIN IMMEDIATE");
        T result;
        try {
            result = work.apply(tx);
            execute(con, "COMMIT");
        } catch (SQLException | RuntimeException | Error e) {
            try {
                execute(con, "ROLLBACK");
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;
        }
        return result;
    }

    private static void execute(Connection con, String statement) throws SQLException {
        try (Statement st = con.createStatement()) {
            st.execute(statement);
        }
    }

    private static void rollbackQuietly(Connection con, Throwable primary) {
        try {
            con.rollback();
        } catch (SQLException rollbackError) {
            primary.addSuppressed(rollbackError);
        }
    }

    private static void restoreConnection(Connection con, boolean autoCommit, int isolation) {
        try {
            con.setAutoCommit(autoCommit);
            con.setTransactionIsolation(isolation);
        } catch (SQLException e) {
            LOG.warn("failed to restore connection state after approval submission: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ listing

    /**
     * Lists approval orders for the management console.
     *
     * @param operatorId current user
     * @param businessType business type filter or null
     * @param view null, {@code todo} or {@code mine}
     * @param status status filter or null
     * @param groupId group filter or null
     * @param search search text or null
     * @return orders, newest first
     */
    public List<Map<String, Object>> listOrders(String operatorId, String businessType, String view, String status,
            String groupId, String search) {
        if (view != null && !"todo".equals(view) && !"mine".equals(view)) {
            throw new IllegalArgumentException("view must be todo or mine");
        }
        if (status != null && !VALID_STATUSES.contains(status)) {
            throw new IllegalArgumentException("invalid approval status: " + status);
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        if (truthy(businessType)) {
            filters.put("business_type", businessType);
        }
        if (truthy(status)) {
            filters.put(STATUS, status);
        }
        if (groupId != null) {
            filters.put("group_id", groupId);
        }
        if ("mine".equals(view)) {
            filters.put("applicant_id", operatorId);
        }
        List<Map<String, Object>> rows = handler.listRecords(ORDER_TABLE, filters, CAP, 0);
        if ("todo".equals(view)) {
            // Management side: every order whose approver is the current user (status may narrow further;
            // the user's own requests are excluded).
            List<Map<String, Object>> todoRows = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (Service.isTodoForOperator(row, operatorId)) {
                    todoRows.add(row);
                }
            }
            rows = todoRows;
        }
        rows = Service.filterOrdersBySearch(rows, search);
        rows = new ArrayList<>(refreshSkillUploadExpiry(rows));
        sortByCreatedAtDesc(rows);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            out.add(Service.orderOut(row, false));
        }
        return out;
    }

    /**
     * {@link #listOrders(String, String, String, String, String, String)} without a search text.
     *
     * @param operatorId current user
     * @param businessType business type filter or null
     * @param view null, {@code todo} or {@code mine}
     * @param status status filter or null
     * @param groupId group filter or null
     * @return orders, newest first
     */
    public List<Map<String, Object>> listOrders(String operatorId, String businessType, String view, String status,
            String groupId) {
        return listOrders(operatorId, businessType, view, status, groupId, null);
    }

    private static void sortByCreatedAtDesc(List<Map<String, Object>> rows) {
        rows.sort((left, right) -> Service.valueOrder().compare(g(right, "created_at"), g(left, "created_at")));
    }

    /**
     * Applicant-side "my requests" list (with current_approvers); filterable by business type, status and
     * keyword. {@code search} is a case-insensitive substring match on order number, title and reason.
     *
     * @param applicantId applicant
     * @param businessType business type or null
     * @param status status or null
     * @param search search text or null
     * @return requests, newest first
     */
    public List<Map<String, Object>> listMine(String applicantId, String businessType, String status,
            String search) {
        String applicant = strip(applicantId);
        if (applicant.isEmpty()) {
            throw new IllegalArgumentException("applicant_id is required");
        }
        if (status != null && !VALID_STATUSES.contains(status)) {
            throw new IllegalArgumentException("invalid approval status: " + status);
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("applicant_id", applicant);
        if (businessType != null && !businessType.strip().isEmpty()) {
            filters.put("business_type", businessType.strip());
        }
        if (truthy(status)) {
            filters.put(STATUS, status);
        }
        List<Map<String, Object>> rows = handler.listRecords(ORDER_TABLE, filters, CAP, 0);
        rows = Service.filterOrdersBySearch(rows, search);
        rows = new ArrayList<>(refreshSkillUploadExpiry(rows));
        sortByCreatedAtDesc(rows);
        List<Map<String, String>> pool = currentApprovers(applicant);
        Map<String, Map<String, String>> poolById = new LinkedHashMap<>();
        for (Map<String, String> item : pool) {
            poolById.put(item.get("user_id"), item);
        }
        List<String> rejectedOrders = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (REJECTED.equals(strOrEmpty(g(row, STATUS)))) {
                rejectedOrders.add(strOrEmpty(g(row, ORDER_NUM)));
            }
        }
        Map<String, String> rejectComments = latestRejectComments(rejectedOrders);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String rowStatus = strOrEmpty(g(row, STATUS));
            String orderNum = strOrEmpty(g(row, ORDER_NUM));
            String designated = strOrEmpty(g(row, "approver_id")).strip();
            List<Map<String, String>> current;
            if (PENDING.equals(rowStatus)) {
                if (!designated.isEmpty() && poolById.containsKey(designated)) {
                    current = List.of(poolById.get(designated));
                } else if (!designated.isEmpty()) {
                    Map<String, String> fallback = new LinkedHashMap<>();
                    fallback.put("user_id", designated);
                    fallback.put("display_name", designated);
                    current = List.of(fallback);
                } else {
                    current = new ArrayList<>(pool);
                }
            } else {
                current = List.of();
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put(ORDER_NUM, orderNum);
            item.put("cluster_id", g(row, "cluster_id"));
            item.put("business_type", g(row, "business_type"));
            item.put("title", g(row, "title"));
            item.put(STATUS, rowStatus);
            item.put("reason", truthy(g(row, "reason")) ? g(row, "reason") : "");
            item.put("applicant_id", g(row, "applicant_id"));
            item.put("approver_id", designated.isEmpty() ? null : designated);
            item.put("group_id", truthy(g(row, "group_id")) ? g(row, "group_id") : "");
            item.put("bot_id", g(row, "bot_id"));
            item.put("apply_data", jsonValue(g(row, "apply_data"), new LinkedHashMap<String, Object>()));
            item.put(RESULT_DATA, jsonValue(g(row, RESULT_DATA), null));
            String rejectComment = rejectComments.get(orderNum);
            item.put("latest_reject_comment", rejectComment == null ? "" : rejectComment);
            item.put("current_approvers", current);
            item.put("created_at", isoDatetime(g(row, "created_at")).orElse(null));
            item.put(UPDATED_AT, isoDatetime(g(row, UPDATED_AT)).orElse(null));
            items.add(item);
        }
        return items;
    }

    /**
     * {@link #listMine(String, String, String, String)} without filters.
     *
     * @param applicantId applicant
     * @return requests, newest first
     */
    public List<Map<String, Object>> listMine(String applicantId) {
        return listMine(applicantId, null, null, null);
    }

    /**
     * User-console dropdown: selectable approvers (holding approval:act, excluding the current user).
     *
     * @param excludeUserId current user
     * @return {@code [{"user_id", "display_name"}]}
     */
    public List<Map<String, String>> listApproverCandidates(String excludeUserId) {
        return currentApprovers(excludeUserId);
    }

    private void ensureValidApprover(String approverId) {
        List<String> allowed = authzService.getObject().listUsersWithPermission(APPROVAL_ACT);
        if (!new LinkedHashSet<>(allowed).contains(approverId)) {
            throw new IllegalArgumentException("approver must hold approval:act permission");
        }
    }

    /**
     * Latest rejection comment of each order, for the applicant to reference when correcting.
     *
     * @param orderNums order numbers
     * @return order number to comment (empty string when never rejected)
     */
    public Map<String, String> latestRejectComments(List<String> orderNums) {
        Map<String, String> comments = new LinkedHashMap<>();
        for (String orderNum : orderNums) {
            if (orderNum == null || orderNum.isEmpty() || comments.containsKey(orderNum)) {
                continue;
            }
            List<Map<String, Object>> records = handler.listRecords(RECORD_TABLE, Map.of(ORDER_NUM, orderNum),
                    CAP, 0);
            List<Map<String, Object>> rejectRecords = new ArrayList<>();
            for (Map<String, Object> item : records) {
                if ("reject".equals(strOrEmpty(g(item, "action")))) {
                    rejectRecords.add(item);
                }
            }
            if (rejectRecords.isEmpty()) {
                comments.put(orderNum, "");
                continue;
            }
            rejectRecords.sort((left, right) -> Service.valueOrder().compare(createdAtOrEmpty(right),
                    createdAtOrEmpty(left)));
            comments.put(orderNum, strOrEmpty(g(rejectRecords.get(0), "comment")).strip());
        }
        return comments;
    }

    private static Object createdAtOrEmpty(Map<String, Object> item) {
        Object value = g(item, "created_at");
        return truthy(value) ? value : "";
    }

    /**
     * Backwards-compatible call: only workspace expansion requests.
     *
     * @param applicantId applicant
     * @param status status or null
     * @return requests, newest first
     */
    public List<Map<String, Object>> listMineWorkspaceQuotaExpand(String applicantId, String status) {
        return listMine(applicantId, WORKSPACE_QUOTA_EXPAND, status, null);
    }

    private List<Map<String, String>> currentApprovers(String excludeUserId) {
        List<String> userIds = authzService.getObject().listUsersWithPermission(APPROVAL_ACT);
        Map<String, String> names = lookupDisplayNames(userIds);
        List<Map<String, String>> out = new ArrayList<>();
        for (String userId : userIds) {
            if (userId == null || userId.isEmpty() || userId.equals(excludeUserId)) {
                continue;
            }
            String name = names.get(userId);
            Map<String, String> item = new LinkedHashMap<>();
            item.put("user_id", userId);
            item.put("display_name", name == null || name.isEmpty() ? userId : name);
            out.add(item);
        }
        return out;
    }

    /**
     * Best-effort display_name lookup from the identity center; callers fall back to user_id on failure.
     *
     * @param userIds user ids
     * @return user id to display name (only resolved entries)
     */
    protected Map<String, String> lookupDisplayNames(List<String> userIds) {
        Map<String, String> names = new LinkedHashMap<>();
        if (userIds.isEmpty()) {
            return names;
        }
        String publicKey = rstripSlash(env.getProperty("IDENTITY_PUBLIC_KEY_URL",
                "http://127.0.0.1:8770/v1/auth/public_key"));
        String base;
        if (publicKey.endsWith(PUBLIC_KEY_SUFFIX)) {
            base = publicKey.substring(0, publicKey.length() - PUBLIC_KEY_SUFFIX.length());
        } else {
            base = rstripSlash(env.getProperty("MANAGER_WEB_IDP_TARGET", "http://127.0.0.1:8770"));
        }
        if (base.isEmpty()) {
            return names;
        }
        // trust_env=False: no proxy from the environment, direct connection.
        HttpClient client = HttpClient.newBuilder().connectTimeout(IDENTITY_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY).build();
        for (String userId : userIds) {
            fetchDisplayName(client, base, userId).ifPresent(name -> names.put(userId, name));
        }
        return names;
    }

    /**
     * Request URI of {@code f"{base}/v1/users/{user_id}"} as httpx would send it (raw id percent-encoded).
     *
     * @param base identity center base URL
     * @param userId raw user id
     * @return the request URI
     * @throws IllegalArgumentException when httpx would raise InvalidURL (e.g. control characters)
     */
    static URI identityUserUri(String base, String userId) {
        return HttpxUrl.toUri(base + "/v1/users/" + userId);
    }

    private static Optional<String> fetchDisplayName(HttpClient client, String base, String userId) {
        HttpResponse<String> resp;
        try {
            // httpx percent-encodes the raw f-string URL; URI.create would throw on a space or other unsafe char.
            HttpRequest request = HttpRequest.newBuilder(identityUserUri(base, userId))
                    .timeout(IDENTITY_TIMEOUT).GET().build();
            resp = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | IllegalArgumentException e) {
            LOG.debug("identity display name lookup failed user_id={}: {}", userId, e.getMessage());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            return Optional.empty();
        }
        JsonNode body;
        try {
            body = JsonColumnCodec.mapper().readTree(resp.body());
        } catch (IOException e) {
            LOG.debug("identity returned a non-JSON body for user_id={}", userId);
            return Optional.empty();
        }
        if (body == null || !body.isObject()) {
            return Optional.empty();
        }
        JsonNode nameNode = body.get("display_name");
        String name = nameNode == null || nameNode.isNull() ? "" : nameNode.isTextual() ? nameNode.asText().strip()
                : pyStr(JsonColumnCodec.mapper().convertValue(nameNode, Object.class)).strip();
        if (nameNode != null && nameNode.isBoolean() && !nameNode.asBoolean()) {
            name = "";
        }
        return name.isEmpty() ? Optional.empty() : Optional.of(name);
    }

    private static String rstripSlash(String value) {
        String text = value == null ? "" : value;
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    // ------------------------------------------------------------------ details and records

    /**
     * Order detail with its operation records (oldest first).
     *
     * @param orderNum order number
     * @return detail or empty when not found
     */
    public Optional<Map<String, Object>> getOrder(String orderNum) {
        Optional<Map<String, Object>> row = handler.get(ORDER_TABLE, Map.of(ORDER_NUM, orderNum));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        List<Map<String, Object>> records = new ArrayList<>(handler.listRecords(RECORD_TABLE,
                Map.of(ORDER_NUM, orderNum), CAP, 0));
        records.sort((left, right) -> Service.valueOrder().compare(g(left, "created_at"), g(right, "created_at")));
        Map<String, Object> out = Service.orderOut(row.get(), true);
        List<Map<String, Object>> recordsOut = new ArrayList<>();
        for (Map<String, Object> item : records) {
            recordsOut.add(Service.recordOut(item));
        }
        out.put("records", recordsOut);
        return Optional.of(out);
    }

    /**
     * Appends an immutable operation record.
     *
     * @param orderNum order number
     * @param operatorId operator
     * @param action action (approve / reject / cancel)
     * @param comment comment or null
     * @param data extra data or null
     */
    public void appendRecord(String orderNum, String operatorId, String action, String comment,
            Map<String, Object> data) {
        OffsetDateTime now = utcNow();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("record_id", "arr_" + newHexId());
        values.put(ORDER_NUM, orderNum);
        values.put("operator_id", operatorId);
        values.put("action", action);
        values.put("comment", Service.stripOptional(comment).orElse(null));
        values.put("data", data);
        values.put("created_at", now);
        values.put("created_by", operatorId);
        values.put(UPDATED_AT, now);
        values.put(UPDATED_BY, operatorId);
        handler.create(RECORD_TABLE, values);
    }

    /**
     * {@link #appendRecord(String, String, String, String, Map)} without extra data.
     *
     * @param orderNum order number
     * @param operatorId operator
     * @param action action
     * @param comment comment or null
     */
    public void appendRecord(String orderNum, String operatorId, String action, String comment) {
        appendRecord(orderNum, operatorId, action, comment, null);
    }

    // ------------------------------------------------------------------ state transitions

    /** Updates the order only while it is still pending and not expired; returns whether a row matched. */
    private boolean transitionPending(String orderNum, Map<String, Object> values) {
        if (!(handler instanceof SQLAlchemyHandler)) {
            Optional<Map<String, Object>> row = handler.get(ORDER_TABLE, Map.of(ORDER_NUM, orderNum));
            if (row.isEmpty() || !PENDING.equals(strOrEmpty(g(row.get(), STATUS)))) {
                return false;
            }
            handler.update(ORDER_TABLE, Map.of(ORDER_NUM, orderNum), values);
            return true;
        }
        Tx tx = Tx.autoCommit((SQLAlchemyHandler) handler);
        List<Object> args = new ArrayList<>();
        String where = tx.eq(ORDER_NUM, orderNum, args) + " AND " + tx.eq(STATUS, PENDING, args)
                + " AND (" + tx.q(EXPIRES_AT) + " IS NULL OR " + tx.cmp(EXPIRES_AT, ">", utcNow(), args) + ")";
        return tx.updateOrders(values, where, args) > 0;
    }

    private void raiseActionConflict(String orderNum) {
        if (expireSkillUploadOrder(orderNum)) {
            throw new ApprovalOrderExpiredError("approval request has expired");
        }
        throw new IllegalArgumentException("only pending approval or failed approved sync can be acted on");
    }

    private static Map<String, Object> expiredValues(OffsetDateTime now) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(STATUS, EXPIRED);
        values.put(UPDATED_AT, now);
        values.put(UPDATED_BY, SYSTEM_OPERATOR);
        return values;
    }

    /**
     * Marks an order expired when it is overdue but still pending.
     *
     * @param orderNum order number
     * @return whether an update happened
     */
    public boolean expireSkillUploadOrder(String orderNum) {
        Optional<Map<String, Object>> row = handler.get(ORDER_TABLE, Map.of(ORDER_NUM, orderNum));
        if (row.isEmpty() || !Service.skillUploadOrderExpired(row.get(), clock.instant())) {
            return false;
        }
        OffsetDateTime now = utcNow();
        Map<String, Object> values = expiredValues(now);
        if (!(handler instanceof SQLAlchemyHandler)) {
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put(ORDER_NUM, orderNum);
            filters.put(STATUS, PENDING);
            handler.update(ORDER_TABLE, filters, values);
            return true;
        }
        Tx tx = Tx.autoCommit((SQLAlchemyHandler) handler);
        List<Object> args = new ArrayList<>();
        String where = tx.eq(ORDER_NUM, orderNum, args) + " AND " + tx.eq(STATUS, PENDING, args)
                + " AND " + tx.q(EXPIRES_AT) + " IS NOT NULL AND " + tx.cmp(EXPIRES_AT, "<=", now, args);
        return tx.updateOrders(values, where, args) > 0;
    }

    /**
     * Scheduled convergence: marks overdue but still pending skill upload orders expired in bulk.
     *
     * @return number of updated orders
     */
    public int expireOverdueOrders() {
        if (!(handler instanceof SQLAlchemyHandler)) {
            return 0;
        }
        Tx tx = Tx.autoCommit((SQLAlchemyHandler) handler);
        OffsetDateTime now = utcNow();
        List<Object> args = new ArrayList<>();
        String where = tx.eq("business_type", SKILL_UPLOAD, args) + " AND " + tx.eq(STATUS, PENDING, args)
                + " AND " + tx.q(EXPIRES_AT) + " IS NOT NULL AND " + tx.cmp(EXPIRES_AT, "<=", now, args);
        return tx.updateOrders(expiredValues(now), where, args);
    }

    /**
     * Read-path lazy refresh: persist expiry first, then return the latest rows.
     *
     * @param rows order rows
     * @return rows with overdue orders replaced by their re-read state
     */
    public List<Map<String, Object>> refreshSkillUploadExpiry(List<Map<String, Object>> rows) {
        Instant instant = clock.instant();
        List<String> overdue = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (Service.skillUploadOrderExpired(row, instant)) {
                overdue.add(strOrEmpty(g(row, ORDER_NUM)));
            }
        }
        if (overdue.isEmpty()) {
            return rows;
        }
        OffsetDateTime now = utcNow();
        Map<String, Object> values = expiredValues(now);
        if (handler instanceof SQLAlchemyHandler) {
            Tx tx = Tx.autoCommit((SQLAlchemyHandler) handler);
            List<Object> args = new ArrayList<>();
            String where = tx.in(ORDER_NUM, overdue, args) + " AND " + tx.eq(STATUS, PENDING, args)
                    + " AND " + tx.q(EXPIRES_AT) + " IS NOT NULL AND " + tx.cmp(EXPIRES_AT, "<=", now, args);
            tx.updateOrders(values, where, args);
        } else {
            for (String orderNum : overdue) {
                handler.update(ORDER_TABLE, Map.of(ORDER_NUM, orderNum), values);
            }
        }
        Map<String, Map<String, Object>> replacements = new LinkedHashMap<>();
        for (String orderNum : overdue) {
            handler.get(ORDER_TABLE, Map.of(ORDER_NUM, orderNum))
                    .ifPresent(latest -> replacements.put(orderNum, latest));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            out.add(replacements.getOrDefault(strOrEmpty(g(row, ORDER_NUM)), row));
        }
        return out;
    }

    /**
     * Approves or rejects an order. Approving a workspace expansion writes the personal quota policy and pushes
     * it to the Gateway; a failed push is recorded in result_data and may be retried by approving again.
     *
     * @param orderNum order number
     * @param operatorId approver
     * @param action {@code approve} or {@code reject}
     * @param comment comment or null
     * @return {@code {"order_num", "status", "policy_id"}}, empty when the order does not exist
     * @throws SecurityException when the operator may not act (Python PermissionError)
     * @throws ApprovalOrderExpiredError when the order has expired
     */
    public Optional<Map<String, Object>> act(String orderNum, String operatorId, String action, String comment) {
        if (!VALID_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("action must be approve or reject");
        }
        Optional<Map<String, Object>> found = handler.get(ORDER_TABLE, Map.of(ORDER_NUM, orderNum));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = found.get();
        String status = pyStr(g(row, STATUS));
        Object resultData = jsonValue(g(row, RESULT_DATA), new LinkedHashMap<String, Object>());
        boolean isSyncRetry = "approve".equals(action) && APPROVED.equals(status)
                && resultData instanceof Map && "failed".equals(((Map<?, ?>) resultData).get("sync_status"));
        if (!PENDING.equals(status) && !isSyncRetry) {
            throw new IllegalArgumentException("only pending approval or failed approved sync can be acted on");
        }
        if (Objects.equals(g(row, "applicant_id"), operatorId)) {
            throw new SecurityException("applicant cannot approve or reject own request");
        }
        String designated = strOrEmpty(g(row, "approver_id")).strip();
        if (PENDING.equals(status) && !designated.isEmpty() && !designated.equals(operatorId)) {
            throw new SecurityException("only the designated approver can act on this request");
        }

        if ("reject".equals(action)) {
            OffsetDateTime now = utcNow();
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(STATUS, REJECTED);
            values.put("approver_id", operatorId);
            values.put("finished_at", null);
            values.put(RESULT_DATA, null);
            values.put(UPDATED_AT, now);
            values.put(UPDATED_BY, operatorId);
            if (!transitionPending(orderNum, values)) {
                raiseActionConflict(orderNum);
            }
            appendRecord(orderNum, operatorId, "reject", comment);
            return Optional.of(actResult(orderNum, REJECTED, null));
        }

        if (SKILL_UPLOAD.equals(strOrEmpty(g(row, "business_type")))) {
            // Approval only advances the order; the skill is installed after the Gateway re-checks it when the
            // user opens the skill page.
            OffsetDateTime now = utcNow();
            Map<String, Object> skillResultData = new LinkedHashMap<>();
            skillResultData.put("install_status", PENDING);
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(STATUS, APPROVED);
            values.put("approver_id", operatorId);
            values.put("finished_at", now);
            values.put(RESULT_DATA, skillResultData);
            values.put(UPDATED_AT, now);
            values.put(UPDATED_BY, operatorId);
            if (!transitionPending(orderNum, values)) {
                raiseActionConflict(orderNum);
            }
            Map<String, Object> recordData = new LinkedHashMap<>();
            recordData.put(RESULT_DATA, skillResultData);
            appendRecord(orderNum, operatorId, "approve", comment, recordData);
            return Optional.of(actResult(orderNum, APPROVED, null));
        }

        QuotaApplication applied = applyWorkspaceQuota(row, operatorId);
        OffsetDateTime now = utcNow();
        Map<String, Object> recordData = new LinkedHashMap<>();
        recordData.put(RESULT_DATA, applied.syncResult());
        appendRecord(orderNum, operatorId, "approve", comment, recordData);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(STATUS, APPROVED);
        values.put("approver_id", isSyncRetry ? g(row, "approver_id") : operatorId);
        values.put("finished_at", now);
        values.put(RESULT_DATA, applied.syncResult());
        values.put(UPDATED_AT, now);
        values.put(UPDATED_BY, operatorId);
        handler.update(ORDER_TABLE, Map.of(ORDER_NUM, orderNum), values);
        return Optional.of(actResult(orderNum, APPROVED, applied.policy().get("policy_id")));
    }

    private static Map<String, Object> actResult(String orderNum, String status, Object policyId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ORDER_NUM, orderNum);
        out.put(STATUS, status);
        out.put("policy_id", policyId);
        return out;
    }

    /**
     * Withdraws a pending request (applicant only; skill upload requests cannot be cancelled).
     *
     * @param orderNum order number
     * @param operatorId applicant
     * @return {@code {"order_num", "status": "cancelled"}}, empty when the order does not exist
     * @throws SecurityException when the operator may not cancel (Python PermissionError)
     */
    public Optional<Map<String, Object>> cancel(String orderNum, String operatorId) {
        Optional<Map<String, Object>> found = handler.get(ORDER_TABLE, Map.of(ORDER_NUM, orderNum));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = found.get();
        if (!Objects.equals(g(row, "applicant_id"), operatorId)) {
            throw new SecurityException("only applicant can cancel request");
        }
        if (SKILL_UPLOAD.equals(strOrEmpty(g(row, "business_type")))) {
            throw new SecurityException("skill upload requests cannot be cancelled");
        }
        if (!PENDING.equals(g(row, STATUS))) {
            throw new IllegalArgumentException("only pending request can be cancelled");
        }
        appendRecord(orderNum, operatorId, "cancel", null);
        OffsetDateTime now = utcNow();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(STATUS, CANCELLED);
        values.put("approver_id", null);
        values.put("finished_at", now);
        values.put(RESULT_DATA, null);
        values.put(UPDATED_AT, now);
        values.put(UPDATED_BY, operatorId);
        handler.update(ORDER_TABLE, Map.of(ORDER_NUM, orderNum), values);
        return Optional.of(orderStatus(orderNum, CANCELLED));
    }

    private QuotaApplication applyWorkspaceQuota(Map<String, Object> order, String operatorId) {
        Map<String, Object> applyData = jsonDict(g(order, "apply_data")).orElse(Map.of());
        long current = intOrZero(applyData.get("current_limit_bytes"));
        long requested = intOrZero(applyData.get("requested_limit_bytes"));
        if (current < 0 || requested <= current) {
            throw new IllegalArgumentException("requested_limit_bytes must be greater than current_limit_bytes");
        }
        String clusterId = pyStr(g(order, "cluster_id"));
        String orderNum = pyStr(g(order, ORDER_NUM));
        String matchExpr = Service.personalMatchExpr(pyStr(g(order, "applicant_id")),
                strOrEmpty(g(order, "group_id")), pyStr(g(order, "bot_id")));
        List<Map<String, Object>> rows = handler.listRecords(POLICY_TABLE, Map.of("cluster_id", clusterId), CAP, 0);
        Optional<Map<String, Object>> existing = Service.findEnabledPolicyByMatch(rows, matchExpr);
        OffsetDateTime now = utcNow();
        String policyId;
        Map<String, Object> beforePolicy = null;
        if (existing.isPresent()) {
            policyId = pyStr(g(existing.get(), "policy_id"));
            beforePolicy = Service.policyOut(existing.get());
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("limit_bytes", requested);
            values.put("priority", WorkspaceQuotaPolicy.APPROVAL_POLICY_PRIORITY);
            values.put("source", WorkspaceQuotaPolicy.SOURCE_APPROVAL);
            values.put("source_order_num", orderNum);
            values.put(UPDATED_AT, now);
            values.put(UPDATED_BY, operatorId);
            handler.update(POLICY_TABLE, Map.of("policy_id", policyId), values);
        } else {
            policyId = "qp_" + newHexId();
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("cluster_id", clusterId);
            values.put("policy_id", policyId);
            values.put("policy_name", "quota-expand-" + orderNum);
            values.put("policy_desc", "Created by workspace quota approval");
            values.put("match_expr", matchExpr);
            values.put("priority", WorkspaceQuotaPolicy.APPROVAL_POLICY_PRIORITY);
            values.put("limit_bytes", requested);
            values.put("soft_percent", 80);
            values.put("hard_percent", 100);
            values.put("source", WorkspaceQuotaPolicy.SOURCE_APPROVAL);
            values.put("source_order_num", orderNum);
            values.put("enabled", Boolean.TRUE);
            values.put("created_at", now);
            values.put("created_by", operatorId);
            values.put(UPDATED_AT, now);
            values.put(UPDATED_BY, operatorId);
            handler.create(POLICY_TABLE, values);
        }
        Map<String, Object> stored = handler.get(POLICY_TABLE, Map.of("policy_id", policyId)).orElse(Map.of());
        Map<String, Object> policy = Service.policyOut(stored);
        LOG.info("workspace quota policy changed operator_id={} policy_id={} order_num={} before={} after={}",
                operatorId, policyId, orderNum, beforePolicy, policy);
        // The Gateway PUT shares the body contract of hand-written management policies (policy_name required).
        if (!truthy(policy.get("policy_name"))) {
            policy.put("policy_name", "quota-expand-" + orderNum);
        }
        Map<String, Object> gatewayBody = gatewayBody(policy);
        String syncStatus;
        String syncDetail;
        try {
            Map<String, Object> ack = configPushClient.gatewayRequest(clusterId, "PUT", GATEWAY_POLICY_PATH,
                    gatewayBody);
            syncStatus = "success";
            syncDetail = dumpsNonAscii(ack);
        } catch (Exception exc) {
            // Boundary mirroring Python "except Exception": the sync failure is persisted in result_data and the
            // approver may retry by approving again.
            syncStatus = "failed";
            syncDetail = exc.getMessage() == null ? "" : exc.getMessage();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("policy_id", policyId);
        result.put("limit_bytes", requested);
        result.put("sync_status", syncStatus);
        result.put("sync_detail", syncDetail);
        return new QuotaApplication(policy, result);
    }

    /** Python {@code workspace_quota_policy._gateway_body} (module-private there, so mirrored here). */
    private static Map<String, Object> gatewayBody(Map<String, Object> row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_id", row.get("policy_id"));
        body.put("policy_name", row.get("policy_name"));
        body.put("policy_desc", row.get("policy_desc"));
        body.put("match_expr", row.get("match_expr"));
        body.put("priority", row.get("priority"));
        body.put("limit_bytes", row.get("limit_bytes"));
        body.put("soft_percent", row.get("soft_percent"));
        body.put("hard_percent", row.get("hard_percent"));
        Object source = row.get("source");
        body.put("source", truthy(source) ? source : WorkspaceQuotaPolicy.SOURCE_MANUAL);
        body.put("source_order_num", row.get("source_order_num"));
        body.put("enabled", row.get("enabled"));
        return body;
    }

    /** Python {@code json.dumps(value, ensure_ascii=False, default=str)}. */
    private static String dumpsNonAscii(Object value) {
        StringBuilder out = new StringBuilder();
        writeJson(out, value);
        return out.toString();
    }

    private static void writeJson(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append((Boolean) value ? "true" : "false");
        } else if (value instanceof Double || value instanceof Float) {
            out.append(pyFloat(((Number) value).doubleValue()));
        } else if (value instanceof Number) {
            out.append(value);
        } else if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!first) {
                    out.append(", ");
                }
                first = false;
                writeJsonString(out, pyStr(entry.getKey()));
                out.append(": ");
                writeJson(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Collection) {
            out.append('[');
            boolean first = true;
            for (Object item : (Collection<?>) value) {
                if (!first) {
                    out.append(", ");
                }
                first = false;
                writeJson(out, item);
            }
            out.append(']');
        } else {
            writeJsonString(out, value instanceof CharSequence ? value.toString() : pyStr(value));
        }
    }

    private static String pyFloat(double number) {
        if (Double.isNaN(number)) {
            return "NaN";
        }
        if (Double.isInfinite(number)) {
            return number > 0 ? "Infinity" : "-Infinity";
        }
        if (number == Math.rint(number) && Math.abs(number) < 1e16) {
            return String.format(Locale.ROOT, "%.1f", number);
        }
        return Double.toString(number);
    }

    private static void writeJsonString(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (ch < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                    break;
            }
        }
        out.append('"');
    }

    // ------------------------------------------------------------------ value holders

    /** Arguments of a workspace expansion submission. */
    private record ExpandSubmission(String applicantId, String groupId, String botId, String clusterId,
            String reason, Map<String, Object> applyData, String approverId) {
    }

    /** Arguments of a skill upload submission. */
    private record SkillSubmission(String applicantId, String groupId, String botId, String clusterId,
            String reason, String approverId, Map<String, Object> applyData, String orderNum,
            OffsetDateTime expiresAt) {
    }

    /** Result of {@code _apply_workspace_quota}: stored policy and sync result. */
    private record QuotaApplication(Map<String, Object> policy, Map<String, Object> syncResult) {
    }

    /**
     * SQL helper on the approval_order table bound to one JDBC template (a pinned connection inside a
     * submission transaction, or the handler's own template for single statements).
     */
    private static final class Tx {
        private final SQLAlchemyHandler sql;
        private final TableDefinition table;
        private final JdbcTemplate jdbc;
        private final boolean isForUpdate;

        Tx(SQLAlchemyHandler sql, TableDefinition table, JdbcTemplate jdbc, boolean isForUpdate) {
            this.sql = sql;
            this.table = table;
            this.jdbc = jdbc;
            this.isForUpdate = isForUpdate;
        }

        static Tx autoCommit(SQLAlchemyHandler sql) {
            return new Tx(sql, sql.getTable(ORDER_TABLE), sql.getJdbcTemplate(), false);
        }

        String q(String identifier) {
            return sql.quoteIdentifier(identifier);
        }

        private Object bind(String column, Object value) {
            ColumnDefinition col = table.getColumn(column)
                    .orElseThrow(() -> new IllegalArgumentException("Unconsumed column names: " + column));
            if (value == null && isJson(col)) {
                // SQLAlchemy JSON stores Python None as the JSON literal null.
                return "null";
            }
            return sql.toDbValue(ORDER_TABLE, column, value);
        }

        private String placeholder(String column) {
            Optional<ColumnDefinition> col = table.getColumn(column);
            if (col.isPresent() && isJson(col.get()) && DIALECT_POSTGRESQL.equals(sql.getDialectName())) {
                return "CAST(? AS JSON)";
            }
            return "?";
        }

        private static boolean isJson(ColumnDefinition col) {
            return "json".equals(col.getDataType().toLowerCase(Locale.ROOT));
        }

        String eq(String column, Object value, List<Object> args) {
            args.add(bind(column, value));
            return q(column) + " = ?";
        }

        String cmp(String column, String operator, Object value, List<Object> args) {
            args.add(bind(column, value));
            return q(column) + " " + operator + " ?";
        }

        String in(String column, List<?> values, List<Object> args) {
            List<String> marks = new ArrayList<>();
            for (Object value : values) {
                args.add(bind(column, value));
                marks.add("?");
            }
            return q(column) + " IN (" + String.join(", ", marks) + ")";
        }

        List<Map<String, Object>> selectOrders(String where, List<Object> args, String orderBy) {
            String statement = "SELECT * FROM " + q(ORDER_TABLE) + " WHERE " + where + orderBy
                    + (isForUpdate ? " FOR UPDATE" : "");
            return jdbc.query(statement, sql.getRowMapper(ORDER_TABLE), args.toArray());
        }

        int updateOrders(Map<String, Object> values, String where, List<Object> whereArgs) {
            List<String> assignments = new ArrayList<>();
            List<Object> args = new ArrayList<>();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                assignments.add(q(entry.getKey()) + " = " + placeholder(entry.getKey()));
                args.add(bind(entry.getKey(), entry.getValue()));
            }
            args.addAll(whereArgs);
            String statement = "UPDATE " + q(ORDER_TABLE) + " SET " + String.join(", ", assignments)
                    + " WHERE " + where;
            return jdbc.update(statement, args.toArray());
        }

        void insertOrder(Map<String, Object> values) {
            List<String> columns = new ArrayList<>();
            List<String> marks = new ArrayList<>();
            List<Object> args = new ArrayList<>();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                columns.add(q(entry.getKey()));
                marks.add(placeholder(entry.getKey()));
                args.add(bind(entry.getKey(), entry.getValue()));
            }
            String statement = "INSERT INTO " + q(ORDER_TABLE) + " (" + String.join(", ", columns) + ") VALUES ("
                    + String.join(", ", marks) + ")";
            jdbc.update(statement, args.toArray());
        }
    }
}
