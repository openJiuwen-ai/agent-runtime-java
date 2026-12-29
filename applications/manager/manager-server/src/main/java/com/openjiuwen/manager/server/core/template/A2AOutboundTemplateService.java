/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.TemplateRef;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateEditOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/a2a_outbound_template.py ({@code A2AOutboundTemplateService}).
 *
 * <p>Manager-owned outbound A2A Agent catalog CRUD: registration from a discovery candidate, Agent Card refresh
 * with critical-identity revision confirmation, network-policy disabling, effective reference counts and gateway
 * synchronisation.
 *
 * @since 2026-12-18
 */
@Service
public class A2AOutboundTemplateService {
    private static final String TABLE = A2aOutboundTemplate.TABLE;

    private static final String POLICY_TABLE = A2aOutboundTemplate.POLICY_TABLE;

    private static final int LIST_ALL_CAP = A2aOutboundTemplate.LIST_ALL_CAP;

    private static final int PAGE_SIZE = A2aOutboundTemplate.REFERENCE_SCAN_PAGE_SIZE;

    private static final String KIND = A2aOutboundTemplate.KIND;

    private static final String ALREADY_REGISTERED = "AGENT_ALREADY_REGISTERED";

    private static final String ALREADY_REGISTERED_MSG = "A2A Agent is already registered";

    private final DbHandler handler;

    private final A2aDiscovery a2aDiscovery;

    private final A2ADiscoverySettingsService discoverySettingsService;

    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param a2aDiscovery Agent Card discovery helpers
     * @param discoverySettingsService discovery network settings
     * @param pushTemplateToGateway gateway template synchronisation
     */
    public A2AOutboundTemplateService(DbHandler handler, A2aDiscovery a2aDiscovery,
            A2ADiscoverySettingsService discoverySettingsService, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.a2aDiscovery = a2aDiscovery;
        this.discoverySettingsService = discoverySettingsService;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    private static List<Map.Entry<String, Boolean>> orderById() {
        return List.of(new AbstractMap.SimpleEntry<>("id", false));
    }

    /**
     * Effective reference count: number of agent templates whose effective outbound set covers each template.
     *
     * <p>The A2A access policy is a single-value slot, so each agent template hits at most one policy: an
     * allowlist counts the policy members, a denylist counts every outbound template not excluded by the policy.
     */
    private Map<String, Integer> effectiveReferenceCounts() {
        Map<String, Map.Entry<String, Set<String>>> policyMap = new HashMap<>();
        for (Map<String, Object> policy : handler.listRecords(POLICY_TABLE, Map.of(), LIST_ALL_CAP, 0)) {
            policyMap.put(String.valueOf(policy.get("policy_id")), new AbstractMap.SimpleEntry<>(
                    String.valueOf(policy.get("mode")), new HashSet<>(A2aOutboundTemplate.memberTemplateIds(policy))));
        }
        Set<String> outboundIds = null;
        Map<String, Integer> counts = new HashMap<>();
        int offset = 0;
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(
                    TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(), Map.of(), PAGE_SIZE, offset, orderById());
            for (Map<String, Object> row : rows) {
                Set<Map.Entry<String, String>> pairs = PushTemplateToGateway.slotTemplatePairsFromTemplateRef(
                        TemplateRef.readTemplateRefFromRow(row));
                Set<String> policyIds = new HashSet<>();
                for (Map.Entry<String, String> pair : pairs) {
                    if (TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(pair.getKey())) {
                        policyIds.add(pair.getValue());
                    }
                }
                for (String policyId : policyIds) {
                    Map.Entry<String, Set<String>> spec = policyMap.get(policyId);
                    if (spec == null) {
                        continue;
                    }
                    Set<String> affected;
                    if ("denylist".equals(spec.getKey())) {
                        if (outboundIds == null) {
                            outboundIds = new HashSet<>();
                            for (Map<String, Object> outbound : handler.listRecords(TABLE, Map.of(), LIST_ALL_CAP,
                                    0)) {
                                outboundIds.add(String.valueOf(outbound.get("template_id")));
                            }
                        }
                        affected = new HashSet<>(outboundIds);
                        affected.removeAll(spec.getValue());
                    } else {
                        affected = spec.getValue();
                    }
                    for (String templateId : affected) {
                        counts.merge(templateId, 1, Integer::sum);
                    }
                }
            }
            if (rows.size() < PAGE_SIZE) {
                return counts;
            }
            offset += rows.size();
        }
    }

    private A2AOutboundTemplateOut outWithCounts(Map<String, Object> row) {
        Map<String, Integer> counts = effectiveReferenceCounts();
        return A2aOutboundTemplate.rowToOut(row, counts.getOrDefault(String.valueOf(row.get("template_id")), 0));
    }

    /**
     * Registers an outbound A2A Agent from a discovery candidate.
     *
     * @param body create body
     * @return the created template
     * @throws A2ADiscoveryError {@code AGENT_ALREADY_REGISTERED} when the Agent (or its interface URL) is already
     *     registered, or a discovery error when the candidate is missing/expired
     */
    public A2AOutboundTemplateOut create(A2AOutboundTemplateCreateBody body) {
        DiscoveredCard card = a2aDiscovery.getCandidate(handler, body.discoveryId());
        List<Map<String, Object>> existing = handler.listRecords(TABLE, Map.of(), LIST_ALL_CAP, 0);
        Object cardInterfaceUrl = card.selectedInterface().get("url");
        for (Map<String, Object> row : existing) {
            boolean sameSource = A2aOutboundTemplate.pyEquals(row.get("source_url"), card.sourceUrl())
                    && A2aOutboundTemplate.pyEquals(row.get("card_path"), card.cardPath());
            boolean sameInterface = A2aOutboundTemplate.pyEquals(
                    A2aOutboundTemplate.mapOrEmpty(row.get("selected_interface")).get("url"), cardInterfaceUrl);
            if (sameSource || sameInterface) {
                throw new A2ADiscoveryError(ALREADY_REGISTERED, ALREADY_REGISTERED_MSG);
            }
        }
        Object now = Utils.utcNow();
        Map<String, Object> values = new LinkedHashMap<>(A2aOutboundTemplate.dump(body));
        values.remove("discovery_id");
        Object rawCredential = values.get("credential");
        String credential = A2aOutboundTemplate.truthy(rawCredential) ? String.valueOf(rawCredential).strip() : "";
        values.put("credential", credential.isEmpty() ? null : credential);
        values.put("template_id", Utils.newUuid4());
        values.put("source_url", card.sourceUrl());
        values.put("card_path", card.cardPath());
        values.put("registration_key", A2aOutboundTemplate.registrationKey(card.sourceUrl(), card.cardPath()));
        values.put("agent_card", card.agentCard());
        values.put("card_fingerprint", card.cardFingerprint());
        values.put("selected_interface", card.selectedInterface());
        values.put("card_revision", 1);
        values.put("pending_revision", null);
        values.put("last_checked_at", now);
        values.put("last_error_code", null);
        values.put("last_error_summary", null);
        values.put("created_at", now);
        values.put("updated_at", now);
        Map<String, Object> created;
        try {
            created = handler.create(TABLE, values);
        } catch (DataIntegrityViolationException exc) {
            throw new A2ADiscoveryError(ALREADY_REGISTERED, ALREADY_REGISTERED_MSG, exc);
        }
        a2aDiscovery.deleteCandidate(handler, body.discoveryId());
        pushTemplateToGateway.syncNewA2aOutboundToGateways(handler, String.valueOf(created.get("template_id")));
        return A2aOutboundTemplate.rowToOut(created);
    }

    /**
     * Re-fetches the Agent Card. A critical identity change is parked as {@code pending_revision} for explicit
     * confirmation; otherwise the card is applied (revision bumped when the fingerprint changed) and pushed.
     *
     * @param templateId template id
     * @return the refreshed template or empty when it does not exist
     * @throws A2ADiscoveryError when the fetch fails (the error is recorded on the row first)
     */
    public Optional<A2AOutboundTemplateOut> refresh(String templateId) {
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = found.get();
        Object now = Utils.utcNow();
        DiscoveredCard card;
        try {
            A2ADiscoverySettingsBody settings = discoverySettingsService.get();
            card = a2aDiscovery.fetchAgentCard(
                    String.valueOf(existing.get("source_url")),
                    (String) existing.get("card_path"),
                    settings.allowHttp(),
                    settings.allowPrivateNetwork(),
                    settings.allowPublicHttp());
        } catch (A2ADiscoveryError exc) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("last_checked_at", now);
            failure.put("last_error_code", exc.getCode());
            failure.put("last_error_summary", exc.getSummary());
            failure.put("updated_at", now);
            handler.update(TABLE, Map.of("template_id", templateId), failure);
            throw new A2ADiscoveryError(exc.getCode(), exc.getSummary(), exc);
        }
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("source_url", card.sourceUrl());
        pending.put("card_path", card.cardPath());
        pending.put("card_fingerprint", card.cardFingerprint());
        pending.put("agent_card", card.agentCard());
        pending.put("selected_interface", card.selectedInterface());
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("last_checked_at", now);
        updates.put("last_error_code", null);
        updates.put("last_error_summary", null);
        updates.put("updated_at", now);
        Map<String, Object> oldCard = A2aOutboundTemplate.mapOrEmpty(existing.get("agent_card"));
        Map<String, Object> oldInterface = A2aOutboundTemplate.mapOrEmpty(existing.get("selected_interface"));
        if (!Objects.equals(A2aDiscovery.criticalIdentity(oldCard, oldInterface),
                A2aDiscovery.criticalIdentity(card.agentCard(), card.selectedInterface()))) {
            updates.put("pending_revision", pending);
        } else {
            boolean changed = !A2aOutboundTemplate.pyEquals(card.cardFingerprint(), existing.get("card_fingerprint"));
            updates.put("agent_card", card.agentCard());
            updates.put("card_fingerprint", card.cardFingerprint());
            updates.put("selected_interface", card.selectedInterface());
            updates.put("card_revision", ((Number) existing.get("card_revision")).intValue() + (changed ? 1 : 0));
            updates.put("pending_revision", null);
        }
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), updates);
        if (row.isPresent() && updates.containsKey("agent_card")) {
            pushTemplateToGateway.updateTemplateOnReferencingGateways(
                    handler, KIND, templateId, A2aOutboundTemplate.rowToUpdateSync(row.get()));
        }
        return row.map(this::outWithCounts);
    }

    /**
     * Disables every enabled outbound template whose card or interface URL is blocked by the given discovery
     * network settings, then pushes the disabled rows to the referencing gateways.
     *
     * @param settings new discovery network settings
     * @return number of disabled templates
     */
    public int disableDisallowed(A2ADiscoverySettingsBody settings) {
        List<Map<String, Object>> disabledRows = new ArrayList<>();
        int offset = 0;
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, Map.of(), PAGE_SIZE, offset, orderById());
            for (Map<String, Object> existing : rows) {
                if (!A2aOutboundTemplate.truthy(existing.get("enabled"))) {
                    continue;
                }
                disableIfBlocked(existing, settings).ifPresent(disabledRows::add);
            }
            if (rows.size() < PAGE_SIZE) {
                break;
            }
            offset += rows.size();
        }
        List<RuntimeException> syncErrors = new ArrayList<>();
        for (Map<String, Object> row : disabledRows) {
            try {
                pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND,
                        String.valueOf(row.get("template_id")), A2aOutboundTemplate.rowToUpdateSync(row));
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": keep disabling the remaining affected Agents.
                syncErrors.add(exc);
            }
        }
        if (!syncErrors.isEmpty()) {
            throw syncErrors.get(0);
        }
        return disabledRows.size();
    }

    private Optional<Map<String, Object>> disableIfBlocked(Map<String, Object> existing,
            A2ADiscoverySettingsBody settings) {
        String cardUrl = A2aDiscovery.normalizeUrl(
                String.valueOf(existing.get("source_url")), (String) existing.get("card_path")).get(2);
        Object rawInterfaceUrl = A2aOutboundTemplate.mapOrEmpty(existing.get("selected_interface")).get("url");
        String interfaceUrl = A2aOutboundTemplate.truthy(rawInterfaceUrl) ? String.valueOf(rawInterfaceUrl) : "";
        try {
            for (String url : List.of(cardUrl, interfaceUrl)) {
                a2aDiscovery.validateTarget(url, settings.allowHttp(), settings.allowPrivateNetwork(),
                        settings.allowPublicHttp());
            }
        } catch (A2ADiscoveryError exc) {
            if (!"DISCOVERY_BLOCKED".equals(exc.getCode())) {
                return Optional.empty();
            }
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("enabled", false);
            updates.put("last_error_code", exc.getCode());
            updates.put("last_error_summary", "disabled by discovery network settings");
            updates.put("updated_at", Utils.utcNow());
            return handler.update(TABLE, Map.of("template_id", existing.get("template_id")), updates);
        }
        return Optional.empty();
    }

    /**
     * Accepts or rejects the pending Agent Card revision.
     *
     * @param templateId template id
     * @param accept whether the pending revision is applied
     * @return the updated template or empty when it does not exist
     * @throws IllegalArgumentException when there is no pending revision
     */
    public Optional<A2AOutboundTemplateOut> confirmRevision(String templateId, boolean accept) {
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = found.get();
        if (!(existing.get("pending_revision") instanceof Map<?, ?> pending)) {
            throw new IllegalArgumentException("no pending A2A Agent Card revision");
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("pending_revision", null);
        updates.put("updated_at", Utils.utcNow());
        if (accept) {
            updates.put("source_url", requirePending(pending, "source_url"));
            updates.put("card_path", requirePending(pending, "card_path"));
            updates.put("card_fingerprint", requirePending(pending, "card_fingerprint"));
            updates.put("agent_card", requirePending(pending, "agent_card"));
            updates.put("selected_interface", requirePending(pending, "selected_interface"));
            updates.put("card_revision", ((Number) existing.get("card_revision")).intValue() + 1);
        }
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), updates);
        if (accept && row.isPresent()) {
            pushTemplateToGateway.updateTemplateOnReferencingGateways(
                    handler, KIND, templateId, A2aOutboundTemplate.rowToUpdateSync(row.get()));
        }
        return row.map(this::outWithCounts);
    }

    /** Python {@code pending["key"]}: a missing key raises (KeyError in Python). */
    private static Object requirePending(Map<?, ?> pending, String key) {
        if (!pending.containsKey(key)) {
            throw new IllegalStateException("pending A2A Agent Card revision has no '" + key + "'");
        }
        return pending.get(key);
    }

    /**
     * Reads one outbound template.
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<A2AOutboundTemplateOut> get(String templateId) {
        return handler.get(TABLE, Map.of("template_id", templateId)).map(this::outWithCounts);
    }

    /**
     * Reads one outbound template including its stored credential (edit view).
     *
     * @param templateId template id
     * @return the template or empty
     */
    public Optional<A2AOutboundTemplateEditOut> getForEdit(String templateId) {
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Integer> counts = effectiveReferenceCounts();
        return Optional.of(A2aOutboundTemplate.rowToEditOut(
                row.get(), counts.getOrDefault(String.valueOf(row.get().get("template_id")), 0)));
    }

    /**
     * Lists outbound templates with optional enabled filter, in-process search and sorting.
     *
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listTemplates(A2AOutboundTemplateListQuery query) {
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                A2aOutboundTemplate.ALLOWED_SORT_FIELDS);
        Map<String, Integer> referenceCounts = effectiveReferenceCounts();
        String search = query.search() == null ? "" : query.search().strip();
        int page = query.page();
        int pageSize = query.pageSize();
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> items = new ArrayList<>();
        long total;
        if (!search.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, LIST_ALL_CAP, 0, orderBy);
            for (Map<String, Object> row : rows) {
                if (A2aOutboundTemplate.matchesSearch(row, search)) {
                    items.add(dumpWithCount(row, referenceCounts));
                }
            }
            total = items.size();
            items = new ArrayList<>(items.subList(Math.min(offset, items.size()),
                    Math.min(offset + pageSize, items.size())));
        } else {
            List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, pageSize, offset, orderBy);
            for (Map<String, Object> row : rows) {
                items.add(dumpWithCount(row, referenceCounts));
            }
            total = handler.countRecords(TABLE, filters);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    private static Map<String, Object> dumpWithCount(Map<String, Object> row, Map<String, Integer> counts) {
        return A2aOutboundTemplate.dump(A2aOutboundTemplate.rowToOut(
                row, counts.getOrDefault(String.valueOf(row.get("template_id")), 0)));
    }

    /**
     * Updates an outbound template from a typed body (only the fields set in the request).
     *
     * @param templateId template id
     * @param body update body
     * @return the updated template or empty when it does not exist
     */
    public Optional<A2AOutboundTemplateOut> update(String templateId, A2AOutboundTemplateUpdateBody body) {
        return update(templateId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates an outbound template (Python {@code body.model_dump(exclude_unset=True)} semantics).
     *
     * @param templateId template id
     * @param fieldsSet fields explicitly set in the request (snake_case keys, explicit nulls kept)
     * @return the updated template or empty when it does not exist
     */
    public Optional<A2AOutboundTemplateOut> update(String templateId, Map<String, Object> fieldsSet) {
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("template_id", templateId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> updates = new LinkedHashMap<>(fieldsSet);
        Object rawClear = updates.remove("clear_credential");
        boolean clearCredential = A2aOutboundTemplate.truthy(rawClear);
        String credentialOperation = "keep";
        if (updates.containsKey("credential")) {
            Object rawCredential = updates.remove("credential");
            String credential = A2aOutboundTemplate.truthy(rawCredential)
                    ? String.valueOf(rawCredential).strip() : "";
            if (!credential.isEmpty()) {
                updates.put("credential", credential);
                credentialOperation = "replace";
            }
        }
        if (clearCredential) {
            updates.put("credential", null);
            credentialOperation = "clear";
        }
        if (updates.isEmpty()) {
            return Optional.of(outWithCounts(found.get()));
        }
        updates.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(TABLE, Map.of("template_id", templateId), updates);
        if (row.isPresent()) {
            pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND, templateId,
                    A2aOutboundTemplate.rowToUpdateSync(row.get(), credentialOperation));
        }
        return row.map(this::outWithCounts);
    }

    /**
     * Deletes an outbound template unless an access policy still lists it; referencing gateways are told first.
     *
     * @param templateId template id
     * @return whether a row was deleted
     * @throws IllegalArgumentException when an access policy references the template
     */
    public boolean delete(String templateId) {
        if (handler.get(TABLE, Map.of("template_id", templateId)).isEmpty()) {
            return false;
        }
        int offset = 0;
        while (true) {
            List<Map<String, Object>> policies = handler.listRecords(POLICY_TABLE, Map.of(), PAGE_SIZE, offset,
                    orderById());
            for (Map<String, Object> policy : policies) {
                if (A2aOutboundTemplate.memberTemplateIds(policy).contains(templateId)) {
                    throw new IllegalArgumentException("a2a outbound template is referenced by an access policy");
                }
            }
            if (policies.size() < PAGE_SIZE) {
                break;
            }
            offset += policies.size();
        }
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, KIND, templateId);
        return handler.delete(TABLE, Map.of("template_id", templateId));
    }
}
