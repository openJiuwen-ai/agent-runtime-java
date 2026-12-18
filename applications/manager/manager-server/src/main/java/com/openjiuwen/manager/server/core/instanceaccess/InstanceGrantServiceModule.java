/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceaccess;

import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/instance_access/instance_grant_service.py.
 *
 * <p>Module-level constants and functions of the instance admission binding service ({@code instance_grant},
 * merging the former {@code user_gateway} / {@code org_gateway}). Pure helpers ({@link #normalizeLoginPolicy},
 * {@link #grantOut}, the activity checks, the gateway-service factories) are {@code static}; the functions that
 * write to the database ({@code ensure_instance_grant}, {@code auto_bind_from_match_expr}) are instance methods of
 * this bean. Both keep the Python signature that takes the handler explicitly, plus a convenience overload that uses
 * the injected handler.
 *
 * @since 2026-12-18
 */
@Component
public class InstanceGrantServiceModule {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceGrantServiceModule.class);

    /** Subject type of a user binding. */
    public static final String SUBJECT_USER = "user";

    /** Subject type of an organisation binding. */
    public static final String SUBJECT_ORG = "org";

    /** Login policy that admits the subject. */
    public static final String LOGIN_POLICY_ALLOW = "allow";

    /** Login policy that denies the subject (deny wins over allow). */
    public static final String LOGIN_POLICY_DENY = "deny";

    /** Accepted login policies (Python {@code _VALID_LOGIN_POLICIES}). */
    public static final Set<String> VALID_LOGIN_POLICIES = Set.of(LOGIN_POLICY_ALLOW, LOGIN_POLICY_DENY);

    /** Table name (Python {@code _TABLE}). */
    static final String TABLE = InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF.tableName();

    /** Upper bound of listed rows (Python {@code _CAP}). */
    static final int CAP = 100_000;

    /** Python {@code str(sorted(_VALID_LOGIN_POLICIES))}. */
    private static final String SORTED_POLICIES_REPR = "['allow', 'deny']";

    private final DbHandler handler;

    private final Clock clock;

    /**
     * Creates the module with the system UTC clock.
     *
     * @param handler database handler (Python {@code get_db_handler()})
     */
    public InstanceGrantServiceModule(DbHandler handler) {
        this(handler, Clock.systemUTC());
    }

    /**
     * Creates the module bean.
     *
     * @param handler database handler (Python {@code get_db_handler()})
     * @param clock time source for {@code utc_now()} (creation and update timestamps)
     */
    @Autowired
    public InstanceGrantServiceModule(DbHandler handler, Clock clock) {
        this.handler = handler;
        this.clock = clock;
    }

    /**
     * Python {@code _g(row, key, default=None)}: column value or {@code null} when the column is absent.
     *
     * @param row result row
     * @param key column name
     * @return the value or {@code null}
     */
    static Object g(Map<String, Object> row, String key) {
        return row == null ? null : row.get(key);
    }

    /**
     * Python {@code normalize_login_policy(value, default=...)}.
     *
     * @param value raw value, may be {@code null}
     * @param defaultValue value used when {@code value} is {@code null}
     * @return the lower-case policy
     * @throws IllegalArgumentException when the policy is not {@code allow} or {@code deny}
     */
    public static String normalizeLoginPolicy(Object value, String defaultValue) {
        String raw = String.valueOf(value != null ? value : defaultValue).strip().toLowerCase(Locale.ROOT);
        if (!VALID_LOGIN_POLICIES.contains(raw)) {
            throw new IllegalArgumentException("login_policy must be one of " + SORTED_POLICIES_REPR);
        }
        return raw;
    }

    /**
     * Python {@code normalize_login_policy(value)} with the default {@code allow}.
     *
     * @param value raw value, may be {@code null}
     * @return the lower-case policy
     * @throws IllegalArgumentException when the policy is not {@code allow} or {@code deny}
     */
    public static String normalizeLoginPolicy(Object value) {
        return normalizeLoginPolicy(value, LOGIN_POLICY_ALLOW);
    }

    /**
     * Python {@code _login_policy_of(row)}: invalid stored values fall back to {@code allow}.
     *
     * @param row grant row
     * @return the effective policy
     */
    static String loginPolicyOf(Map<String, Object> row) {
        try {
            return normalizeLoginPolicy(g(row, "login_policy"), LOGIN_POLICY_ALLOW);
        } catch (IllegalArgumentException exc) {
            return LOGIN_POLICY_ALLOW;
        }
    }

    /**
     * Python {@code _grant_expired(expires_at)}: naive datetimes are UTC; unparsable values never expire.
     *
     * @param expiresAt stored expiry value
     * @param clock time source for {@code utc_now()}
     * @return whether the expiry is at or before now
     */
    static boolean grantExpired(Object expiresAt, Clock clock) {
        if (expiresAt == null) {
            return false;
        }
        Optional<Instant> expiry = toInstant(expiresAt);
        if (expiry.isEmpty()) {
            return false;
        }
        Instant now = clock.instant();
        return !expiry.get().isAfter(now);
    }

    /**
     * Python {@code _active(row)}: enabled (absent column counts as enabled) and not expired.
     *
     * @param row grant row
     * @param clock time source for {@code utc_now()}
     * @return whether the grant is active
     */
    static boolean active(Map<String, Object> row, Clock clock) {
        return enabledOf(row) && !grantExpired(g(row, "expires_at"), clock);
    }

    /**
     * Python {@code grant_out(row)}: API view of one grant row.
     *
     * @param row grant row
     * @return the serialisable grant
     */
    public static Map<String, Object> grantOut(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", g(row, "id"));
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("subject_type", g(row, "subject_type"));
        out.put("subject_id", g(row, "subject_id"));
        out.put("granted_by", g(row, "granted_by"));
        out.put("login_policy", loginPolicyOf(row));
        out.put("expires_at", Utils.isoDatetime(g(row, "expires_at")));
        out.put("enabled", enabledOf(row));
        out.put("data", g(row, "data"));
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }

    /**
     * Python {@code ensure_instance_grant(...)}: inserts a grant unless one exists for the subject.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @param subjectType {@link #SUBJECT_USER} or {@link #SUBJECT_ORG}
     * @param subjectId user or group id (blank ids are ignored)
     * @param options grant attributes
     * @throws IllegalArgumentException when the login policy is invalid
     */
    public void ensureInstanceGrant(DbHandler handler, String clusterId, String subjectType, Object subjectId,
            GrantOptions options) {
        String sid = String.valueOf(subjectId).strip();
        if (sid.isEmpty()) {
            return;
        }
        String policy = normalizeLoginPolicy(options.loginPolicy());
        Map<String, Object> filters = subjectFilters(clusterId, subjectType, sid);
        if (handler.get(TABLE, filters).isPresent()) {
            return;
        }
        Object now = Utils.utcNow(clock);
        Map<String, Object> data = new LinkedHashMap<>(filters);
        data.put("granted_by", Utils.stripOptional(options.grantedBy()));
        data.put("login_policy", policy);
        data.put("expires_at", options.expiresAt());
        data.put("enabled", options.enabled());
        data.put("created_at", now);
        data.put("updated_at", now);
        handler.create(TABLE, data);
    }

    /**
     * Python {@code ensure_instance_grant(handler, cluster_id, subject_type, subject_id)} with default attributes.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @param subjectType subject type
     * @param subjectId subject id
     */
    public void ensureInstanceGrant(DbHandler handler, String clusterId, String subjectType, Object subjectId) {
        ensureInstanceGrant(handler, clusterId, subjectType, subjectId, GrantOptions.defaults());
    }

    /**
     * Python {@code auto_bind_from_match_expr(handler, cluster_id, expr)}: writes grants for the
     * {@code user_id} / {@code group_id} equality binds of a match expression.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @param expr match expression (string, list or free-form value)
     */
    public void autoBindFromMatchExpr(DbHandler handler, String clusterId, Object expr) {
        for (Map.Entry<String, String> bind : MatchExpr.iterEqualityBinds(expr)) {
            String name = bind.getKey();
            String value = bind.getValue();
            if ("group_id".equals(name)) {
                ensureInstanceGrant(handler, clusterId, SUBJECT_ORG, value);
            } else if ("user_id".equals(name)) {
                ensureInstanceGrant(handler, clusterId, SUBJECT_USER, value);
            } else {
                // Other names carry no admission binding.
                LOG.debug("match_expr bind {} ignored for instance admission", name);
            }
        }
    }

    /**
     * {@link #autoBindFromMatchExpr(DbHandler, String, Object)} on the injected handler.
     *
     * @param clusterId instance id
     * @param expr match expression
     */
    public void autoBindFromMatchExpr(String clusterId, Object expr) {
        autoBindFromMatchExpr(handler, clusterId, expr);
    }

    /**
     * Python {@code user_gateway_service(handler)}.
     *
     * @param handler database handler
     * @return the user-binding view
     */
    public static GatewayBindingService userGatewayService(DbHandler handler) {
        return new GatewayBindingService(handler, SUBJECT_USER);
    }

    /**
     * Python {@code org_gateway_service(handler)}.
     *
     * @param handler database handler
     * @return the organisation-binding view
     */
    public static GatewayBindingService orgGatewayService(DbHandler handler) {
        return new GatewayBindingService(handler, SUBJECT_ORG);
    }

    static Map<String, Object> subjectFilters(String clusterId, String subjectType, String subjectId) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("subject_type", subjectType);
        filters.put("subject_id", subjectId);
        return filters;
    }

    /** Python {@code bool(_g(row, "enabled", True))}: a missing column counts as enabled. */
    static boolean enabledOf(Map<String, Object> row) {
        if (row == null || !row.containsKey("enabled")) {
            return true;
        }
        return truthy(row.get("enabled"));
    }

    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence text) {
            return text.length() > 0;
        }
        return true;
    }

    /** Converts a stored datetime value to an instant; naive values are UTC (Python {@code replace(tzinfo=utc)}). */
    private static Optional<Instant> toInstant(Object value) {
        if (value instanceof Instant instant) {
            return Optional.of(instant);
        }
        if (value instanceof OffsetDateTime odt) {
            return Optional.of(odt.toInstant());
        }
        if (value instanceof ZonedDateTime zdt) {
            return Optional.of(zdt.toInstant());
        }
        if (value instanceof LocalDateTime ldt) {
            return Optional.of(ldt.toInstant(ZoneOffset.UTC));
        }
        if (value instanceof java.sql.Timestamp ts) {
            // JDBC drivers read naive DATETIME columns in the JVM zone; the stored wall clock is UTC.
            return Optional.of(ts.toLocalDateTime().toInstant(ZoneOffset.UTC));
        }
        if (value instanceof Date date) {
            return Optional.of(date.toInstant());
        }
        if (value instanceof CharSequence text) {
            return parseIso(text.toString());
        }
        return Optional.empty();
    }

    /** Python {@code datetime.fromisoformat(s.replace("Z", "+00:00"))}; parse errors yield empty. */
    private static Optional<Instant> parseIso(String text) {
        String normalized = text.replace("Z", "+00:00");
        if (normalized.length() > 10 && normalized.charAt(10) == ' ') {
            normalized = normalized.substring(0, 10) + "T" + normalized.substring(11);
        }
        try {
            TemporalAccessor parsed = java.time.format.DateTimeFormatter.ISO_DATE_TIME.parseBest(normalized,
                    OffsetDateTime::from, LocalDateTime::from);
            if (parsed instanceof OffsetDateTime odt) {
                return Optional.of(odt.toInstant());
            }
            return Optional.of(((LocalDateTime) parsed).toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException exc) {
            try {
                return Optional.of(LocalDate.parse(normalized).atStartOfDay().toInstant(ZoneOffset.UTC));
            } catch (DateTimeParseException inner) {
                return Optional.empty();
            }
        }
    }

    /**
     * Keyword arguments of {@code ensure_instance_grant} / {@code bind}.
     *
     * @param grantedBy admin user id that grants, may be {@code null}
     * @param loginPolicy {@code allow} or {@code deny}
     * @param expiresAt expiry, {@code null} for never
     * @param enabled whether the grant is enabled
     */
    public record GrantOptions(String grantedBy, String loginPolicy, OffsetDateTime expiresAt, boolean enabled) {
        /**
         * Applies the Python defaults for a {@code null} policy.
         */
        public GrantOptions {
            if (loginPolicy == null) {
                loginPolicy = LOGIN_POLICY_ALLOW;
            }
        }

        /**
         * Python defaults: no grantor, {@code allow}, no expiry, enabled.
         *
         * @return default options
         */
        public static GrantOptions defaults() {
            return new GrantOptions(null, LOGIN_POLICY_ALLOW, null, true);
        }

        /**
         * Copy with a normalised policy.
         *
         * @param policy normalised policy
         * @return the copy
         */
        GrantOptions withLoginPolicy(String policy) {
            return new GrantOptions(grantedBy, policy, expiresAt, enabled);
        }
    }
}
