/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.TemplateRef;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.JidTemplateRefModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Port of manager_server/core/template/push_template_to_gateway.py.
 *
 * <p>Pushes every kind of template to the Gateways that need it, following the template references of the Agent
 * resources bound on each instance. Pure helpers (reference parsing, constants) are static; everything that touches
 * the database or a Gateway is an instance method. The database handler is passed explicitly, as in Python.
 *
 * @since 2026-12-18
 */
@Service
public class PushTemplateToGateway {
    /** Kind key of Agent templates (referenced via {@code instance_agent_resource.ref_template_id}). */
    public static final String AGENT_TEMPLATES_KIND = "agent_templates";

    /** Kind specs in push order: ordinary templates first, then agent templates. */
    public static final Map<String, TemplateKindSpec> TEMPLATE_KIND_SPECS = buildKindSpecs();

    /**
     * Ordinary templates first, agent last: a full sync lands nested dependencies before the agent templates
     * themselves.
     */
    public static final List<String> TEMPLATE_KIND_ORDER = List.copyOf(TEMPLATE_KIND_SPECS.keySet());

    /** {@link #TEMPLATE_KIND_ORDER} without the agent kind. */
    public static final List<String> ORDINARY_TEMPLATE_KIND_ORDER = TEMPLATE_KIND_ORDER.stream()
            .filter(kind -> !AGENT_TEMPLATES_KIND.equals(kind))
            .collect(Collectors.toUnmodifiableList());

    private static final Logger LOG = LoggerFactory.getLogger(PushTemplateToGateway.class);

    private static final int LIST_ALL_CAP = 10_000;

    private static final Pattern OR_SPLIT_PATTERN = Pattern.compile("\\s+or\\s+", Pattern.CASE_INSENSITIVE);

    private static final Pattern MAPPING_DIM_PATTERN = Pattern.compile("^\\$\\{(user|group)::([^}]+)}$",
            Pattern.CASE_INSENSITIVE);

    private static final String JID_TEMPLATE_REF_TABLE = JidTemplateRefModels.JID_TEMPLATE_REF_TABLE_DEF.tableName();

    private static final String A2A_OUTBOUND_PROJECTION_SLOT = "a2a_outbound_projection";

    private static final String A2A_OUTBOUND_KIND = "a2a_outbound_templates";

    private static final String A2A_ACCESS_POLICIES_KIND = "a2a_access_policies";

    private static final String REACT_TEMPLATES_KIND = "react_templates";

    private static final Set<String> INDEXED_TEMPLATE_REF_SLOTS = ORDINARY_TEMPLATE_KIND_ORDER.stream()
            .flatMap(kind -> TEMPLATE_KIND_SPECS.get(kind).slotKeys().stream())
            .collect(Collectors.toUnmodifiableSet());

    private static final Map<String, String> TEMPLATE_HTTP_PATHS = buildHttpPaths();

    private static final Set<String> PUSH_DROP_KEYS = Set.of("id", "created_at", "updated_at", "cluster_id");

    private static final Map<String, Set<String>> PUSH_KIND_DROP_KEYS = Map.of(
            "expert_package_templates", Set.of("revision"));

    private static final List<String> SYNC_DROP_KEYS = List.of("id", "created_at", "updated_at", "reference_count");

    /** Page size of the Agent template reference scan (template_ref reference counts). */
    private static final int AGENT_REF_SCAN_PAGE_SIZE = 500;

    private static final Comparator<Map.Entry<String, String>> PAIR_ORDER =
            Map.Entry.<String, String>comparingByKey().thenComparing(Map.Entry.comparingByValue());

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final Client client;

    private final Endpoint endpoint;

    private final ObjectMapper objectMapper;

    private final Clock clock;

    private final Map<String, Function<Map<String, Object>, Map<String, Object>>> rowToSyncByKind;

    /**
     * Creates the service.
     *
     * @param client Gateway config push client
     * @param endpoint Gateway endpoint resolver
     * @param objectMapper application object mapper (snake_case)
     * @param clock clock used for {@code created_at}/{@code updated_at}
     */
    public PushTemplateToGateway(Client client, Endpoint endpoint, ObjectMapper objectMapper, Clock clock) {
        this.client = client;
        this.endpoint = endpoint;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.rowToSyncByKind = buildRowToSync();
    }

    private static Map<String, TemplateKindSpec> buildKindSpecs() {
        Map<String, TemplateKindSpec> specs = new LinkedHashMap<>();
        specs.put(A2A_OUTBOUND_KIND, new TemplateKindSpec(A2A_OUTBOUND_KIND,
                TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName(), Set.of()));
        specs.put(A2A_ACCESS_POLICIES_KIND, new TemplateKindSpec(A2A_ACCESS_POLICIES_KIND,
                TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT), "policy_id"));
        specs.put("model_templates", new TemplateKindSpec("model_templates",
                TemplateModels.MODEL_TEMPLATE_TABLE_DEF.tableName(),
                Set.copyOf(TemplateSlotSchemas.MODEL_TEMPLATE_SLOTS)));
        specs.put("embedding_templates", new TemplateKindSpec("embedding_templates",
                TemplateModels.EMBEDDING_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.EMBEDDING_MODEL_SLOT)));
        specs.put("skill_prebuilt_templates", new TemplateKindSpec("skill_prebuilt_templates",
                TemplateModels.SKILL_PREBUILT_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.SKILL_PREBUILT_SLOT)));
        specs.put("expert_package_templates", new TemplateKindSpec("expert_package_templates",
                TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.EXPERT_PACKAGE_SLOT)));
        specs.put("permissions_templates", new TemplateKindSpec("permissions_templates",
                TemplateModels.PERMISSIONS_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.PERMISSIONS_SLOT)));
        specs.put("execution_guard_templates", new TemplateKindSpec("execution_guard_templates",
                TemplateModels.EXECUTION_GUARD_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.EXECUTION_GUARD_SLOT)));
        specs.put("advanced_config_templates", new TemplateKindSpec("advanced_config_templates",
                TemplateModels.ADVANCED_CONFIG_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.ADVANCED_CONFIG_SLOT)));
        specs.put("a2ui_templates", new TemplateKindSpec("a2ui_templates",
                TemplateModels.A2UI_TEMPLATE_TABLE_DEF.tableName(), Set.of(TemplateSlotSchemas.A2UI_SLOT)));
        specs.put("recommendation_templates", new TemplateKindSpec("recommendation_templates",
                TemplateModels.RECOMMENDATION_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.RECOMMENDATION_SLOT)));
        specs.put(REACT_TEMPLATES_KIND, new TemplateKindSpec(REACT_TEMPLATES_KIND,
                TemplateModels.REACT_TEMPLATE_TABLE_DEF.tableName(), Set.of(TemplateSlotSchemas.REACT_SLOT)));
        specs.put("extension_config_templates", new TemplateKindSpec("extension_config_templates",
                TemplateModels.EXTENSION_CONFIG_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.EXTENSION_CONFIG_SLOT)));
        specs.put("mcp_templates", new TemplateKindSpec("mcp_templates",
                TemplateModels.MCP_TEMPLATE_TABLE_DEF.tableName(), Set.of(TemplateSlotSchemas.MCP_SLOT)));
        specs.put("source_config_templates", new TemplateKindSpec("source_config_templates",
                TemplateModels.SOURCE_CONFIG_TEMPLATE_TABLE_DEF.tableName(),
                Set.of(TemplateSlotSchemas.SOURCE_CONFIG_SLOT)));
        // Agent templates: referenced by instance_agent_resource.ref_template_id, not via a jid_template_ref slot.
        specs.put(AGENT_TEMPLATES_KIND, new TemplateKindSpec(AGENT_TEMPLATES_KIND,
                TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(), Set.of()));
        return Collections.unmodifiableMap(specs);
    }

    private static Map<String, String> buildHttpPaths() {
        Map<String, String> paths = new LinkedHashMap<>();
        paths.put(A2A_OUTBOUND_KIND, "/api/v1/a2a-outbound-templates");
        paths.put(A2A_ACCESS_POLICIES_KIND, "/api/v1/a2a-access-policies");
        paths.put("model_templates", "/api/v1/model-templates");
        paths.put("embedding_templates", "/api/v1/embedding-templates");
        paths.put("extension_config_templates", "/api/v1/extension-config-templates");
        paths.put("skill_prebuilt_templates", "/api/v1/skill-prebuilt-templates");
        paths.put("expert_package_templates", "/api/v1/expert-package-templates");
        paths.put("permissions_templates", "/api/v1/permissions-templates");
        paths.put("execution_guard_templates", "/api/v1/execution-guard-templates");
        paths.put("advanced_config_templates", "/api/v1/advanced-config-templates");
        paths.put("a2ui_templates", "/api/v1/a2ui-templates");
        paths.put("recommendation_templates", "/api/v1/recommendation-templates");
        paths.put(REACT_TEMPLATES_KIND, "/api/v1/react-templates");
        paths.put("mcp_templates", "/api/v1/mcp-templates");
        paths.put("source_config_templates", "/api/v1/source-config-templates");
        paths.put(AGENT_TEMPLATES_KIND, "/api/v1/agent-templates");
        return Collections.unmodifiableMap(paths);
    }

    /**
     * Replaces Python's {@code importlib} lookup of {@code row_to_sync}/{@code row_to_out} per kind module
     * ({@code _ROW_TO_OUT_MODULES} + {@code _resolve_row_to_sync}): modules with a custom {@code row_to_sync} use it,
     * the others dump {@code row_to_out} and drop the bookkeeping keys.
     */
    private Map<String, Function<Map<String, Object>, Map<String, Object>>> buildRowToSync() {
        Map<String, Function<Map<String, Object>, Map<String, Object>>> fns = new HashMap<>();
        fns.put(A2A_OUTBOUND_KIND, A2aOutboundTemplate::rowToSync);
        fns.put(A2A_ACCESS_POLICIES_KIND, A2aAccessPolicyTemplate::rowToSync);
        fns.put("model_templates", viaRowToOut(row -> ModelTemplate.rowToOut(row, 0)));
        fns.put("embedding_templates", viaRowToOut(row -> EmbeddingTemplate.rowToOut(row, 0)));
        fns.put("skill_prebuilt_templates", viaRowToOut(row -> SkillPrebuiltTemplate.rowToOut(row, 0)));
        fns.put("expert_package_templates", viaRowToOut(row -> ExpertPackageTemplate.rowToOut(row, 0)));
        fns.put("permissions_templates", viaRowToOut(row -> PermissionsTemplate.rowToOut(row, 0)));
        fns.put("execution_guard_templates", viaRowToOut(row -> ExecutionGuardTemplate.rowToOut(row, 0)));
        fns.put("advanced_config_templates", viaRowToOut(row -> AdvancedConfigTemplate.rowToOut(row, 0)));
        fns.put("a2ui_templates", viaRowToOut(row -> A2uiTemplate.rowToOut(row, 0)));
        fns.put("recommendation_templates", viaRowToOut(row -> RecommendationTemplate.rowToOut(row, 0)));
        fns.put(REACT_TEMPLATES_KIND, viaRowToOut(row -> ReactTemplate.rowToOut(row, 0)));
        fns.put("extension_config_templates", viaRowToOut(row -> ExtensionConfigTemplate.rowToOut(row, 0)));
        fns.put("mcp_templates", viaRowToOut(row -> McpTemplate.rowToOut(row, 0)));
        fns.put("source_config_templates", viaRowToOut(row -> SourceConfigTemplate.rowToOut(row, 0)));
        fns.put(AGENT_TEMPLATES_KIND, AgentTemplate::rowToSync);
        return fns;
    }

    private Function<Map<String, Object>, Map<String, Object>> viaRowToOut(
            Function<Map<String, Object>, Object> rowToOut) {
        return row -> rowToSyncPayload(row, rowToOut);
    }

    private Map<String, Object> rowToSyncPayload(Map<String, Object> row,
            Function<Map<String, Object>, Object> rowToOut) {
        Object out = rowToOut.apply(row);
        Map<String, Object> data = new LinkedHashMap<>(objectMapper.convertValue(out, MAP_TYPE));
        for (String key : SYNC_DROP_KEYS) {
            data.remove(key);
        }
        return data;
    }

    // ------------------------------------------------------------------ pure helpers

    private Set<String> idSet(Object value) {
        Object parsed = value;
        if (parsed instanceof String) {
            try {
                parsed = objectMapper.readValue((String) parsed, Object.class);
            } catch (JsonProcessingException exc) {
                LOG.debug("member_template_ids is not valid JSON: {}", exc.getMessage());
                return new HashSet<>();
            }
        }
        if (!(parsed instanceof List)) {
            return new HashSet<>();
        }
        Set<String> out = new HashSet<>();
        for (Object item : (List<?>) parsed) {
            if (isTruthy(item)) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /** Python {@code str(value or "").strip()}. */
    private static String strip(Object value) {
        if (!isTruthy(value)) {
            return "";
        }
        return String.valueOf(value).strip();
    }

    /** Python {@code str(getattr(row, key, "") or "").strip()}. */
    private static String field(Map<String, Object> row, String key) {
        return strip(row.get(key));
    }

    /** Python {@code str(getattr(row, key, ""))} (no stripping). */
    private static String rawField(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /** Python {@code int(getattr(row, key, 0) or 0)}. */
    private static int intField(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        if (value instanceof String && !((String) value).isBlank()) {
            return Integer.parseInt(((String) value).strip());
        }
        return 0;
    }

    private static Map.Entry<String, String> pair(String slot, String templateId) {
        return Map.entry(slot, templateId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return new LinkedHashMap<>();
    }

    private static String pyRepr(String value) {
        return value == null ? "None" : "'" + value + "'";
    }

    private static String normalizeKind(String kind) {
        String normalized = strip(kind);
        if (!TEMPLATE_KIND_SPECS.containsKey(normalized)) {
            String expected = new TreeSet<>(TEMPLATE_KIND_SPECS.keySet()).stream()
                    .map(PushTemplateToGateway::pyRepr)
                    .collect(Collectors.joining(", ", "[", "]"));
            throw new IllegalArgumentException(
                    "unknown template kind " + pyRepr(kind) + "; expected one of " + expected);
        }
        return normalized;
    }

    private static String templateBasePath(String kind) {
        return TEMPLATE_HTTP_PATHS.get(normalizeKind(kind));
    }

    private static Map<String, Object> cleanTemplate(Map<String, Object> template, String kind) {
        Set<String> kindDrop = PUSH_KIND_DROP_KEYS.getOrDefault(normalizeKind(kind), Set.of());
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : template.entrySet()) {
            if (!PUSH_DROP_KEYS.contains(entry.getKey()) && !kindDrop.contains(entry.getKey())) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    /**
     * Extracts the literal {@code template_id}s of one raw {@code template_ref} string (including the right-hand
     * fallbacks of {@code or}); runtime mapping segments such as {@code ${user::...}} are ignored.
     *
     * @param ref raw reference string
     * @return literal template ids
     */
    public static Set<String> extractLiteralTemplateIdsFromRef(String ref) {
        String text = strip(ref);
        if (text.isEmpty()) {
            return new LinkedHashSet<>();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String rawPart : OR_SPLIT_PATTERN.split(text, -1)) {
            String part = rawPart.strip();
            if (part.isEmpty()) {
                continue;
            }
            if (MAPPING_DIM_PATTERN.matcher(part).matches() || part.startsWith("${")) {
                continue;
            }
            out.add(part);
        }
        return out;
    }

    /**
     * Returns the {@code (slot, template_id)} pairs contributed by one {@code template_ref} (each pair counted at
     * most once per reference).
     *
     * @param templateRef raw {@code template_ref} value (JSON object), may be null
     * @return set of (slot, template_id) entries
     */
    public static Set<Map.Entry<String, String>> slotTemplatePairsFromTemplateRef(Object templateRef) {
        Map<String, List<String>> refs = isTruthy(templateRef)
                ? TemplateRef.normalizeTemplateRef(templateRef)
                : Map.of();
        Set<Map.Entry<String, String>> out = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : refs.entrySet()) {
            String slotName = strip(entry.getKey());
            if (slotName.isEmpty()) {
                continue;
            }
            for (String raw : entry.getValue()) {
                for (String tid : extractLiteralTemplateIdsFromRef(String.valueOf(raw))) {
                    out.add(pair(slotName, tid));
                }
            }
        }
        return out;
    }

    /**
     * Extracts the {@code template_id}s a {@code template_ref} may reference under the given slots.
     *
     * @param templateRef raw {@code template_ref} value
     * @param slotKeys slots to keep; null means all slots
     * @return template ids
     */
    public static Set<String> extractTemplateIdsFromTemplateRef(Object templateRef, Set<String> slotKeys) {
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : slotTemplatePairsFromTemplateRef(templateRef)) {
            if (slotKeys == null || slotKeys.contains(entry.getKey())) {
                out.add(entry.getValue());
            }
        }
        return out;
    }

    /**
     * Extracts the {@code template_id}s referenced under any slot.
     *
     * @param templateRef raw {@code template_ref} value
     * @return template ids
     */
    public static Set<String> extractTemplateIdsFromTemplateRef(Object templateRef) {
        return extractTemplateIdsFromTemplateRef(templateRef, null);
    }

    // ------------------------------------------------------------------ gateway transport

    private Map<String, Object> createTemplateOnGateway(String clusterId, String kind, Map<String, Object> template) {
        String section = normalizeKind(kind);
        Map<String, Object> payload = cleanTemplate(template, section);
        if (A2A_OUTBOUND_KIND.equals(section) || A2A_ACCESS_POLICIES_KIND.equals(section)) {
            payload.put("updated_at", template.get("updated_at"));
        }
        return client.gatewayRequest(clusterId, "POST", templateBasePath(section), payload);
    }

    private Map<String, Object> updateTemplateOnGateway(String clusterId, String kind, String templateId,
            Map<String, Object> updates) {
        String section = normalizeKind(kind);
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            throw new IllegalArgumentException("template_id is required");
        }
        return client.gatewayRequest(clusterId, "PATCH", templateBasePath(section) + "/" + tid,
                new LinkedHashMap<>(updates));
    }

    private Map<String, Object> deleteTemplateOnGateway(String clusterId, String kind, String templateId) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            throw new IllegalArgumentException("template_id is required");
        }
        return client.gatewayRequest(clusterId, "DELETE", templateBasePath(kind) + "/" + tid,
                new LinkedHashMap<>());
    }

    private Map<String, Object> syncTemplatesOnGateway(String clusterId, String kind,
            List<Map<String, Object>> templates) {
        String section = normalizeKind(kind);
        Map<String, Object> last = null;
        for (Map<String, Object> tmpl : templates) {
            if (tmpl == null) {
                continue;
            }
            last = createTemplateOnGateway(clusterId, section, tmpl);
        }
        if (last == null || last.isEmpty()) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("success_flag", true);
            fallback.put("result", new LinkedHashMap<>(Map.of("synced", 0)));
            fallback.put("transport", "http");
            return fallback;
        }
        return last;
    }

    // ------------------------------------------------------------------ reference counting

    /**
     * Each Agent template contributes one set of slot references from its {@code agent_template.template_ref}.
     *
     * <p>The counting unit is the <b>Agent template</b>, consistent with the incremental path
     * {@link #applySlotPairDelta}: the same template bound to several Agent resources of this instance counts once.
     * Otherwise a rebuild would write the resource count as {@code ref_count}, later deleting resources one by one
     * would only subtract 1 each time, and the residual count would make the referenced template undeletable.
     */
    private Map<Map.Entry<String, String>, Integer> countSlotPairsFromAgentResources(DbHandler handler,
            String clusterId) {
        Map<Map.Entry<String, String>, Integer> counter = new HashMap<>();
        List<Map<String, Object>> rows = handler.listRecords(
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(),
                Map.of("cluster_id", clusterId), LIST_ALL_CAP, 0);
        Set<String> seenTemplates = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String templateId = field(row, "ref_template_id");
            if (templateId.isEmpty() || !seenTemplates.add(templateId)) {
                continue;
            }
            Optional<Map<String, Object>> tplRow = handler.get(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(),
                    Map.of("template_id", templateId));
            if (tplRow.isEmpty()) {
                continue;
            }
            for (Map.Entry<String, String> p
                    : slotTemplatePairsFromTemplateRef(TemplateRef.readTemplateRefFromRow(tplRow.get()))) {
                counter.merge(p, 1, Integer::sum);
            }
        }
        return counter;
    }

    /** Each {@code resource_id} contributes one {@code service_config} reference to its {@code ref_template_id}. */
    private Map<Map.Entry<String, String>, Integer> countSlotPairsFromServiceResources(DbHandler handler,
            String clusterId) {
        Map<Map.Entry<String, String>, Integer> counter = new HashMap<>();
        List<Map<String, Object>> rows = handler.listRecords(
                InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName(),
                Map.of("cluster_id", clusterId), LIST_ALL_CAP, 0);
        Set<Map.Entry<String, String>> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String templateId = field(row, "ref_template_id");
            String resourceId = field(row, "resource_id");
            if (templateId.isEmpty() || resourceId.isEmpty()) {
                continue;
            }
            if (!seen.add(pair(templateId, resourceId))) {
                continue;
            }
            counter.merge(pair(TemplateSlotSchemas.SERVICE_CONFIG_SLOT, templateId), 1, Integer::sum);
        }
        return counter;
    }

    /** Merges Gateway ordinary template references and Runtime service config references (same table). */
    private Map<Map.Entry<String, String>, Integer> countSlotPairsForGateway(DbHandler handler, String clusterId) {
        Map<Map.Entry<String, String>, Integer> counter = countSlotPairsFromAgentResources(handler, clusterId);
        countSlotPairsFromServiceResources(handler, clusterId).forEach((k, v) -> counter.merge(k, v, Integer::sum));
        return counter;
    }

    private Set<Map.Entry<String, String>> slotPairsForGateway(DbHandler handler, String clusterId,
            Set<String> slotKeys) {
        Set<Map.Entry<String, String>> out = new HashSet<>();
        for (Map.Entry<String, String> p : countSlotPairsForGateway(handler, clusterId).keySet()) {
            if (slotKeys.contains(p.getKey())) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * Collects the {@code template_id}s of one kind that a Gateway needs.
     *
     * <p>Ordinary templates: extracted from the {@code agent_template.template_ref} bound by the Agent resources.
     * Agent templates: extracted from {@code instance_agent_resource.ref_template_id}.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param kind template kind
     * @return template ids
     */
    public Set<String> collectReferencedTemplateIdsForGateway(DbHandler handler, String clusterId, String kind) {
        String jid = strip(clusterId);
        if (jid.isEmpty()) {
            return new HashSet<>();
        }
        String normalized = normalizeKind(kind);
        if (AGENT_TEMPLATES_KIND.equals(normalized)) {
            return agentTemplateIdsBoundOnGateway(handler, jid);
        }
        if (A2A_OUTBOUND_KIND.equals(normalized)) {
            Set<String> policyIds = collectReferencedTemplateIdsForGateway(handler, jid, A2A_ACCESS_POLICIES_KIND);
            return desiredA2aOutboundIds(handler, policyIds);
        }
        TemplateKindSpec spec = TEMPLATE_KIND_SPECS.get(normalized);
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, String> p : slotPairsForGateway(handler, jid, spec.slotKeys())) {
            out.add(p.getValue());
        }
        return out;
    }

    private Set<String> agentTemplateIdsBoundOnGateway(DbHandler handler, String clusterId) {
        List<Map<String, Object>> rows = handler.listRecords(
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(),
                Map.of("cluster_id", clusterId), LIST_ALL_CAP, 0);
        Set<String> out = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String tid = field(row, "ref_template_id");
            if (!tid.isEmpty()) {
                out.add(tid);
            }
        }
        return out;
    }

    private Set<String> clusterIdsBindingAgentTemplate(DbHandler handler, String templateId) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return new HashSet<>();
        }
        List<Map<String, Object>> rows = handler.listRecords(
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(),
                Map.of("ref_template_id", tid), LIST_ALL_CAP, 0);
        Set<String> out = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String jid = field(row, "cluster_id");
            if (!jid.isEmpty()) {
                out.add(jid);
            }
        }
        return out;
    }

    /** Counts the distinct {@code (cluster_id, resource_id)} pairs bound to the given agent template. */
    private int countAgentTemplateResourceReferences(DbHandler handler, String templateId) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return 0;
        }
        List<Map<String, Object>> rows = handler.listRecords(
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(),
                Map.of("ref_template_id", tid), LIST_ALL_CAP, 0);
        Set<Map.Entry<String, String>> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String jid = field(row, "cluster_id");
            String rid = field(row, "resource_id");
            if (!jid.isEmpty() && !rid.isEmpty()) {
                seen.add(pair(jid, rid));
            }
        }
        return seen.size();
    }

    /**
     * Port of the {@code (template_id, slot_keys, use_jid_template_ref_index)} tuple returned by
     * {@code _resolve_template_ref_lookup} in manager_server/core/template/push_template_to_gateway.py.
     */
    private record TemplateRefLookup(String templateId, Set<String> slotKeys, boolean useIndex) {
    }

    /**
     * Port of the {@code (jids, count)} tuple returned by {@code _scan_agent_resource_references_for_template} in
     * manager_server/core/template/push_template_to_gateway.py.
     */
    private record ScanResult(Set<String> jids, int count) {
    }

    /**
     * Port of the {@code (payloads, skipped)} tuple returned by {@code _build_sync_payloads} in
     * manager_server/core/template/push_template_to_gateway.py.
     */
    private record SyncPayloads(List<Map<String, Object>> payloads, Map<String, String> skipped) {
    }

    /**
     * Port of the {@code (tid, kind, payload)} action tuple of {@code _apply_slot_pair_delta} in
     * manager_server/core/template/push_template_to_gateway.py; a null payload means delete.
     */
    private record SlotDeltaAction(String templateId, String kind, Map<String, Object> payload) {
    }

    /** Resolves the template reference lookup context. */
    private Optional<TemplateRefLookup> resolveTemplateRefLookup(DbHandler handler, String templateId, String kind) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return Optional.empty();
        }
        String normalized = normalizeKind(kind);
        if (AGENT_TEMPLATES_KIND.equals(normalized)) {
            // Agent templates are not in jid_template_ref; references only live in instance_agent_resource.
            return Optional.of(new TemplateRefLookup(tid, Set.of(), false));
        }
        TemplateKindSpec spec = TEMPLATE_KIND_SPECS.get(normalized);
        boolean indexed = handler.countRecords(JID_TEMPLATE_REF_TABLE, Map.of("template_id", tid)) > 0;
        return Optional.of(new TemplateRefLookup(tid, spec.slotKeys(), indexed));
    }

    /**
     * Lists the active {@code jid_template_ref} rows of a {@code template_id} under the given slots.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param slotKeys slots to keep
     * @return rows with {@code ref_count > 0}
     */
    public List<Map<String, Object>> listActiveJidTemplateRefRows(DbHandler handler, String templateId,
            Set<String> slotKeys) {
        List<Map<String, Object>> rows = handler.listRecords(JID_TEMPLATE_REF_TABLE,
                Map.of("template_id", templateId), LIST_ALL_CAP, 0);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String slot = field(row, "slot");
            if (!slotKeys.contains(slot)) {
                continue;
            }
            if (intField(row, "ref_count") <= 0) {
                continue;
            }
            matched.add(row);
        }
        return matched;
    }

    /** Scans Agent resource references (fallback when the index is not built yet). */
    private ScanResult scanAgentResourceReferencesForTemplate(DbHandler handler, String templateId,
            Set<String> slotKeys) {
        Set<String> jids = new HashSet<>();
        int count = 0;
        List<Map<String, Object>> resourceRows = handler.listRecords(
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(), Map.of(), LIST_ALL_CAP, 0);
        Set<List<String>> seen = new HashSet<>();
        for (Map<String, Object> row : resourceRows) {
            String refTemplateId = field(row, "ref_template_id");
            String resourceId = field(row, "resource_id");
            String jid = field(row, "cluster_id");
            if (refTemplateId.isEmpty() || resourceId.isEmpty() || jid.isEmpty()) {
                continue;
            }
            if (!seen.add(List.of(jid, refTemplateId, resourceId))) {
                continue;
            }
            Optional<Map<String, Object>> tplRow = handler.get(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(),
                    Map.of("template_id", refTemplateId));
            if (tplRow.isEmpty()) {
                continue;
            }
            if (!extractTemplateIdsFromTemplateRef(TemplateRef.readTemplateRefFromRow(tplRow.get()), slotKeys)
                    .contains(templateId)) {
                continue;
            }
            count += 1;
            jids.add(jid);
        }
        return new ScanResult(jids, count);
    }

    /**
     * Finds every {@code cluster_id} that references the given {@code template_id}.
     *
     * <p>Ordinary templates: {@code jid_template_ref} or a scan of the Agent resources' {@code template_ref}.
     * Agent templates: {@code instance_agent_resource.ref_template_id}.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param kind template kind
     * @return cluster ids
     */
    public Set<String> collectReferencedClusterIdsForTemplate(DbHandler handler, String templateId, String kind) {
        String normalized = normalizeKind(kind);
        if (AGENT_TEMPLATES_KIND.equals(normalized)) {
            return clusterIdsBindingAgentTemplate(handler, templateId);
        }
        if (A2A_OUTBOUND_KIND.equals(normalized)) {
            Set<String> out = new HashSet<>();
            for (Map<String, Object> row
                    : listActiveJidTemplateRefRows(handler, templateId, Set.of(A2A_OUTBOUND_PROJECTION_SLOT))) {
                if (isTruthy(row.get("cluster_id"))) {
                    out.add(rawField(row, "cluster_id"));
                }
            }
            return out;
        }
        Optional<TemplateRefLookup> lookup = resolveTemplateRefLookup(handler, templateId, normalized);
        if (lookup.isEmpty()) {
            return new HashSet<>();
        }
        TemplateRefLookup ctx = lookup.get();
        if (ctx.useIndex()) {
            Set<String> jids = new HashSet<>();
            for (Map<String, Object> row : listActiveJidTemplateRefRows(handler, ctx.templateId(), ctx.slotKeys())) {
                String jid = field(row, "cluster_id");
                if (!jid.isEmpty()) {
                    jids.add(jid);
                }
            }
            return jids;
        }
        return scanAgentResourceReferencesForTemplate(handler, ctx.templateId(), ctx.slotKeys()).jids();
    }

    /** Instances that reported a {@code gateway_endpoint} (HTTP reachable targets). */
    private Set<String> reachableGatewayClusterIds(DbHandler handler) {
        return new HashSet<>(endpoint.listReachableClusterIds(handler));
    }

    /** Gateways that reference the template and have reported an endpoint, sorted. */
    private List<String> referencingReachableJids(DbHandler handler, String kind, String templateId) {
        String normalized = normalizeKind(kind);
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> jids = collectReferencedClusterIdsForTemplate(handler, tid, normalized);
        Set<String> reachable = reachableGatewayClusterIds(handler);
        return jids.stream().filter(reachable::contains).sorted().collect(Collectors.toList());
    }

    /**
     * Counts by how many Agent templates' {@code template_ref} each {@code template_id} is referenced.
     *
     * <p>Literal references (including the right-hand fallbacks of {@code or}, ignoring the
     * {@code ${user/group/bot::}} runtime mapping segments); {@code slotKeys} limits the slots, null means all
     * slots; one Agent template counts each id at most once. Used by every template config page to display the
     * "referenced by" count (clicking jumps to the Agent template list).
     *
     * @param handler DB handler
     * @param slotKeys slots to consider, null for all
     * @return template id to count
     */
    public Map<String, Integer> countAgentTemplateReferenceCounts(DbHandler handler, Set<String> slotKeys) {
        Map<String, Integer> counts = new HashMap<>();
        int offset = 0;
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(),
                    Map.of(), AGENT_REF_SCAN_PAGE_SIZE, offset, List.of(Map.entry("id", false)));
            for (Map<String, Object> row : rows) {
                Set<String> tids = new HashSet<>();
                for (Map.Entry<String, String> p
                        : slotTemplatePairsFromTemplateRef(TemplateRef.readTemplateRefFromRow(row))) {
                    if (slotKeys == null || slotKeys.contains(p.getKey())) {
                        tids.add(p.getValue());
                    }
                }
                for (String tid : tids) {
                    counts.merge(tid, 1, Integer::sum);
                }
            }
            if (rows.size() < AGENT_REF_SCAN_PAGE_SIZE) {
                return counts;
            }
            offset += rows.size();
        }
    }

    /**
     * Counts references over all slots.
     *
     * @param handler DB handler
     * @return template id to count
     */
    public Map<String, Integer> countAgentTemplateReferenceCounts(DbHandler handler) {
        return countAgentTemplateReferenceCounts(handler, null);
    }

    // ------------------------------------------------------------------ payload building

    /**
     * Builds the sync payloads, returning {@code (payloads, skipped)}.
     *
     * <p>{@code skipped} records {@code template_id -> error message} for templates skipped because their react
     * body models could not be resolved; callers decide whether to raise or to record it in the sync result, so the
     * Gateway never misses a template while the call reports success.
     */
    private SyncPayloads buildSyncPayloads(DbHandler handler, String kind, Set<String> templateIds) {
        String normalized = normalizeKind(kind);
        TemplateKindSpec spec = TEMPLATE_KIND_SPECS.get(normalized);
        Function<Map<String, Object>, Map<String, Object>> rowToSync = rowToSyncByKind.get(normalized);
        List<Map<String, Object>> templates = new ArrayList<>();
        Map<String, String> skipped = new LinkedHashMap<>();
        for (String templateId : new TreeSet<>(templateIds)) {
            Optional<Map<String, Object>> found = handler.get(spec.tableName(), Map.of(spec.idField(), templateId));
            if (found.isEmpty()) {
                continue;
            }
            Map<String, Object> row = found.get();
            Map<String, Object> payload = new LinkedHashMap<>(rowToSync.apply(row));
            if (A2A_OUTBOUND_KIND.equals(normalized)) {
                payload = withA2aNetworkPolicy(handler, payload, null);
            }
            if (REACT_TEMPLATES_KIND.equals(normalized)) {
                String skipKey = isTruthy(payload.get("template_id"))
                        ? String.valueOf(payload.get("template_id"))
                        : templateId;
                // The gate must use the raw row data: row_to_out falls back to an empty dict for NULL/non-dict
                // data, so checking payload["body"] would make the skip branch unreachable and an empty body would
                // still be pushed and wipe the Gateway config.
                if (!(row.get("data") instanceof Map)) {
                    LOG.warn("[push_template] skip react template {}: data is null or not a dict",
                            payload.get("template_id"));
                    skipped.put(skipKey, "react data is null or not a dict");
                    continue;
                }
                try {
                    payload.put("body",
                            CompressorModelResolver.resolveReactBodyModels(handler, asMap(payload.get("body"))));
                } catch (IllegalArgumentException exc) {
                    // A model reference failure of one react template does not abort the whole batch, but the
                    // caller must be able to observe it.
                    LOG.warn("[push_template] skip react template {}: {}", payload.get("template_id"),
                            exc.getMessage());
                    skipped.put(skipKey, exc.getMessage());
                    continue;
                }
            }
            if (AGENT_TEMPLATES_KIND.equals(normalized)) {
                // Before pushing an Agent template, check that the react templates its template_ref references are
                // resolvable: any dangling react reference fails the Agent at runtime, so skip it and let the
                // caller observe it, keeping dangling template_ref off the Gateway (covers full sync, ensure and
                // upsert paths).
                Set<String> reactIds = new HashSet<>();
                for (Map.Entry<String, String> p
                        : slotTemplatePairsFromTemplateRef(TemplateRef.readTemplateRefFromRow(row))) {
                    if (TemplateSlotSchemas.REACT_SLOT.equals(p.getKey())) {
                        reactIds.add(p.getValue());
                    }
                }
                try {
                    validateReactTemplatesResolvable(handler, reactIds, "agent template " + templateId);
                } catch (IllegalArgumentException exc) {
                    LOG.warn("[push_template] skip agent template {}: {}", templateId, exc.getMessage());
                    skipped.put(templateId, exc.getMessage());
                    continue;
                }
            }
            templates.add(payload);
        }
        return new SyncPayloads(templates, skipped);
    }

    private Map<String, Object> withA2aNetworkPolicy(DbHandler handler, Map<String, Object> payload,
            Map<String, ?> networkPolicy) {
        Map<String, ?> policy = networkPolicy;
        if (policy == null) {
            // Same as Python A2ADiscoverySettingsService(handler).get(): read the settings through the given handler.
            policy = new A2ADiscoverySettingsService(handler).get().modelDump();
        }
        Map<String, Object> data = new LinkedHashMap<>(asMap(payload.get("data")));
        data.put("network_policy", policy);
        Map<String, Object> out = new LinkedHashMap<>(payload);
        out.put("data", data);
        return out;
    }

    /**
     * Bulk-syncs every template kind referenced by a Gateway to its Config Receiver.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @return per-kind gateway results
     */
    public Map<String, Map<String, Object>> syncReferencedTemplatesToGateway(DbHandler handler, String clusterId) {
        String jid = strip(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Map<String, Map<String, Object>> results = new LinkedHashMap<>();
        for (String kind : TEMPLATE_KIND_ORDER) {
            String normalized = normalizeKind(kind);
            Set<String> referencedIds = collectReferencedTemplateIdsForGateway(handler, jid, normalized);
            SyncPayloads built = buildSyncPayloads(handler, normalized, referencedIds);
            Map<String, Object> result = syncTemplatesOnGateway(jid, normalized, built.payloads());
            if (!built.skipped().isEmpty()) {
                // Record the templates that failed to resolve so a Gateway missing templates is not reported as
                // success.
                Map<String, Object> merged = new LinkedHashMap<>(result);
                merged.put("failed", built.skipped());
                merged.put("success_flag", false);
                result = merged;
            }
            results.put(kind, result);
        }
        return results;
    }

    /** Checks the referenced react templates resolve, so Agent templates never push dangling template_ref. */
    private void validateReactTemplatesResolvable(DbHandler handler, Set<String> reactIds, String owner) {
        for (String itemId : new TreeSet<>(reactIds)) {
            Optional<Map<String, Object>> reactRow = handler.get(TemplateModels.REACT_TEMPLATE_TABLE_DEF.tableName(),
                    Map.of("template_id", itemId));
            if (reactRow.isEmpty()) {
                throw new IllegalArgumentException(
                        "react template " + itemId + " referenced by " + owner + " not found");
            }
            Object data = reactRow.get().get("data");
            if (!(data instanceof Map)) {
                throw new IllegalArgumentException("react template " + itemId + " data is null or not a dict");
            }
            try {
                CompressorModelResolver.resolveReactBodyModels(handler, asMap(data));
            } catch (IllegalArgumentException exc) {
                throw new IllegalArgumentException(
                        "react template " + itemId + " referenced by " + owner + " unresolvable: " + exc.getMessage(),
                        exc);
            }
        }
    }

    // ------------------------------------------------------------------ update / delete fan-out

    /**
     * PATCHes the update to every reachable Gateway that references the template.
     *
     * <p>If an Agent template changes its {@code template_ref}, each referencing instance additionally gets an
     * incremental sync of the nested ordinary templates.
     *
     * @param handler DB handler
     * @param kind template kind
     * @param templateId template id
     * @param updates update fields
     * @param networkPolicy A2A network policy override (a2a outbound only), null to read the stored settings
     * @param continueOnError log and continue on per-Gateway failures, raising the first one at the end
     */
    public void updateTemplateOnReferencingGateways(DbHandler handler, String kind, String templateId,
            Map<String, Object> updates, Map<String, ?> networkPolicy, boolean continueOnError) {
        String normalized = normalizeKind(kind);
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return;
        }
        Map<String, Object> effectiveUpdates = updates;
        if (A2A_OUTBOUND_KIND.equals(normalized)) {
            if (!effectiveUpdates.containsKey("data")) {
                Optional<Map<String, Object>> row = handler.get(
                        TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName(), Map.of("template_id", tid));
                Map<String, Object> withData = new LinkedHashMap<>(effectiveUpdates);
                withData.put("data", row.map(r -> r.get("data")).orElse(null));
                effectiveUpdates = withData;
            }
            effectiveUpdates = withA2aNetworkPolicy(handler, effectiveUpdates, networkPolicy);
        }

        // React templates are pushed with the "resolved model" body; updates is not modified in place so the
        // caller still persists model_template_id (the reference) and only this push inlines model/model_client.
        Map<String, Object> pushUpdates = effectiveUpdates;
        if (REACT_TEMPLATES_KIND.equals(normalized) && effectiveUpdates.get("body") instanceof Map) {
            Map<String, Object> resolvedBody;
            try {
                resolvedBody = CompressorModelResolver.resolveReactBodyModels(handler,
                        asMap(effectiveUpdates.get("body")));
            } catch (IllegalArgumentException exc) {
                // On resolve failure (e.g. model_template_id points to a deleted model template) honour
                // continue_on_error: only log and skip this push (resync), otherwise raise so the caller notices.
                if (continueOnError) {
                    LOG.warn("[push_template] react body resolve failed template_id={}: {}", tid, exc.getMessage());
                    return;
                }
                throw exc;
            }
            pushUpdates = new LinkedHashMap<>(effectiveUpdates);
            pushUpdates.put("body", resolvedBody);
        }

        Set<String> reachable = new HashSet<>(referencingReachableJids(handler, normalized, tid));
        Set<String> allRefs = collectReferencedClusterIdsForTemplate(handler, tid, normalized);

        Object oldTemplateRef = null;
        Object newTemplateRef = effectiveUpdates.get("template_ref");
        if (AGENT_TEMPLATES_KIND.equals(normalized) && effectiveUpdates.containsKey("template_ref")
                && newTemplateRef != null) {
            Optional<Map<String, Object>> existing = handler.get(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(),
                    Map.of("template_id", tid));
            oldTemplateRef = existing.<Object>map(TemplateRef::readTemplateRefFromRow).orElseGet(HashMap::new);
        }

        if (oldTemplateRef != null) {
            // Validate that every react template referenced by the new template_ref resolves (not only added
            // ones): the Gateway PATCH writes the full template_ref and any dangling react reference fails at
            // runtime. On failure follow the same semantics as the react body resolve above: skip with
            // continue_on_error, otherwise raise (the Gateway still holds the old config; a retry converges).
            Set<String> reactIds = new HashSet<>();
            for (Map.Entry<String, String> p : slotTemplatePairsFromTemplateRef(newTemplateRef)) {
                if (TemplateSlotSchemas.REACT_SLOT.equals(p.getKey())) {
                    reactIds.add(p.getValue());
                }
            }
            try {
                validateReactTemplatesResolvable(handler, reactIds, "agent template " + tid);
            } catch (IllegalArgumentException exc) {
                if (continueOnError) {
                    LOG.warn("[push_template] skip agent template {}: {}", tid, exc.getMessage());
                    return;
                }
                throw exc;
            }
        }

        List<RuntimeException> errors = new ArrayList<>();
        for (String jid : new TreeSet<>(allRefs)) {
            if (!reachable.contains(jid)) {
                LOG.info("[push_template] skip unreachable gateway cluster_id={} kind={} action=update template_id={}",
                        jid, normalized, tid);
                continue;
            }
            Set<Map.Entry<String, String>> addedPairs = new HashSet<>();
            Set<Map.Entry<String, String>> removedPairs = new HashSet<>();
            if (oldTemplateRef != null) {
                Set<Map.Entry<String, String>> oldPairs = slotTemplatePairsFromTemplateRef(oldTemplateRef);
                Set<Map.Entry<String, String>> newPairs = slotTemplatePairsFromTemplateRef(newTemplateRef);
                addedPairs.addAll(newPairs);
                addedPairs.removeAll(oldPairs);
                removedPairs.addAll(oldPairs);
                removedPairs.removeAll(newPairs);
                // Create newly referenced dependencies before the Agent starts using them.
                applySlotPairDelta(handler, jid, addedPairs, Set.of());
            }
            try {
                updateTemplateOnGateway(jid, normalized, tid, pushUpdates);
            } catch (RuntimeException exc) {
                // Mirrors Python `except Exception`: any Gateway failure is handled per Gateway.
                // The Manager row is still unchanged. Roll back the provisional dependency
                // references so a retry cannot double-count them.
                if (!addedPairs.isEmpty()) {
                    applySlotPairDelta(handler, jid, Set.of(), addedPairs);
                }
                if (continueOnError) {
                    if (AGENT_TEMPLATES_KIND.equals(normalized)) {
                        LOG.warn("Agent template sync failed gateway={} template_id={} error_type={}",
                                jid, tid, exc.getClass().getSimpleName());
                    } else {
                        LOG.error("Template sync failed gateway={} kind={} template_id={}", jid, normalized, tid, exc);
                    }
                    errors.add(exc);
                    continue;
                }
                throw exc;
            }
            if (oldTemplateRef != null) {
                // Remove stale dependencies only after the Agent no longer references them.
                applySlotPairDelta(handler, jid, Set.of(), removedPairs);
            }
        }
        if (!errors.isEmpty()) {
            throw errors.get(0);
        }
    }

    /**
     * PATCHes the update with the stored network policy, failing fast.
     *
     * @param handler DB handler
     * @param kind template kind
     * @param templateId template id
     * @param updates update fields
     */
    public void updateTemplateOnReferencingGateways(DbHandler handler, String kind, String templateId,
            Map<String, Object> updates) {
        updateTemplateOnReferencingGateways(handler, kind, templateId, updates, null, false);
    }

    /**
     * PATCHes the update with the stored network policy.
     *
     * @param handler DB handler
     * @param kind template kind
     * @param templateId template id
     * @param updates update fields
     * @param continueOnError log and continue on per-Gateway failures
     */
    public void updateTemplateOnReferencingGateways(DbHandler handler, String kind, String templateId,
            Map<String, Object> updates, boolean continueOnError) {
        updateTemplateOnReferencingGateways(handler, kind, templateId, updates, null, continueOnError);
    }

    /**
     * DELETEs the template on every reachable Gateway that references it.
     *
     * @param handler DB handler
     * @param kind template kind
     * @param templateId template id
     */
    public void deleteTemplateOnReferencingGateways(DbHandler handler, String kind, String templateId) {
        String normalized = normalizeKind(kind);
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return;
        }
        Set<String> reachable = new HashSet<>(referencingReachableJids(handler, normalized, tid));
        Set<String> allRefs = collectReferencedClusterIdsForTemplate(handler, tid, normalized);
        for (String jid : new TreeSet<>(allRefs)) {
            if (!reachable.contains(jid)) {
                LOG.info("[push_template] skip unreachable gateway cluster_id={} kind={} action=delete template_id={}",
                        jid, normalized, tid);
                continue;
            }
            deleteTemplateOnGateway(jid, normalized, tid);
        }
    }

    // ------------------------------------------------------------------ jid_template_ref index

    private static Map<String, Object> refPk(String clusterId, String slot, String templateId) {
        Map<String, Object> pk = new LinkedHashMap<>();
        pk.put("cluster_id", clusterId);
        pk.put("slot", slot);
        pk.put("template_id", templateId);
        return pk;
    }

    private void adjustRefCount(DbHandler handler, String clusterId, String slot, String templateId, int delta,
            OffsetDateTime now) {
        if (delta == 0) {
            return;
        }
        Map<String, Object> pk = refPk(clusterId, slot, templateId);
        Optional<Map<String, Object>> row = handler.get(JID_TEMPLATE_REF_TABLE, pk);
        if (delta > 0) {
            if (row.isEmpty()) {
                Map<String, Object> data = new LinkedHashMap<>(pk);
                data.put("ref_count", delta);
                data.put("data", null);
                data.put("created_at", now);
                data.put("updated_at", now);
                handler.create(JID_TEMPLATE_REF_TABLE, data);
                return;
            }
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("ref_count", intField(row.get(), "ref_count") + delta);
            updates.put("updated_at", now);
            handler.update(JID_TEMPLATE_REF_TABLE, pk, updates);
            return;
        }
        if (row.isEmpty()) {
            return;
        }
        int newCount = intField(row.get(), "ref_count") + delta;
        if (newCount <= 0) {
            handler.delete(JID_TEMPLATE_REF_TABLE, pk);
            return;
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("ref_count", newCount);
        updates.put("updated_at", now);
        handler.update(JID_TEMPLATE_REF_TABLE, pk, updates);
    }

    private Map<String, Integer> snapshotTemplateTotals(DbHandler handler, String clusterId,
            Set<String> templateIds) {
        Map<String, Integer> totals = new HashMap<>();
        for (String tid : templateIds) {
            totals.put(tid, 0);
        }
        if (totals.isEmpty()) {
            return totals;
        }
        List<Map<String, Object>> rows = handler.listRecords(JID_TEMPLATE_REF_TABLE, Map.of("cluster_id", clusterId),
                LIST_ALL_CAP, 0);
        for (Map<String, Object> row : rows) {
            String tid = field(row, "template_id");
            if (!totals.containsKey(tid)) {
                continue;
            }
            int count = intField(row, "ref_count");
            if (count > 0) {
                totals.merge(tid, count, Integer::sum);
            }
        }
        return totals;
    }

    private Set<String> desiredA2aOutboundIds(DbHandler handler, Set<String> policyIds) {
        List<Map<String, Object>> agentRows = handler.listRecords(
                TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName(), Map.of(), LIST_ALL_CAP, 0);
        Set<String> allIds = new HashSet<>();
        for (Map<String, Object> row : agentRows) {
            allIds.add(rawField(row, "template_id"));
        }
        Set<String> desired = new HashSet<>();
        for (String policyId : policyIds) {
            Optional<Map<String, Object>> policy = handler.get(
                    TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF.tableName(), Map.of("policy_id", policyId));
            if (policy.isEmpty() || !isTruthy(policy.get().get("enabled"))) {
                continue;
            }
            Set<String> members = idSet(policy.get().get("member_template_ids"));
            if ("allowlist".equals(policy.get().get("mode"))) {
                desired.addAll(members);
            } else {
                Set<String> rest = new HashSet<>(allIds);
                rest.removeAll(members);
                desired.addAll(rest);
            }
        }
        return desired;
    }

    private void reconcileA2aProjection(DbHandler handler, String clusterId, Set<Map.Entry<String, String>> added,
            Set<Map.Entry<String, String>> removed) {
        boolean touchesPolicy = false;
        for (Map.Entry<String, String> p : added) {
            touchesPolicy |= TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(p.getKey());
        }
        for (Map.Entry<String, String> p : removed) {
            touchesPolicy |= TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(p.getKey());
        }
        if (!touchesPolicy) {
            return;
        }
        List<Map<String, Object>> rows = handler.listRecords(JID_TEMPLATE_REF_TABLE, Map.of("cluster_id", clusterId),
                LIST_ALL_CAP, 0);
        Map<String, Integer> policyCounts = new HashMap<>();
        Set<String> current = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String slot = rawField(row, "slot");
            String tid = rawField(row, "template_id");
            if (TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(slot)) {
                policyCounts.merge(tid, intField(row, "ref_count"), Integer::sum);
            } else if (A2A_OUTBOUND_PROJECTION_SLOT.equals(slot)) {
                current.add(tid);
            }
        }
        for (Map.Entry<String, String> p : added) {
            if (TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(p.getKey())) {
                policyCounts.merge(p.getValue(), 1, Integer::sum);
            }
        }
        for (Map.Entry<String, String> p : removed) {
            if (TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(p.getKey())) {
                policyCounts.merge(p.getValue(), -1, Integer::sum);
            }
        }
        Set<String> activePolicies = new HashSet<>();
        policyCounts.forEach((tid, count) -> {
            if (count > 0) {
                activePolicies.add(tid);
            }
        });
        Set<String> desired = desiredA2aOutboundIds(handler, activePolicies);
        OffsetDateTime now = OffsetDateTime.now(clock);
        Set<String> toAdd = new TreeSet<>(desired);
        toAdd.removeAll(current);
        for (String tid : toAdd) {
            SyncPayloads built = buildSyncPayloads(handler, A2A_OUTBOUND_KIND, Set.of(tid));
            if (!built.payloads().isEmpty()) {
                createTemplateOnGateway(clusterId, A2A_OUTBOUND_KIND, built.payloads().get(0));
                adjustRefCount(handler, clusterId, A2A_OUTBOUND_PROJECTION_SLOT, tid, 1, now);
            }
        }
        Set<String> toRemove = new TreeSet<>(current);
        toRemove.removeAll(desired);
        for (String tid : toRemove) {
            deleteTemplateOnGateway(clusterId, A2A_OUTBOUND_KIND, tid);
            adjustRefCount(handler, clusterId, A2A_OUTBOUND_PROJECTION_SLOT, tid, -1, now);
        }
    }

    /** Resolves the kind of a nested ordinary template (agent templates excluded). */
    private Optional<String> resolveTemplateKind(DbHandler handler, String templateId) {
        for (String kind : ORDINARY_TEMPLATE_KIND_ORDER) {
            TemplateKindSpec spec = TEMPLATE_KIND_SPECS.get(kind);
            if (handler.get(spec.tableName(), Map.of(spec.idField(), templateId)).isPresent()) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }

    /**
     * Incrementally creates/deletes templates on the Gateway from the total reference count difference, then
     * updates {@code jid_template_ref} on success.
     *
     * <p>The Gateway push happens before the Manager reference count update: if the push fails the count stays
     * unchanged and a retry still triggers the create/delete, avoiding "Manager booked it, Gateway lacks the
     * template" inconsistencies.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param added added (slot, template_id) pairs
     * @param removed removed (slot, template_id) pairs
     * @param skipRuntimeUpdate unused (kept for signature parity)
     */
    public void applySlotPairDelta(DbHandler handler, String clusterId, Set<Map.Entry<String, String>> added,
            Set<Map.Entry<String, String>> removed, boolean skipRuntimeUpdate) {
        String jid = strip(clusterId);
        if (jid.isEmpty() || (added.isEmpty() && removed.isEmpty())) {
            return;
        }
        Set<Map.Entry<String, String>> addedIndexed = filterIndexed(added);
        Set<Map.Entry<String, String>> removedIndexed = filterIndexed(removed);
        Set<String> affectedTemplateIds = new TreeSet<>();
        addedIndexed.forEach(p -> affectedTemplateIds.add(p.getValue()));
        removedIndexed.forEach(p -> affectedTemplateIds.add(p.getValue()));
        if (affectedTemplateIds.isEmpty()) {
            return;
        }
        reconcileA2aProjection(handler, jid, addedIndexed, removedIndexed);
        Map<String, Integer> beforeTotals = snapshotTemplateTotals(handler, jid, affectedTemplateIds);

        Map<String, Integer> tidDelta = new HashMap<>();
        addedIndexed.forEach(p -> tidDelta.merge(p.getValue(), 1, Integer::sum));
        removedIndexed.forEach(p -> tidDelta.merge(p.getValue(), -1, Integer::sum));

        // Resolve every payload first (including react body model resolution): templates that fail to resolve are
        // only warned about and skipped (not created, reference count untouched, left for a retry); the others are
        // created/deleted and counted as usual - one failure must not block the whole batch of reference changes.
        List<SlotDeltaAction> actions = new ArrayList<>();
        Set<String> skipRefTids = new HashSet<>();
        for (String tid : affectedTemplateIds) {
            int before = beforeTotals.get(tid);
            int after = before + tidDelta.getOrDefault(tid, 0);
            Optional<String> kind = resolveTemplateKind(handler, tid);
            if (kind.isEmpty()) {
                continue;
            }
            if (before <= 0 && after > 0) {
                SyncPayloads built = buildSyncPayloads(handler, kind.get(), Set.of(tid));
                if (!built.skipped().isEmpty()) {
                    LOG.warn("[push_template] skip unresolvable template(s) on slot delta: {}",
                            formatSkipped(built.skipped()));
                    skipRefTids.add(tid);
                    continue;
                }
                if (built.payloads().isEmpty()) {
                    continue;
                }
                actions.add(new SlotDeltaAction(tid, kind.get(), built.payloads().get(0)));
            } else if (before > 0 && after <= 0) {
                actions.add(new SlotDeltaAction(tid, kind.get(), null));
            } else {
                LOG.debug("[push_template] template {} stays referenced/unreferenced on cluster {}", tid, jid);
            }
        }

        // Push the resolved templates to the Gateway.
        for (SlotDeltaAction action : actions) {
            if (action.payload() == null) {
                deleteTemplateOnGateway(jid, action.kind(), action.templateId());
            } else {
                createTemplateOnGateway(jid, action.kind(), action.payload());
            }
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        for (Map.Entry<String, String> p : removedIndexed) {
            if (skipRefTids.contains(p.getValue())) {
                continue;
            }
            adjustRefCount(handler, jid, p.getKey(), p.getValue(), -1, now);
        }
        for (Map.Entry<String, String> p : addedIndexed) {
            if (skipRefTids.contains(p.getValue())) {
                continue;
            }
            adjustRefCount(handler, jid, p.getKey(), p.getValue(), 1, now);
        }
    }

    /**
     * Applies the slot pair delta with {@code skip_runtime_update=False}.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param added added (slot, template_id) pairs
     * @param removed removed (slot, template_id) pairs
     */
    public void applySlotPairDelta(DbHandler handler, String clusterId, Set<Map.Entry<String, String>> added,
            Set<Map.Entry<String, String>> removed) {
        applySlotPairDelta(handler, clusterId, added, removed, false);
    }

    private static Set<Map.Entry<String, String>> filterIndexed(Set<Map.Entry<String, String>> pairs) {
        Set<Map.Entry<String, String>> out = new LinkedHashSet<>();
        for (Map.Entry<String, String> p : pairs) {
            if (INDEXED_TEMPLATE_REF_SLOTS.contains(p.getKey())) {
                out.add(p);
            }
        }
        return out;
    }

    private static String formatSkipped(Map<String, String> skipped) {
        return new TreeMap<>(skipped).entrySet().stream()
                .map(e -> e.getKey() + "(" + e.getValue() + ")")
                .collect(Collectors.joining("; "));
    }

    /**
     * Syncs the Gateway templates after an Agent template's {@code template_ref} changed.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param oldTemplateRef previous {@code template_ref}
     * @param newTemplateRef new {@code template_ref}
     * @param skipRuntimeUpdate unused (kept for signature parity)
     */
    public void syncGatewayTemplatesAfterTemplateRefChange(DbHandler handler, String clusterId,
            Object oldTemplateRef, Object newTemplateRef, boolean skipRuntimeUpdate) {
        Set<Map.Entry<String, String>> oldPairs = slotTemplatePairsFromTemplateRef(oldTemplateRef);
        Set<Map.Entry<String, String>> newPairs = slotTemplatePairsFromTemplateRef(newTemplateRef);
        Set<Map.Entry<String, String>> added = new LinkedHashSet<>(newPairs);
        added.removeAll(oldPairs);
        Set<Map.Entry<String, String>> removed = new LinkedHashSet<>(oldPairs);
        removed.removeAll(newPairs);
        applySlotPairDelta(handler, clusterId, added, removed, skipRuntimeUpdate);
    }

    /**
     * Syncs the Gateway templates after a {@code template_ref} change ({@code skip_runtime_update=False}).
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param oldTemplateRef previous {@code template_ref}
     * @param newTemplateRef new {@code template_ref}
     */
    public void syncGatewayTemplatesAfterTemplateRefChange(DbHandler handler, String clusterId,
            Object oldTemplateRef, Object newTemplateRef) {
        syncGatewayTemplatesAfterTemplateRefChange(handler, clusterId, oldTemplateRef, newTemplateRef, false);
    }

    /**
     * Rebuilds the {@code jid_template_ref} index of one instance from its Agent / Service resource references.
     *
     * <p>Gateway ordinary template slots and the Runtime {@code service_config} slot coexist in the same table.
     *
     * @param handler DB handler
     * @param clusterId instance cluster id
     */
    public void rebuildJidTemplateRefForGateway(DbHandler handler, String clusterId) {
        String jid = strip(clusterId);
        if (jid.isEmpty()) {
            return;
        }
        List<Map<String, Object>> existing = handler.listRecords(JID_TEMPLATE_REF_TABLE, Map.of("cluster_id", jid),
                LIST_ALL_CAP, 0);
        for (Map<String, Object> row : existing) {
            handler.delete(JID_TEMPLATE_REF_TABLE, refPk(jid, rawOrEmpty(row, "slot"), rawOrEmpty(row, "template_id")));
        }

        Map<Map.Entry<String, String>, Integer> counter = countSlotPairsForGateway(handler, jid);
        OffsetDateTime now = OffsetDateTime.now(clock);
        List<Map.Entry<String, String>> ordered = new ArrayList<>(counter.keySet());
        ordered.sort(PAIR_ORDER);
        for (Map.Entry<String, String> p : ordered) {
            int refCount = counter.get(p);
            String slot = p.getKey();
            if (refCount <= 0 || (!TemplateSlotSchemas.SERVICE_CONFIG_SLOT.equals(slot)
                    && !INDEXED_TEMPLATE_REF_SLOTS.contains(slot))) {
                continue;
            }
            handler.create(JID_TEMPLATE_REF_TABLE, refRow(jid, slot, p.getValue(), refCount, now));
        }
        Set<String> policyIds = new HashSet<>();
        counter.forEach((p, refCount) -> {
            if (TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(p.getKey()) && refCount > 0) {
                policyIds.add(p.getValue());
            }
        });
        for (String templateId : new TreeSet<>(desiredA2aOutboundIds(handler, policyIds))) {
            handler.create(JID_TEMPLATE_REF_TABLE, refRow(jid, A2A_OUTBOUND_PROJECTION_SLOT, templateId, 1, now));
        }
    }

    /** Python {@code str(getattr(row, key, "") or "")} (no stripping). */
    private static String rawOrEmpty(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return isTruthy(value) ? String.valueOf(value) : "";
    }

    private static Map<String, Object> refRow(String clusterId, String slot, String templateId, int refCount,
            OffsetDateTime now) {
        Map<String, Object> data = refPk(clusterId, slot, templateId);
        data.put("ref_count", refCount);
        data.put("data", null);
        data.put("created_at", now);
        data.put("updated_at", now);
        return data;
    }

    /**
     * Finds the Gateways that reference the given {@code template_id} via {@code jid_template_ref}.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param slotKeys slots to consider
     * @return cluster ids
     */
    public Set<String> collectClusterIdsReferencingTemplate(DbHandler handler, String templateId,
            Set<String> slotKeys) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return new HashSet<>();
        }
        Set<String> jids = new HashSet<>();
        for (Map<String, Object> row : listActiveJidTemplateRefRows(handler, tid, slotKeys)) {
            String jid = field(row, "cluster_id");
            if (!jid.isEmpty()) {
                jids.add(jid);
            }
        }
        return jids;
    }

    /**
     * Counts the references to the given {@code template_id}.
     *
     * <p>Ordinary templates: Agent resource {@code template_ref} / {@code jid_template_ref}. Agent templates: the
     * number of {@code instance_agent_resource} bindings.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param kind template kind
     * @return reference count
     */
    public int countConfigEffectivePolicyReferencesForTemplate(DbHandler handler, String templateId, String kind) {
        String normalized = normalizeKind(kind);
        if (AGENT_TEMPLATES_KIND.equals(normalized)) {
            return countAgentTemplateResourceReferences(handler, templateId);
        }
        Optional<TemplateRefLookup> lookup = resolveTemplateRefLookup(handler, templateId, normalized);
        if (lookup.isEmpty()) {
            return 0;
        }
        TemplateRefLookup ctx = lookup.get();
        if (ctx.useIndex()) {
            int total = 0;
            for (Map<String, Object> row : listActiveJidTemplateRefRows(handler, ctx.templateId(), ctx.slotKeys())) {
                total += intField(row, "ref_count");
            }
            return total;
        }
        return scanAgentResourceReferencesForTemplate(handler, ctx.templateId(), ctx.slotKeys()).count();
    }

    /**
     * Ensures the ordinary templates in {@code template_ref} exist on the Gateway (reference counts untouched).
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param templateRef raw {@code template_ref}
     * @throws IllegalArgumentException when a referenced template cannot be resolved
     */
    public void ensureReferencedTemplatesOnGateway(DbHandler handler, String clusterId, Object templateRef) {
        Set<Map.Entry<String, String>> pairs = slotTemplatePairsFromTemplateRef(templateRef);
        if (pairs.isEmpty()) {
            return;
        }
        boolean hasPolicy = pairs.stream()
                .anyMatch(p -> TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT.equals(p.getKey()));
        if (hasPolicy) {
            reconcileA2aProjection(handler, clusterId, pairs, pairs);
        }
        Map<String, Set<String>> byKind = new TreeMap<>();
        for (Map.Entry<String, String> p : pairs) {
            Optional<String> kind = resolveTemplateKind(handler, p.getValue());
            if (kind.isEmpty()) {
                continue;
            }
            byKind.computeIfAbsent(kind.get(), k -> new HashSet<>()).add(p.getValue());
        }
        for (Map.Entry<String, Set<String>> entry : byKind.entrySet()) {
            SyncPayloads built = buildSyncPayloads(handler, entry.getKey(), entry.getValue());
            if (!built.skipped().isEmpty()) {
                // A resolve failure must be raised: otherwise the referrer keeps being pushed with a dangling
                // template reference, and the failed_templates bookkeeping of
                // push_agent_resources_sync_to_gateway relies on this raising for failed dependencies; swallowing
                // it would report "Gateway lacks the template" as success. Upper layers catch per template /
                // resource, so one failure does not block the rest of the batch.
                throw new IllegalArgumentException(
                        "unresolvable template reference(s) on ensure: " + formatSkipped(built.skipped()));
            }
            for (Map<String, Object> tmpl : built.payloads()) {
                createTemplateOnGateway(clusterId, entry.getKey(), tmpl);
            }
        }
    }

    /**
     * Re-reconciles the A2A outbound projection on every reachable Gateway referencing an access policy.
     *
     * @param handler DB handler
     * @param policyId access policy id
     */
    public void reconcileA2aProjectionOnReferencingGateways(DbHandler handler, String policyId) {
        List<String> jids = referencingReachableJids(handler, A2A_ACCESS_POLICIES_KIND, policyId);
        Set<Map.Entry<String, String>> pairSet = Set.of(pair(TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT, policyId));
        for (String jid : jids) {
            reconcileA2aProjection(handler, jid, pairSet, pairSet);
        }
    }

    /**
     * Projects a newly created A2A outbound template onto every reachable Gateway whose policies admit it.
     *
     * @param handler DB handler
     * @param templateId new a2a outbound template id
     */
    public void syncNewA2aOutboundToGateways(DbHandler handler, String templateId) {
        List<Map<String, Object>> rows = handler.listRecords(JID_TEMPLATE_REF_TABLE,
                Map.of("slot", TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT), LIST_ALL_CAP, 0);
        Set<String> reachable = reachableGatewayClusterIds(handler);
        Set<String> clusterIds = new TreeSet<>();
        for (Map<String, Object> row : rows) {
            clusterIds.add(rawField(row, "cluster_id"));
        }
        clusterIds.retainAll(reachable);
        for (String jid : clusterIds) {
            Set<String> pairIds = new LinkedHashSet<>();
            for (Map<String, Object> row : rows) {
                if (!rawField(row, "cluster_id").equals(jid)) {
                    continue;
                }
                if (intField(row, "ref_count") <= 0) {
                    continue;
                }
                pairIds.add(rawField(row, "template_id"));
            }
            if (pairIds.isEmpty() || !desiredA2aOutboundIds(handler, pairIds).contains(templateId)) {
                continue;
            }
            Set<Map.Entry<String, String>> pairSet = Set.of(
                    pair(TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT, pairIds.iterator().next()));
            reconcileA2aProjection(handler, jid, pairSet, pairSet);
        }
    }

    /**
     * POSTs a single agent template to the Gateway (create/upsert semantics).
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param templateId agent template id
     * @throws IllegalArgumentException when the template is missing or skipped
     */
    public void upsertAgentTemplateOnGateway(DbHandler handler, String clusterId, String templateId) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            throw new IllegalArgumentException("template_id is required");
        }
        SyncPayloads built = buildSyncPayloads(handler, AGENT_TEMPLATES_KIND, Set.of(tid));
        if (built.payloads().isEmpty()) {
            if (!built.skipped().isEmpty()) {
                throw new IllegalArgumentException(
                        "agent template " + tid + " skipped: " + formatSkipped(built.skipped()));
            }
            throw new IllegalArgumentException("agent_template not found: " + tid);
        }
        createTemplateOnGateway(clusterId, AGENT_TEMPLATES_KIND, built.payloads().get(0));
    }

    /**
     * Deletes a single agent template from the Gateway.
     *
     * @param clusterId Gateway cluster id
     * @param templateId agent template id
     */
    public void deleteAgentTemplateOnGateway(String clusterId, String templateId) {
        deleteTemplateOnGateway(clusterId, AGENT_TEMPLATES_KIND, templateId);
    }

    /**
     * Pre-delete/disable check: rejects when the template is still referenced by Agent config templates.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param kind template kind
     * @param action action name used in the message ({@code delete}, {@code disable}, ...)
     * @throws TemplateInUseError when references exist
     */
    public void assertTemplateNotReferenced(DbHandler handler, String templateId, String kind, String action) {
        int refCount = countConfigEffectivePolicyReferencesForTemplate(handler, templateId, kind);
        if (refCount > 0) {
            throw new TemplateInUseError("agent_templates_referenced", refCount,
                    "cannot " + action + " template: " + refCount + " template "
                            + "reference(s) exist, remove references from agent templates first");
        }
    }

    /**
     * Pre-delete check with {@code action="delete"}.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param kind template kind
     */
    public void assertTemplateNotReferenced(DbHandler handler, String templateId, String kind) {
        assertTemplateNotReferenced(handler, templateId, kind, "delete");
    }

    /**
     * After a model template update, re-pushes the react templates referencing it (inlining the latest
     * model/model_client). Failures are only logged and never block the model template update itself.
     *
     * @param handler DB handler
     * @param modelTemplateId model template id
     */
    public void resyncReactTemplatesReferencingModel(DbHandler handler, String modelTemplateId) {
        String tid = strip(modelTemplateId);
        if (tid.isEmpty()) {
            return;
        }
        try {
            Collection<String> reactIds = CompressorModelResolver.findReactTemplatesReferencingModel(handler, tid);
            for (String reactId : new TreeSet<>(reactIds)) {
                Optional<Map<String, Object>> row = handler.get(TemplateModels.REACT_TEMPLATE_TABLE_DEF.tableName(),
                        Map.of("template_id", reactId));
                if (row.isEmpty()) {
                    continue;
                }
                Object data = row.get().get("data");
                if (!(data instanceof Map)) {
                    // Skip NULL/non-dict data: a PATCH with an empty body would wipe the Gateway react config.
                    continue;
                }
                Map<String, Object> updates = new LinkedHashMap<>();
                updates.put("body", data);
                try {
                    updateTemplateOnReferencingGateways(handler, REACT_TEMPLATES_KIND, reactId, updates, true);
                } catch (RuntimeException exc) {
                    // Mirrors Python `except Exception`: resync is best-effort per react template.
                    LOG.warn("[react_resync] react template {} resync after model {} update failed: {}",
                            reactId, tid, exc.getMessage());
                }
            }
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: resync is best-effort; no scan/fetch failure may turn an already
            // successful model update into a failure.
            LOG.warn("[react_resync] model {} resync scan failed: {}", tid, exc.getMessage());
        }
    }

    /**
     * Pre-delete check: rejects when the template is still referenced by Agent resources / templates.
     *
     * @param handler DB handler
     * @param templateId template id
     * @param kind template kind
     */
    public void assertTemplateDeletable(DbHandler handler, String templateId, String kind) {
        assertTemplateNotReferenced(handler, templateId, kind, "delete");
    }

    /**
     * Counts the Agents still bound to the given Agent template (distinct {@code (cluster_id, resource_id)}).
     *
     * @param handler DB handler
     * @param templateId agent template id
     * @return reference count
     */
    public int countAgentReferencesForTemplate(DbHandler handler, String templateId) {
        return countAgentTemplateResourceReferences(handler, templateId);
    }

    /**
     * Batch-counts the Agent references of every Agent template, for the list page and the frontend delete button.
     *
     * @param handler DB handler
     * @return agent template id to count
     */
    public Map<String, Integer> countAgentReferenceCounts(DbHandler handler) {
        Map<String, Integer> counts = new HashMap<>();
        Set<List<String>> seen = new HashSet<>();
        List<Map<String, Object>> rows = handler.listRecords(
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(), Map.of(), LIST_ALL_CAP, 0);
        for (Map<String, Object> row : rows) {
            String tid = field(row, "ref_template_id");
            String jid = field(row, "cluster_id");
            String rid = field(row, "resource_id");
            if (tid.isEmpty() || jid.isEmpty() || rid.isEmpty()) {
                continue;
            }
            if (!seen.add(List.of(tid, jid, rid))) {
                continue;
            }
            counts.merge(tid, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * Pre-delete check of an Agent template: rejects while Agents on instances still reference it.
     *
     * @param handler DB handler
     * @param templateId agent template id
     * @throws TemplateInUseError when references exist
     */
    public void assertAgentTemplateDeletable(DbHandler handler, String templateId) {
        int refCount = countAgentReferencesForTemplate(handler, templateId);
        if (refCount > 0) {
            throw new TemplateInUseError("agent_config_referenced_by_instances", refCount,
                    "cannot delete template: " + refCount + " agent reference(s) exist, "
                            + "remove references from agent first");
        }
    }
}
