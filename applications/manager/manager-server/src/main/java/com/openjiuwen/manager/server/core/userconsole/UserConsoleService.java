/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantService;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/user_console/services.py.
 *
 * <p>User console business logic: the agent contexts the current user may access. {@code instance_grant} lives in
 * core/instance_access, {@code instance_agent_resource} in core/instance_resource. The service returns
 * {@code (bot_id, group_id, user_id, cluster_id)} combinations; any one of them gives access to the matching
 * agent. The private module helpers of services.py ({@code _g}, {@code _grant_expired},
 * {@code _identity_base_url}, {@code _load_orgs}) are private methods of this class.
 *
 * @since 2026-12-18
 */
@Service
public class UserConsoleService {
    /** Table holding the agent resource grants ({@code instance_agent_resource}). */
    private static final String GRANT = InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName();

    /** Agent configuration template table. */
    private static final String AGENT_TEMPLATE = TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName();

    private static final String INSTANCE_INFO = "instance_info";

    private static final int CAP = 100_000;

    private static final String NO_ORG_GROUP_ID = "__none__";

    /** Display name of the "no organization" pseudo group (Chinese for "no organization"; wire value). */
    private static final String NO_ORG_GROUP_NAME = "\u65e0\u7ec4\u7ec7";

    /** Subject type of a user grant (instance_grant_service.SUBJECT_USER). */
    private static final String SUBJECT_USER = "user";

    /** Subject type of an organization grant (instance_grant_service.SUBJECT_ORG). */
    private static final String SUBJECT_ORG = "org";

    private static final String PUBLIC_KEY_SUFFIX = "/v1/auth/public_key";

    /** httpx timeout of the identity org lookup. */
    private static final Duration ORG_LOOKUP_TIMEOUT = Duration.ofSeconds(5);

    /** Python {@code str} ordering compares code points. */
    private static final Comparator<String> PY_STR_ORDER = UserConsoleService::compareCodePoints;

    private final DbHandler handler;

    private final InstanceGrantService instanceGrants;

    private final RuntimeConfigSync runtimeConfigSync;

    private final Settings settings;

    private final ObjectMapper objectMapper;

    private final Clock clock;

    private final HttpClient httpClient;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param instanceGrants instance grant service
     * @param runtimeConfigSync runtime config sync (service scope index)
     * @param settings manager settings
     * @param objectMapper JSON mapper
     * @param clock optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    public UserConsoleService(DbHandler handler, InstanceGrantService instanceGrants,
            RuntimeConfigSync runtimeConfigSync, Settings settings, ObjectMapper objectMapper,
            ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.instanceGrants = instanceGrants;
        this.runtimeConfigSync = runtimeConfigSync;
        this.settings = settings;
        this.objectMapper = objectMapper;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        // trust_env=False: no proxy from the environment.
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(ORG_LOOKUP_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    // ------------------------------------------------------------------ module helpers

    /** Python {@code getattr(row, key, default)} on a dict row. */
    private static Object g(Map<String, Object> row, String key, Object defaultValue) {
        return row.containsKey(key) ? row.get(key) : defaultValue;
    }

    private static Object g(Map<String, Object> row, String key) {
        return g(row, key, null);
    }

    /** Python {@code str(value or "")}. */
    private static String str(Object value) {
        return truthy(value) ? String.valueOf(value) : "";
    }

    /** Python truthiness for DB / JSON scalars. */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence s) {
            return s.length() > 0;
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        return true;
    }

    private static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /**
     * Python {@code _grant_expired}: a grant expires when {@code expires_at <= utc_now()}; unparsable or
     * unsupported values never expire.
     */
    private boolean grantExpired(Object expiresAt) {
        if (expiresAt == null) {
            return false;
        }
        Optional<OffsetDateTime> when = toUtcDateTime(expiresAt);
        if (when.isEmpty()) {
            return false;
        }
        return !when.get().isAfter(Utils.utcNow(clock));
    }

    private static Optional<OffsetDateTime> toUtcDateTime(Object value) {
        if (value instanceof String text) {
            return parseIsoDateTime(text.replace("Z", "+00:00"));
        }
        if (value instanceof OffsetDateTime odt) {
            return Optional.of(odt);
        }
        if (value instanceof ZonedDateTime zdt) {
            return Optional.of(zdt.toOffsetDateTime());
        }
        if (value instanceof LocalDateTime ldt) {
            return Optional.of(ldt.atOffset(ZoneOffset.UTC));
        }
        if (value instanceof Timestamp ts) {
            // Naive DB datetime: Python treats a missing tzinfo as UTC.
            return Optional.of(ts.toLocalDateTime().atOffset(ZoneOffset.UTC));
        }
        if (value instanceof Instant instant) {
            return Optional.of(instant.atOffset(ZoneOffset.UTC));
        }
        if (value instanceof Date date) {
            return Optional.of(date.toInstant().atOffset(ZoneOffset.UTC));
        }
        return Optional.empty();
    }

    /**
     * Python {@code datetime.fromisoformat}: offset or naive (UTC) datetime, or a plain date. Surrounding whitespace
     * is not stripped (fromisoformat rejects it, so such values never expire).
     */
    private static Optional<OffsetDateTime> parseIsoDateTime(String raw) {
        String text = raw.length() > 10 && raw.charAt(10) == ' '
                ? raw.substring(0, 10) + "T" + raw.substring(11)
                : raw;
        return tryParse(() -> OffsetDateTime.parse(text))
                .or(() -> tryParse(() -> LocalDateTime.parse(text).atOffset(ZoneOffset.UTC)))
                .or(() -> tryParse(() -> LocalDate.parse(text).atStartOfDay().atOffset(ZoneOffset.UTC)));
    }

    private static Optional<OffsetDateTime> tryParse(Supplier<OffsetDateTime> parser) {
        try {
            return Optional.of(parser.get());
        } catch (DateTimeParseException exc) {
            // Python: fromisoformat raised ValueError -> not a datetime.
            return Optional.empty();
        }
    }

    /** Python {@code _identity_base_url}. */
    private String identityBaseUrl() {
        String publicKey = rstripSlash(Objects.toString(settings.identityPublicKeyUrl(), ""));
        if (publicKey.endsWith(PUBLIC_KEY_SUFFIX)) {
            return publicKey.substring(0, publicKey.length() - PUBLIC_KEY_SUFFIX.length());
        }
        return rstripSlash(Objects.toString(settings.managerWebIdpTarget(), ""));
    }

    private static String rstripSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Fetches the user's organizations in one call: each item has {@code group_id} + {@code group_name}
     * ({@code display_name}). Any failure yields an empty list.
     */
    private List<Map<String, String>> loadOrgs(String authorization) {
        String token = authorization == null ? "" : authorization.strip();
        String base = identityBaseUrl();
        if (token.isEmpty() || base.isEmpty()) {
            return List.of();
        }
        Object body;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/v1/auth/me/orgs"))
                    .timeout(ORG_LOOKUP_TIMEOUT)
                    .header("Authorization", token)
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                return List.of();
            }
            body = objectMapper.readValue(resp.body(), Object.class);
        } catch (JsonProcessingException exc) {
            return List.of();
        } catch (IOException | IllegalArgumentException exc) {
            // httpx.HTTPError (transport errors, timeouts, invalid URL) -> empty.
            return List.of();
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        Object raw = body instanceof Map<?, ?> m ? m.get("orgs") : null;
        if (!(raw instanceof List<?> items)) {
            return List.of();
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> org)) {
                continue;
            }
            String gid = str(org.get("group_id")).strip();
            if (gid.isEmpty()) {
                continue;
            }
            Object display = truthy(org.get("display_name")) ? org.get("display_name") : org.get("name");
            String name = str(display).strip();
            if (name.isEmpty()) {
                name = gid;
            }
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("group_id", gid);
            entry.put("group_name", name);
            out.add(entry);
        }
        return out;
    }

    private static Set<String> cleanGroups(List<?> groups) {
        Set<String> out = new LinkedHashSet<>();
        if (groups == null) {
            return out;
        }
        for (Object item : groups) {
            // Python str(item): None becomes "None".
            String value = (item == null ? "None" : String.valueOf(item)).strip();
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ public API

    /**
     * Contexts the user may choose (kept for legacy callers).
     *
     * @param userId user id
     * @param groups JWT organization ids or null
     * @param authorization {@code Authorization} header used to look up organization names, or null
     * @return contexts
     */
    public List<Map<String, Object>> listAccessibleContexts(String userId, List<?> groups, String authorization) {
        return listAccessibleContextsInternal(userId, groups, authorization).contexts();
    }

    /**
     * Context list plus the reason for an empty list.
     *
     * <p>{@code empty_reason}: {@code no_grant} (no grant / no match) or {@code no_agent_template} (grants exist
     * but no valid agent resource).
     *
     * @param userId user id
     * @param groups JWT organization ids or null
     * @param authorization {@code Authorization} header, or null
     * @return {@code {"contexts": [...], "empty_reason": str | null}}
     */
    public Map<String, Object> listAccessibleContextsWithMeta(String userId, List<?> groups, String authorization) {
        ContextResult result = listAccessibleContextsInternal(userId, groups, authorization);
        String emptyReason = null;
        if (result.contexts().isEmpty()) {
            emptyReason = result.matched() > 0 ? "no_agent_template" : "no_grant";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contexts", result.contexts());
        out.put("empty_reason", emptyReason);
        return out;
    }

    /** Contexts plus the number of granted combinations before filtering. */
    private record ContextResult(List<Map<String, Object>> contexts, int matched) {
    }

    /**
     * Returns {@code (contexts, number of granted combinations before filtering)}.
     *
     * <p>Business keys are ids: {@code bot_id} / {@code group_id} / {@code user_id} / {@code cluster_id}.
     * {@code agent_id} is the reversible base62 encoding of {@code runtime_template_id} +
     * {@code agent_template_id} (43 characters, see {@link AgentIdentity}); it is empty when it cannot be derived.
     * The name is the resource configuration name {@code resource_name} (default {@code bot_id}). Every granted
     * combination is returned without depending on the manager agent template ({@code agent_definition}); the
     * runtime template is resolved first-fit by {@code (priority ASC, scope_id ASC)}, matching Runtime routing.
     */
    private ContextResult listAccessibleContextsInternal(String userId, List<?> groups, String authorization) {
        String uid = userId == null ? "" : userId.strip();
        if (uid.isEmpty()) {
            return new ContextResult(new ArrayList<>(), 0);
        }
        Set<String> jwtGroups = cleanGroups(groups);
        // Look up the organization directory first (ids and names at once); intersect with the JWT groups so the
        // token stays authoritative for authorization.
        List<Map<String, String>> orgs = loadOrgs(authorization);
        if (!orgs.isEmpty() && !jwtGroups.isEmpty()) {
            List<Map<String, String>> filtered = new ArrayList<>();
            for (Map<String, String> org : orgs) {
                if (jwtGroups.contains(org.get("group_id"))) {
                    filtered.add(org);
                }
            }
            orgs = filtered;
        }
        List<String[]> candidateGroups = new ArrayList<>();
        Set<String> memberGroups;
        if (!orgs.isEmpty()) {
            memberGroups = new LinkedHashSet<>();
            for (Map<String, String> org : orgs) {
                candidateGroups.add(new String[] {org.get("group_id"), org.get("group_name")});
                memberGroups.add(org.get("group_id"));
            }
        } else if (!jwtGroups.isEmpty()) {
            TreeSet<String> sorted = new TreeSet<>(PY_STR_ORDER);
            sorted.addAll(jwtGroups);
            for (String gid : sorted) {
                candidateGroups.add(new String[] {gid, gid});
            }
            memberGroups = jwtGroups;
        } else {
            candidateGroups.add(new String[] {NO_ORG_GROUP_ID, NO_ORG_GROUP_NAME});
            memberGroups = new HashSet<>();
        }

        Set<String> admitted = admittedInstanceIds(uid, memberGroups);
        if (admitted.isEmpty()) {
            return new ContextResult(new ArrayList<>(), 0);
        }

        Map<String, String> nameByJid = instanceDisplayNames(admitted);
        Map<String, Map<String, Boolean>> templateFlags = agentTemplateFlags();
        Set<List<String>> seen = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        int matched = 0;
        TreeSet<String> sortedJids = new TreeSet<>(PY_STR_ORDER);
        sortedJids.addAll(admitted);
        for (String jid : sortedJids) {
            List<Map<String, Object>> rows = handler.listRecords(GRANT, Map.of("cluster_id", jid), CAP, 0);
            String clusterName = nameByJid.getOrDefault(jid, "");
            if (clusterName.isEmpty()) {
                clusterName = jid;
            }
            List<Map<String, Object>> scopeIndex = rows.isEmpty()
                    ? List.of()
                    : runtimeConfigSync.buildServiceScopeIndex(handler, jid);
            for (Map<String, Object> r : rows) {
                if (!truthy(g(r, "enabled", Boolean.TRUE)) || grantExpired(g(r, "expires_at"))) {
                    continue;
                }
                String botId = str(g(r, "resource_id")).strip();
                if (botId.isEmpty()) {
                    continue;
                }
                Object expr = g(r, "match_expr");
                String agentTemplateId = str(g(r, "ref_template_id")).strip();
                String resourceName = str(g(r, "resource_name")).strip();
                for (String[] candidate : candidateGroups) {
                    String groupId = candidate[0];
                    String groupName = candidate[1];
                    if (!MatchExpr.evaluateMatchExpr(expr, uid, groupId, "")) {
                        continue;
                    }
                    List<String> key = List.of(botId, groupId, uid, jid);
                    if (!seen.add(key)) {
                        continue;
                    }
                    matched++;
                    String runtimeTemplateId = RuntimeConfigSync.resolveServiceTemplateId(scopeIndex, uid, groupId,
                            botId);
                    String agentId = AgentIdentity.tryBuildAgentIdentity(runtimeTemplateId, agentTemplateId)
                            .map(Map.Entry::getKey)
                            .orElse("");
                    String agentName = resourceName.isEmpty() ? botId : resourceName;
                    Map<String, Boolean> flags = templateFlags.getOrDefault(agentTemplateId, Map.of());
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("bot_id", botId);
                    item.put("group_id", groupId);
                    item.put("user_id", uid);
                    item.put("cluster_id", jid);
                    item.put("runtime_template_id", runtimeTemplateId);
                    item.put("agent_template_id", agentTemplateId);
                    item.put("agent_id", agentId);
                    item.put("agent_name", agentName);
                    item.put("resource_name", resourceName);
                    item.put("allow_local_skill_upload", Boolean.TRUE.equals(flags.get("allow_local_skill_upload")));
                    item.put("allow_skill_publish", Boolean.TRUE.equals(flags.get("allow_skill_publish")));
                    item.put("allow_custom_connector", Boolean.TRUE.equals(flags.get("allow_custom_connector")));
                    item.put("group_name", groupName);
                    item.put("cluster_name", clusterName);
                    out.add(item);
                }
            }
        }
        // The user plane dropdown shows agent_name (resource name, default bot_id); sort by it so the API order
        // matches the display order.
        Comparator<Map<String, Object>> order = Comparator.comparing((Map<String, Object> x) -> str(x.get(
                "agent_name")), PY_STR_ORDER);
        for (String field : List.of("group_name", "cluster_name", "bot_id", "group_id", "cluster_id")) {
            order = order.thenComparing(x -> str(x.get(field)), PY_STR_ORDER);
        }
        out.sort(order);
        return new ContextResult(out, matched);
    }

    /** Extension switches of the agent configuration templates; missing or invalid values count as false. */
    private Map<String, Map<String, Boolean>> agentTemplateFlags() {
        List<Map<String, Object>> rows = handler.listRecords(AGENT_TEMPLATE, Map.of(), CAP, 0);
        Map<String, Map<String, Boolean>> flags = new HashMap<>();
        for (Map<String, Object> row : rows) {
            String templateId = str(g(row, "template_id")).strip();
            if (templateId.isEmpty()) {
                continue;
            }
            Object data = g(row, "data");
            if (data instanceof String text) {
                try {
                    data = objectMapper.readValue(text, Object.class);
                } catch (JsonProcessingException exc) {
                    data = null;
                }
            }
            Map<?, ?> payload = data instanceof Map<?, ?> m ? m : Map.of();
            Map<String, Boolean> entry = new LinkedHashMap<>();
            entry.put("allow_local_skill_upload", Boolean.TRUE.equals(payload.get("upload_local_skill")));
            entry.put("allow_skill_publish", Boolean.TRUE.equals(payload.get("allow_skill_publish")));
            entry.put("allow_custom_connector", Boolean.TRUE.equals(payload.get("allow_custom_connector")));
            flags.put(templateId, entry);
        }
        return flags;
    }

    /** {@code cluster_id} to {@code cluster_name} (falls back to the id). */
    private Map<String, String> instanceDisplayNames(Set<String> jids) {
        if (jids.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> rows = handler.listRecords(INSTANCE_INFO, Map.of(), CAP, 0);
        Map<String, String> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            String jid = str(g(r, "cluster_id")).strip();
            if (!jids.contains(jid)) {
                continue;
            }
            String name = str(g(r, "cluster_name")).strip();
            out.put(jid, name.isEmpty() ? jid : name);
        }
        return out;
    }

    private Set<String> admittedInstanceIds(String userId, Set<String> memberGroups) {
        Set<String> allowed = new LinkedHashSet<>();
        Map<String, List<String>> userMap = instanceGrants.listInstancesFor(SUBJECT_USER, List.of(userId));
        allowed.addAll(userMap.getOrDefault(userId, List.of()));
        if (!memberGroups.isEmpty()) {
            Map<String, List<String>> orgMap = instanceGrants.listInstancesFor(SUBJECT_ORG,
                    new ArrayList<>(memberGroups));
            for (List<String> ids : orgMap.values()) {
                allowed.addAll(ids);
            }
        }
        Set<String> result = new LinkedHashSet<>();
        for (String jid : allowed) {
            if (instanceGrants.isAdmitted(jid, userId, memberGroups)) {
                result.add(jid);
            }
        }
        return result;
    }

    /**
     * Whether the current user has {@code instance_grant} admission to the given cluster.
     *
     * @param userId user id
     * @param clusterId cluster id
     * @param groups JWT organization ids or null
     * @return true when admitted
     */
    public boolean userCanAccessInstance(String userId, String clusterId, List<?> groups) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            return false;
        }
        Set<String> memberGroups = cleanGroups(groups);
        Set<String> admitted = admittedInstanceIds(userId == null ? "" : userId.strip(), memberGroups);
        return admitted.contains(jid);
    }

    /**
     * Whether the current user may submit for the given triple + cluster (same admission as agent-contexts).
     *
     * @param userId user id
     * @param clusterId cluster id
     * @param groupId group id
     * @param botId bot id
     * @param groups JWT organization ids or null
     * @param authorization {@code Authorization} header, or null
     * @return true when the context is accessible
     */
    public boolean userCanAccessContext(String userId, String clusterId, String groupId, String botId,
            List<?> groups, String authorization) {
        String uid = userId == null ? "" : userId.strip();
        String jid = clusterId == null ? "" : clusterId.strip();
        String gid = groupId == null ? "" : groupId.strip();
        String bid = botId == null ? "" : botId.strip();
        if (uid.isEmpty() || jid.isEmpty() || bid.isEmpty()) {
            return false;
        }
        List<Map<String, Object>> contexts = listAccessibleContexts(uid, groups, authorization);
        for (Map<String, Object> item : contexts) {
            if (str(item.get("cluster_id")).equals(jid)
                    && str(item.get("bot_id")).equals(bid)
                    && str(item.get("group_id")).equals(gid)) {
                return true;
            }
        }
        return false;
    }
}
