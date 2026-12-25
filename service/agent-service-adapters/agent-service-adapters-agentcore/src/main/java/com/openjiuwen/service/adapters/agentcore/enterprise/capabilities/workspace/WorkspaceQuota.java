/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.MatchExpressions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The workspace quota of a tenant: which policy applies, how full the profile is, and whether a write still
 * fits (port of the Python {@code quota.py}).
 *
 * <p>The quota is a feature of the enterprise edition and is on unless {@code WORKSPACE_QUOTA_ENABLED} turns
 * it off. The policies come from the gateway database and are read again at most every two seconds; when the
 * database cannot be read, the policies read last stay in use. A policy applies to the requests its
 * {@code match_expr} matches; of those, the one with the smallest {@code priority} wins. Without a policy the
 * fallback limit of {@value #DEFAULT_FALLBACK_LIMIT_BYTES} bytes applies, which
 * {@code AGENT_WORKSPACE_QUOTA_DEFAULT_LIMIT_BYTES} can change.
 *
 * <p>A write is refused when the profile is at or above the hard threshold, or when the write would take it
 * there.
 *
 * @since 2026-12-23
 */
public final class WorkspaceQuota {
    /** Error the agent reports when a write is refused. */
    public static final String WORKSPACE_QUOTA_EXCEEDED = "WORKSPACE_QUOTA_EXCEEDED";

    /** Limit that applies when no policy does. */
    public static final long DEFAULT_FALLBACK_LIMIT_BYTES = 10L * 1024 * 1024 * 1024 * 1024;

    /** Name of the fallback policy in a snapshot. */
    public static final String FALLBACK_POLICY_ID = "local_default";

    /** Environment variable that overrides the fallback limit. */
    public static final String FALLBACK_LIMIT_ENVIRONMENT = "AGENT_WORKSPACE_QUOTA_DEFAULT_LIMIT_BYTES";

    /** Environment variable that turns the quota on or off; the enterprise edition has it on by default. */
    public static final String FEATURE_ENABLED_ENVIRONMENT = "WORKSPACE_QUOTA_ENABLED";

    /** A policy limit of this value means no limit. */
    public static final long UNLIMITED_LIMIT_BYTES = -1L;

    /** How long the policies read from the gateway database stay in use. */
    static final Duration POLICY_TTL = Duration.ofSeconds(2);

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceQuota.class);
    private static final Set<String> TRUTHY = Set.of("1", "true", "yes", "on");
    private static final Map<String, String> NO_IDENTITY = Map.of();

    private final boolean isEnabled;
    private final Supplier<List<Map<String, Object>>> policies;
    private final Function<String, String> environment;
    private final java.time.Clock clock;
    private volatile List<Map<String, Object>> cachedPolicies = List.of();
    private volatile Instant policiesReadAt = Instant.EPOCH;
    private final Object reload = new Object();

    /**
     * Creates the quota of one process.
     *
     * @param isEnterprise whether the process runs the enterprise edition; the quota is off otherwise
     * @param policies reads the enabled policies from the gateway database
     * @param environment the environment variables
     */
    public WorkspaceQuota(boolean isEnterprise, Supplier<List<Map<String, Object>>> policies,
            Function<String, String> environment) {
        this(isEnterprise, policies, environment, java.time.Clock.systemUTC());
    }

    /**
     * Creates the quota with a caller-supplied clock, for tests.
     *
     * @param isEnterprise whether the process runs the enterprise edition
     * @param policies reads the enabled policies from the gateway database
     * @param environment the environment variables
     * @param clock the time the policy cache age reads
     */
    WorkspaceQuota(boolean isEnterprise, Supplier<List<Map<String, Object>>> policies,
            Function<String, String> environment, java.time.Clock clock) {
        this.isEnabled = isEnterprise && switchOn(environment.apply(FEATURE_ENABLED_ENVIRONMENT));
        this.policies = Objects.requireNonNull(policies, "policies is required");
        this.environment = Objects.requireNonNull(environment, "environment is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
        // The cache starts empty and expired, so the first snapshot reads the policies.
        this.policiesReadAt = clock.instant().minus(POLICY_TTL);
    }

    /**
     * Whether one write may go ahead.
     *
     * @param isAllowed whether the write is within the quota
     * @param status how full the profile is
     * @param detail {@link #WORKSPACE_QUOTA_EXCEEDED} when the write is refused, else {@code null}
     * @param snapshot the quota the decision was made from
     */
    public record Decision(boolean isAllowed, Status status, String detail, Snapshot snapshot) {
    }

    /**
     * Returns whether writes are checked against a quota.
     *
     * @return whether writes are checked against a quota
     */
    public boolean isEnabled() {
        return isEnabled;
    }

    /**
     * Computes the quota of a profile.
     *
     * @param identity the identity of the request, with {@code user_id}, {@code group_id} and {@code bot_id}
     * @param usedBytes the bytes the profile uses
     * @return the quota that applies to the identity
     */
    public Snapshot snapshot(Map<String, String> identity, long usedBytes) {
        Map<String, Object> policy = pickPolicy(identity == null ? NO_IDENTITY : identity);
        if (policy == null) {
            return compute(usedBytes, fallbackLimit(), 80, 100, FALLBACK_POLICY_ID);
        }
        return compute(usedBytes, whole(policy.get("limit_bytes"), 0L), (int) whole(policy.get("soft_percent"), 80L),
                (int) whole(policy.get("hard_percent"), 100L), text(policy.get("policy_id")));
    }

    /**
     * Decides whether a write of the given size may go ahead.
     *
     * @param snapshot the quota of the profile
     * @param additionalBytes the bytes the write adds to the profile
     * @return the decision
     */
    public static Decision evaluate(Snapshot snapshot, long additionalBytes) {
        if (snapshot.isUnlimited() || additionalBytes <= 0) {
            return new Decision(true, snapshot.status(), null, snapshot);
        }
        long hardBytes = snapshot.limitBytes() <= 0 ? 0
                : snapshot.limitBytes() * snapshot.hardPercent() / 100L;
        if (snapshot.status() == Status.BLOCK || snapshot.usedBytes() + additionalBytes > hardBytes) {
            return new Decision(false, snapshot.status(), WORKSPACE_QUOTA_EXCEEDED, snapshot);
        }
        return new Decision(true, snapshot.status(), null, snapshot);
    }

    /**
     * Estimates how many bytes a text write adds to the profile: the size of the new content, minus the size
     * of the file it replaces.
     *
     * @param target the file that is written
     * @param content the content that is written
     * @param shouldAppend whether the content is appended instead of replacing the file
     * @return the bytes the write adds
     */
    public static long estimateWrite(Path target, byte[] content, boolean shouldAppend) {
        long newSize = Math.max(0, content.length);
        if (shouldAppend) {
            return newSize;
        }
        long oldSize;
        try {
            oldSize = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) ? Files.size(target) : 0;
        } catch (java.io.IOException error) {
            oldSize = 0;
        }
        return Math.max(0, newSize - Math.max(0, oldSize));
    }

    /**
     * The bytes of a text written with UTF-8.
     *
     * @param text the text to encode
     * @return the bytes of the text
     */
    public static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The bytes a {@code write_file} call adds before the quota check: the content with the leading and
     * trailing newline the file operation writes for a text mode, encoded as the call names.
     *
     * @param arguments the arguments of the write tool call
     * @return the bytes the write carries
     */
    public static byte[] writePayload(Map<String, Object> arguments) {
        Object rawContent = arguments.getOrDefault("content", "");
        if (rawContent instanceof byte[] bytes) {
            return bytes;
        }
        String payload = String.valueOf(rawContent);
        String mode = String.valueOf(arguments.getOrDefault("mode", "text"));
        boolean shouldPrependNewline = !arguments.containsKey("prepend_newline")
                || Boolean.TRUE.equals(arguments.get("prepend_newline"));
        boolean shouldAppendNewline = Boolean.TRUE.equals(arguments.get("append_newline"));
        if ("text".equals(mode) && !(rawContent instanceof byte[])) {
            if (shouldPrependNewline) {
                payload = "\n" + payload;
            }
            if (shouldAppendNewline) {
                payload = payload + "\n";
            }
        }
        return encode(payload, arguments.get("encoding") == null ? "utf-8" : String.valueOf(arguments.get("encoding")));
    }

    /**
     * The bytes of a text written in the encoding the write names; an unknown encoding falls back to UTF-8,
     * as the Python estimator does.
     *
     * @param text the text
     * @param encoding the encoding name, blank for UTF-8
     * @return the encoded bytes
     */
    public static byte[] encode(String text, String encoding) {
        if (encoding == null || encoding.isBlank()) {
            return utf8(text);
        }
        try {
            return text.getBytes(java.nio.charset.Charset.forName(encoding));
        } catch (java.nio.charset.IllegalCharsetNameException
                 | java.nio.charset.UnsupportedCharsetException error) {
            return utf8(text);
        }
    }

    /**
     * Computes the status of a profile from its usage, limit and thresholds.
     *
     * @param usedBytes the bytes the profile uses
     * @param limitBytes the limit
     * @param softPercent the threshold {@code warn} starts at
     * @param hardPercent the threshold {@code block} starts at
     * @param sourcePolicyId the policy that applies
     * @return the snapshot
     */
    public static Snapshot compute(long usedBytes, long limitBytes, int softPercent, int hardPercent,
            String sourcePolicyId) {
        long used = Math.max(0, usedBytes);
        int soft = softPercent;
        int hard = Math.max(hardPercent, soft + 1);
        if (limitBytes == UNLIMITED_LIMIT_BYTES) {
            return new Snapshot(used, UNLIMITED_LIMIT_BYTES, 0.0D, Status.OK, sourcePolicyId, soft, hard, true);
        }
        long limit = Math.max(0, limitBytes);
        if (limit == 0) {
            return new Snapshot(used, 0, used == 0 ? 0.0D : 100.0D, Status.BLOCK, sourcePolicyId, soft, hard,
                    false);
        }
        double percent = used * 100.0D / limit;
        Status status = used >= limit * hard / 100.0D ? Status.BLOCK
                : used >= limit * soft / 100.0D ? Status.WARN : Status.OK;
        return new Snapshot(used, limit, Math.round(percent * 10_000D) / 10_000D, status, sourcePolicyId, soft,
                hard, false);
    }

    /**
     * Drops the policies read so far; the next snapshot reads them again.
     */
    public void invalidate() {
        synchronized (reload) {
            cachedPolicies = List.of();
            policiesReadAt = Instant.EPOCH;
        }
    }

    /**
     * The policy that applies to an identity: of those it matches, the one with the smallest priority.
     *
     * @param identity the identity of a request, as {@link #identityOf} writes it
     * @return the policy that applies, {@code null} when none matches
     */
    private Map<String, Object> pickPolicy(Map<String, String> identity) {
        Map<String, Object> best = null;
        long bestPriority = 0L;
        for (Map<String, Object> policy : currentPolicies()) {
            if (!truthy(policy.get("enabled"), true)) {
                continue;
            }
            try {
                if (!MatchExpressions.matches(policy.get("match_expr"), identity)) {
                    continue;
                }
            } catch (IllegalArgumentException error) {
                LOG.debug("[workspace.quota] policy {} skipped: {}", policy.get("policy_id"), error.getMessage());
                continue;
            }
            long priority = whole(policy.get("priority"), 0L);
            if (best == null || priority < bestPriority) {
                best = policy;
                bestPriority = priority;
            }
        }
        return best;
    }

    /**
     * The policies read at most two seconds ago; a failed read keeps the policies read before.
     *
     * @return the policies read so far, empty when the quota is off
     */
    private List<Map<String, Object>> currentPolicies() {
        return reloadPolicies(false);
    }

    /**
     * Reads the policies again, as the start-up and a configuration refresh of the process do.
     *
     * @param isForce {@code true} reads even when the policies read before are younger than two seconds
     * @return the policies in use after the read; a failed read returns the policies read before
     */
    public List<Map<String, Object>> reloadPolicies(boolean isForce) {
        if (!isEnabled) {
            return List.of();
        }
        synchronized (reload) {
            Instant now = clock.instant();
            if (!isForce && Duration.between(policiesReadAt, now).compareTo(POLICY_TTL) < 0) {
                return cachedPolicies;
            }
            try {
                cachedPolicies = List.copyOf(policies.get());
            } catch (RuntimeException error) {
                // The policies read last stay in use until the database answers again.
                LOG.warn("[workspace.quota] reading workspace_quota_policy failed: {}", error.getMessage());
            }
            policiesReadAt = now;
            return cachedPolicies;
        }
    }

    private long fallbackLimit() {
        String raw = environment.apply(FALLBACK_LIMIT_ENVIRONMENT);
        try {
            long value = Long.parseLong(raw == null ? "" : raw.strip());
            if (value > 0) {
                return value;
            }
            LOG.warn("[workspace.quota] non-positive {}={}; using default {}", FALLBACK_LIMIT_ENVIRONMENT, raw,
                    DEFAULT_FALLBACK_LIMIT_BYTES);
        } catch (NumberFormatException error) {
            if (raw != null && !raw.strip().isEmpty()) {
                LOG.warn("[workspace.quota] invalid {}={}; using default {}", FALLBACK_LIMIT_ENVIRONMENT, raw,
                        DEFAULT_FALLBACK_LIMIT_BYTES);
            }
        }
        return DEFAULT_FALLBACK_LIMIT_BYTES;
    }

    /**
     * An unset variable keeps the feature on; only an explicit false turns it off.
     *
     * @param raw the raw value of the environment variable, {@code null} when unset
     * @return whether the feature is on
     */
    private static boolean switchOn(String raw) {
        return raw == null || raw.strip().isEmpty() || TRUTHY.contains(raw.strip().toLowerCase(Locale.ROOT));
    }

    private static boolean truthy(Object value, boolean isFallbackValue) {
        if (value == null) {
            return isFallbackValue;
        }
        if (value instanceof Boolean isParsed) {
            return isParsed;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0D;
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        return isFallbackValue;
    }

    /**
     * An integer column that may arrive as a number or as text; anything else is the default.
     *
     * @param value the column value as read
     * @param fallback the default when the column is neither a number nor numeric text
     * @return the value as a whole number, the default when it is neither a number nor numeric text
     */
    private static long whole(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException error) {
            LOG.warn("[workspace.quota] invalid policy integer {}; using default {}", value, fallback);
            return fallback;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * The fields of the identity of a request, as a policy expression names them.
     *
     * @param userId the user id of the request
     * @param groupId the group id of the request
     * @param botId the bot id of the request
     * @return the identity fields keyed by the names a policy expression uses
     */
    public static Map<String, String> identityOf(String userId, String groupId, String botId) {
        Map<String, String> identity = new java.util.LinkedHashMap<>();
        identity.put("user_id", userId == null ? "" : userId);
        identity.put("group_id", groupId == null ? "" : groupId);
        identity.put("bot_id", botId == null ? "" : botId);
        return identity;
    }

    /**
     * How full a profile is: {@code ok} below the soft threshold, {@code warn} from there,
     * {@code block} at the hard one.
     */
    public enum Status {
        OK, WARN, BLOCK
    }

    /**
     * The quota of one profile at one moment.
     *
     * @param usedBytes the bytes the profile uses
     * @param limitBytes the limit, or {@link #UNLIMITED_LIMIT_BYTES}
     * @param percent how much of the limit is used
     * @param status how full the profile is
     * @param sourcePolicyId the policy that applied
     * @param softPercent the threshold {@code warn} starts at
     * @param hardPercent the threshold {@code block} starts at
     * @param isUnlimited whether the policy sets no limit
     */
    public record Snapshot(long usedBytes, long limitBytes, double percent, Status status, String sourcePolicyId,
            int softPercent, int hardPercent, boolean isUnlimited) {
    }
}
