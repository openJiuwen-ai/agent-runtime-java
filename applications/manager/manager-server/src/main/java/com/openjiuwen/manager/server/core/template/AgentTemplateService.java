/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.AgentTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AgentTemplateListQuery;
import com.openjiuwen.manager.server.schemas.AgentTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSchemas;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Port of manager_server/core/template/agent_template.py {@code AgentTemplateService}.
 *
 * <p>CRUD of the agent template catalog. Configuration updates and deletes are serialized per template: locally by
 * an in-process reservation set (Python: a per-template {@code asyncio.Lock} that is never waited on), and across
 * Manager processes by a lease marker written into the row's {@code data} column under a row lock.
 *
 * @since 2026-12-18
 */
@Service
public class AgentTemplateService {
    private static final Logger LOG = LoggerFactory.getLogger(AgentTemplateService.class);

    private static final String AGENT_TPL = TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName();
    private static final String A2A_POLICY_TPL = TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF.tableName();
    private static final String AGENT_GRANTS = InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName();

    /** Python {@code _template_mutation_locks}: template ids with a local mutation in progress (module-level). */
    private static final Set<String> TEMPLATE_MUTATIONS_IN_PROGRESS = ConcurrentHashMap.newKeySet();

    private static final int SEARCH_SCAN_LIMIT = 10_000;
    private static final int MAX_PAGE_SIZE = 200;

    private final DbHandler handler;
    private final ObjectProvider<PushTemplateToGateway> pushTemplateToGateway;
    private final Clock clock;
    private final ThreadPoolExecutor mutationExecutor;

    /**
     * Creates the service.
     *
     * @param handler database handler (must be a {@link SQLAlchemyHandler} for updates and deletes, as in Python)
     * @param pushTemplateToGateway lazily resolved gateway push helper (Python imports it locally to avoid a cycle)
     * @param clock optional clock bean; defaults to the UTC system clock
     */
    public AgentTemplateService(DbHandler handler, ObjectProvider<PushTemplateToGateway> pushTemplateToGateway,
            ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        AtomicInteger threadIndex = new AtomicInteger();
        this.mutationExecutor = new ThreadPoolExecutor(2, 16, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
                runnable -> {
                    Thread thread = new Thread(runnable, "agent-template-mutation-" + threadIndex.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.mutationExecutor.allowCoreThreadTimeOut(true);
    }

    /**
     * Stops the mutation worker pool.
     */
    @PreDestroy
    public void shutdown() {
        mutationExecutor.shutdownNow();
    }

    private double nowSeconds() {
        return clock.millis() / 1000.0;
    }

    /** Python {@code _reference_counts}: agent reference counts per agent template. */
    private Map<String, Integer> referenceCounts() {
        return pushTemplateToGateway.getObject().countAgentReferenceCounts(handler);
    }

    /** Python {@code _reference_count}: agent reference count of one agent template. */
    private int referenceCount(String templateId) {
        return pushTemplateToGateway.getObject().countAgentReferencesForTemplate(handler, templateId);
    }

    private void validateA2aPolicyRef(Map<String, List<String>> templateRef) {
        List<String> refs = templateRef == null ? null : templateRef.get(TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT);
        if (refs == null || refs.isEmpty()) {
            return;
        }
        String policyId = refs.get(0);
        if (policyId.contains("${") || policyId.toLowerCase(Locale.ROOT).contains(" or ")) {
            throw new IllegalArgumentException("a2a_access_policy must directly reference one policy_id");
        }
        if (handler.get(A2A_POLICY_TPL, Map.of("policy_id", policyId)).isEmpty()) {
            throw new IllegalArgumentException("unknown a2a access policy id: " + policyId);
        }
    }

    /**
     * Lists agent templates (paged, optional enabled filter, optional substring search, whitelisted sort).
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> list(AgentTemplateListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), MAX_PAGE_SIZE);
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                AgentTemplate.ALLOWED_SORT_FIELDS);
        Map<String, Integer> referenceCounts = referenceCounts();
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(AGENT_TPL, filters, SEARCH_SCAN_LIMIT, 0, orderBy);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (AgentTemplate.matchesSearch(row, searchQuery)) {
                    items.add(AgentTemplate.agentTemplateOut(row,
                            referenceCounts.getOrDefault(String.valueOf(row.get("template_id")), 0)));
                }
            }
            int total = items.size();
            int offset = (page - 1) * pageSize;
            List<Map<String, Object>> pageItems = offset >= total
                    ? List.of() : items.subList(offset, Math.min(offset + pageSize, total));
            return pageResult(new ArrayList<>(pageItems), total, page, pageSize);
        }
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(AGENT_TPL, filters, pageSize, offset, orderBy);
        long total = handler.countRecords(AGENT_TPL, filters);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(AgentTemplate.agentTemplateOut(row,
                    referenceCounts.getOrDefault(String.valueOf(row.get("template_id")), 0)));
        }
        return pageResult(items, total, page, pageSize);
    }

    private static Map<String, Object> pageResult(List<Map<String, Object>> items, long total, int page,
            int pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Reads one agent template with its reference count.
     *
     * @param templateId template id
     * @return the API projection, or empty when unknown
     */
    public Optional<Map<String, Object>> get(String templateId) {
        Optional<Map<String, Object>> row = handler.get(AGENT_TPL, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(AgentTemplate.agentTemplateOut(row.get(), referenceCount(templateId)));
    }

    /**
     * Creates an agent template.
     *
     * @param body create body
     * @return the created template
     */
    public Map<String, Object> create(AgentTemplateCreateBody body) {
        validateA2aPolicyRef(body.templateRef());
        String templateId = Utils.newUuid4();
        Object now = Utils.utcNow(clock);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("template_id", templateId);
        values.put("template_name", body.templateName());
        values.put("description", Utils.stripOptional(body.description()));
        values.put("template_ref", body.templateRef() == null ? Map.of() : body.templateRef());
        values.put("enabled", body.enabled());
        values.put("data", body.data());
        values.put("created_at", now);
        values.put("updated_at", now);
        handler.create(AGENT_TPL, values);
        LOG.info("[Template] agent_template.create template_id={} template_name={}", templateId,
                body.templateName());
        return get(templateId).orElseThrow(
                () -> new IllegalStateException("agent_template just created but missing: " + templateId));
    }

    private SQLAlchemyHandler sqlHandler() {
        return (SQLAlchemyHandler) handler;
    }

    /**
     * Python {@code _lock_template}: runs {@code body} in one transaction holding the row lock of the template
     * (SELECT ... FOR UPDATE; SQLite has no row locks, so a no-op UPDATE takes its write lock first).
     *
     * @param templateId template id
     * @param body work done under the lock, receiving the locked row or null when absent
     * @param <T> result type
     * @return the body result
     */
    private <T> T lockTemplate(String templateId, Function<Map<String, Object>, T> body) {
        SQLAlchemyHandler sql = sqlHandler();
        return sql.inTransaction(status -> {
            String table = sql.quoteIdentifier(AGENT_TPL);
            String templateIdCol = sql.quoteIdentifier("template_id");
            boolean sqlite = "sqlite".equals(sql.getDialectName());
            if (sqlite) {
                // SQLite has no SELECT FOR UPDATE. Obtain its write lock for this short transaction.
                String updatedAt = sql.quoteIdentifier("updated_at");
                sql.getJdbcTemplate().update("UPDATE " + table + " SET " + updatedAt + " = " + updatedAt
                        + " WHERE " + templateIdCol + " = ?", templateId);
            }
            String select = "SELECT * FROM " + table + " WHERE " + templateIdCol + " = ?"
                    + (sqlite ? "" : " FOR UPDATE");
            List<Map<String, Object>> rows = sql.getJdbcTemplate().query(select, sql.getRowMapper(AGENT_TPL),
                    templateId);
            if (rows.size() > 1) {
                throw new IllegalStateException("Multiple rows were found when one or none was required");
            }
            return body.apply(rows.isEmpty() ? null : rows.get(0));
        });
    }

    /**
     * Python {@code reserve_template}: serializes configuration updates and deletes for this template.
     *
     * <p>Keeps local callers ordered, and reserves the row across Manager processes with a lease marker. The body
     * receives null when the template does not exist. The body runs with a deadline of
     * {@value AgentTemplate#MUTATION_TIMEOUT_SECONDS} seconds; on expiry it is interrupted and
     * {@link TemplateMutationTimeout} is thrown. An unfinished reservation is always released.
     *
     * @param templateId template id
     * @param body work to do while the template is reserved
     * @param <T> result type
     * @return the body result
     * @throws TemplateMutationBusy when another mutation holds the template
     * @throws TemplateMutationTimeout when the body exceeds its deadline
     */
    <T> T reserveTemplate(String templateId, Function<TemplateMutation, T> body) {
        if (!TEMPLATE_MUTATIONS_IN_PROGRESS.add(templateId)) {
            throw new TemplateMutationBusy();
        }
        try {
            TemplateMutation operation = lockTemplate(templateId, row -> {
                if (row == null) {
                    return null;
                }
                Object expiresAt = AgentTemplate.operation(row.get("data")).get("expires_at");
                double expires = expiresAt instanceof Number ? ((Number) expiresAt).doubleValue() : 0.0;
                if (expires > nowSeconds()) {
                    throw new TemplateMutationBusy();
                }
                Object data = AgentTemplate.templateData(row.get("data"));
                TemplateMutation mutation = new TemplateMutation(row, data, Utils.newUuid4());
                Map<String, Object> marker = new LinkedHashMap<>();
                marker.put("id", mutation.operationId());
                marker.put("expires_at", nowSeconds() + AgentTemplate.MUTATION_LEASE_SECONDS);
                marker.put("was_null", data == null);
                Map<String, Object> newData = new LinkedHashMap<>();
                if (data instanceof Map) {
                    for (Map.Entry<?, ?> entry : ((Map<?, ?>) data).entrySet()) {
                        newData.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                newData.put(TemplateSchemas.AGENT_TEMPLATE_OPERATION_KEY, marker);
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("data", newData);
                handler.update(AGENT_TPL, Map.of("id", row.get("id")), values);
                return mutation;
            });
            try {
                return runWithDeadline(() -> body.apply(operation));
            } finally {
                if (operation != null && !operation.completed()) {
                    try {
                        finishTemplate(operation, null, false);
                    } catch (RuntimeException exc) {
                        // Mirrors Python "except Exception": a failed release must not mask the body outcome.
                        LOG.warn("Agent template reservation release failed template_id={} error_type={}",
                                templateId, exc.getClass().getSimpleName());
                    }
                }
            }
        } finally {
            TEMPLATE_MUTATIONS_IN_PROGRESS.remove(templateId);
        }
    }

    /** Python {@code async with timeout(_MUTATION_TIMEOUT)} around the reserved body. */
    private <T> T runWithDeadline(java.util.concurrent.Callable<T> work) {
        Future<T> future;
        try {
            future = mutationExecutor.submit(work);
        } catch (RejectedExecutionException exc) {
            throw new TemplateMutationBusy();
        }
        try {
            return future.get(AgentTemplate.MUTATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException exc) {
            future.cancel(true);
            throw new TemplateMutationTimeout("Agent template operation timed out. Please retry.");
        } catch (InterruptedException exc) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new TemplateMutationTimeout("Agent template operation timed out. Please retry.");
        } catch (ExecutionException exc) {
            Throwable cause = exc.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(cause);
        }
    }

    /**
     * Python {@code _finish_template}: under the row lock, verifies the reservation is still ours, then either
     * deletes the template (and its agent grants) or restores the data without the marker plus the given changes.
     *
     * @param operation reservation
     * @param changes column changes to apply, or null to only release the reservation
     * @param deleting whether to delete the template
     */
    void finishTemplate(TemplateMutation operation, Map<String, Object> changes, boolean deleting) {
        Object templateId = operation.row().get("template_id");
        lockTemplate(String.valueOf(templateId), row -> {
            if (row == null
                    || !operation.operationId().equals(AgentTemplate.operation(row.get("data")).get("id"))) {
                throw new TemplateMutationBusy();
            }
            if (deleting) {
                handler.delete(AGENT_GRANTS, Map.of("ref_template_id", templateId));
                handler.delete(AGENT_TPL, Map.of("id", row.get("id")));
            } else {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("data", operation.data());
                if (changes != null) {
                    values.putAll(changes);
                }
                if (changes != null && !changes.isEmpty()) {
                    values.put("updated_at", Utils.utcNow(clock));
                }
                handler.update(AGENT_TPL, Map.of("id", row.get("id")), values);
            }
            return null;
        });
        operation.markCompleted();
    }

    /**
     * Updates an agent template: the referencing gateways receive the change first, then the row is written.
     *
     * @param templateId template id
     * @param body update body (only explicitly set fields apply)
     * @return the updated template, or empty when unknown
     */
    public Optional<Map<String, Object>> update(String templateId, AgentTemplateUpdateBody body) {
        if (body.templateRef() != null) {
            validateA2aPolicyRef(body.templateRef());
        }
        Optional<Optional<Map<String, Object>>> early = reserveTemplate(templateId, operation -> {
            if (operation == null) {
                return Optional.of(Optional.empty());
            }
            Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());
            if (updates.containsKey("description")) {
                updates.put("description", Utils.stripOptional(body.description()));
            }
            // exclude_unset keeps explicit nulls; these columns must not be cleared, drop them to avoid write and
            // validation failures.
            for (String key : List.of("enabled", "template_name", "template_ref")) {
                if (updates.get(key) == null) {
                    updates.remove(key);
                }
            }
            if (updates.isEmpty()) {
                return Optional.of(Optional.of(
                        AgentTemplate.agentTemplateOut(operation.row(), referenceCount(templateId))));
            }
            pushTemplateToGateway.getObject().updateTemplateOnReferencingGateways(handler,
                    PushTemplateToGateway.AGENT_TEMPLATES_KIND, templateId, updates);
            finishTemplate(operation, updates, false);
            return Optional.empty();
        });
        if (early.isPresent()) {
            return early.get();
        }
        return get(templateId);
    }

    /**
     * Deletes an agent template; refused while agents on instances still reference it.
     *
     * @param templateId template id
     * @return false when the template does not exist
     */
    public boolean delete(String templateId) {
        Boolean deleted = reserveTemplate(templateId, operation -> {
            if (operation == null) {
                return Boolean.FALSE;
            }
            // Check inside the reservation to keep the race window with "add agent grant" as small as possible.
            pushTemplateToGateway.getObject().assertAgentTemplateDeletable(handler, templateId);
            finishTemplate(operation, null, true);
            return Boolean.TRUE;
        });
        if (!deleted) {
            return false;
        }
        LOG.info("[Template] agent_template.delete template_id={}", templateId);
        return true;
    }

    /**
     * Whether an agent template exists.
     *
     * @param templateId template id
     * @return whether it exists
     */
    public boolean exists(String templateId) {
        return handler.get(AGENT_TPL, Map.of("template_id", templateId)).isPresent();
    }

    /**
     * Reads the raw agent template row.
     *
     * @param templateId template id
     * @return the row, or empty
     */
    public Optional<Map<String, Object>> getRow(String templateId) {
        return handler.get(AGENT_TPL, Map.of("template_id", templateId));
    }
}
