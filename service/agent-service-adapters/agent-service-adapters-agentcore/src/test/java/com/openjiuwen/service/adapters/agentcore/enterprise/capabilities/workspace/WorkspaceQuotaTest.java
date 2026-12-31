/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.MatchExpressions;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Verifies the port of the Python quota: the {@code match_expr} rules, the policy selection, the status and
 * the write decision, plus the usage cache.
 */
class WorkspaceQuotaTest {
    private static final Map<String, String> IDENTITY = WorkspaceQuota.identityOf("user-1", "group-1", "bot-1");

    @Test
    void matchExpressionsFollowTheGrammarTheGatewayAccepts() {
        assertThat(MatchExpressions.matches(null, IDENTITY)).isTrue();
        assertThat(MatchExpressions.matches("", IDENTITY)).isTrue();
        assertThat(MatchExpressions.matches("[]", IDENTITY)).isTrue();
        assertThat(MatchExpressions.matches(List.of(), IDENTITY)).isTrue();

        assertThat(MatchExpressions.matches("bot_id == 'bot-1'", IDENTITY)).isTrue();
        assertThat(MatchExpressions.matches("bot_id != 'bot-1'", IDENTITY)).isFalse();
        assertThat(MatchExpressions.matches("user_id == 'user-1' and bot_id in ('bot-1', 'bot-2')", IDENTITY))
                .isTrue();
        assertThat(MatchExpressions.matches("bot_id == 'other' or bot_id == 'bot-1'", IDENTITY)).isTrue();
        assertThat(MatchExpressions.matches("bot_id not in ['bot-1']", IDENTITY)).isFalse();
        assertThat(MatchExpressions.matches("group_id == \"group-1\"", IDENTITY)).isTrue();
        // A name outside the three fields is not a rule, it is an invalid one.
        assertThatThrownBy(() -> MatchExpressions.matches("agent_id == 'x'", IDENTITY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only user_id / group_id / bot_id are allowed");
        // An OR list and its JSON array string form.
        assertThat(MatchExpressions.matches(List.of("bot_id == 'x'", "bot_id == 'bot-1'"), IDENTITY)).isTrue();
        assertThat(MatchExpressions.matches("[\"bot_id == 'bot-1'\"]", IDENTITY)).isTrue();
        // A number is compared numerically.
        assertThat(MatchExpressions.matches("bot_id == 1", Map.of("bot_id", "1"))).isFalse();

        for (String forbidden : List.of("bot_id == 'x' and True or not bot_id", "agent_id == 'x'",
                "len(bot_id) > 1", "bot_id >= 'a'", "bot_id === 'bot-1'", "${bot_id}", "True + True")) {
            assertThatThrownBy(() -> MatchExpressions.matches(forbidden, IDENTITY))
                    .as(forbidden).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("invalid match_expr");
        }
    }

    @Test
    void theStatusFollowsTheLimitAndTheThresholds() {
        assertThat(WorkspaceQuota.compute(80, 100, 80, 100, "p").status()).isEqualTo(
                WorkspaceQuota.Status.WARN);
        assertThat(WorkspaceQuota.compute(100, 100, 80, 100, "p").status()).isEqualTo(
                WorkspaceQuota.Status.BLOCK);
        assertThat(WorkspaceQuota.compute(79, 100, 80, 100, "p").status()).isEqualTo(WorkspaceQuota.Status.OK);
        WorkspaceQuota.Snapshot unlimited = WorkspaceQuota.compute(999, WorkspaceQuota.UNLIMITED_LIMIT_BYTES,
                80, 100, "p");
        assertThat(unlimited.isUnlimited()).isTrue();
        assertThat(unlimited.status()).isEqualTo(WorkspaceQuota.Status.OK);
        assertThat(WorkspaceQuota.compute(5, 0, 80, 100, "p").status()).isEqualTo(WorkspaceQuota.Status.BLOCK);
    }

    @Test
    void aWriteIsRefusedAtTheHardThresholdAndWhenItWouldCrossIt() {
        WorkspaceQuota.Snapshot warn = WorkspaceQuota.compute(80, 100, 80, 100, "p");

        // A write that stays under the hard threshold is allowed, one that crosses it is not.
        assertThat(WorkspaceQuota.evaluate(warn, 10).isAllowed()).isTrue();
        assertThat(WorkspaceQuota.evaluate(warn, 21).isAllowed()).isFalse();
        assertThat(WorkspaceQuota.evaluate(warn, 21).detail()).isEqualTo(WorkspaceQuota.WORKSPACE_QUOTA_EXCEEDED);
        // A rewrite that adds nothing is allowed whatever the fill level, and a block refuses everything.
        assertThat(WorkspaceQuota.evaluate(warn, 0).isAllowed()).isTrue();
        assertThat(WorkspaceQuota.evaluate(WorkspaceQuota.compute(100, 100, 80, 100, "p"), 1).isAllowed()).isFalse();
        assertThat(WorkspaceQuota.evaluate(WorkspaceQuota.compute(50, 100, 80, 100, "p"), 10).isAllowed()).isTrue();
        assertThat(WorkspaceQuota.evaluate(WorkspaceQuota.compute(999, WorkspaceQuota.UNLIMITED_LIMIT_BYTES, 80,
                100, "p"), 10).isAllowed()).isTrue();
    }

    @Test
    void thePolicyThatAppliesIsTheSmallestPriorityAmongTheMatches() {
        List<Map<String, Object>> policies = List.of(
                policy("wide", 5, "bot_id in ('bot-2', 'bot-9')", 1000),
                policy("tight", 1, "bot_id == 'bot-1'", 200),
                policy("off", 0, "bot_id == 'bot-1'", 9999, false));
        WorkspaceQuota quota = quotaOf(true, policies);

        WorkspaceQuota.Snapshot snapshot = quota.snapshot(IDENTITY, 40);
        assertThat(snapshot.sourcePolicyId()).isEqualTo("tight");
        assertThat(snapshot.limitBytes()).isEqualTo(200);
        assertThat(snapshot.status()).isEqualTo(WorkspaceQuota.Status.OK);

        // The wide policy matches bot-2, and the tight one does not.
        assertThat(quota.snapshot(WorkspaceQuota.identityOf("user-1", "group-1", "bot-2"), 40)
                .sourcePolicyId()).isEqualTo("wide");
        assertThat(quota.snapshot(WorkspaceQuota.identityOf("user-1", "group-1", "bot-404"), 40)
                .sourcePolicyId()).isEqualTo(WorkspaceQuota.FALLBACK_POLICY_ID);
    }

    @Test
    void withoutTheFeatureOrWithoutUsablePoliciesTheFallbackApplies() {
        assertThat(quotaOf(false, List.of()).isEnabled()).isFalse();
        assertThat(quotaOf(true, List.of()).snapshot(IDENTITY, 10).sourcePolicyId()).isEqualTo(
                WorkspaceQuota.FALLBACK_POLICY_ID);
        WorkspaceQuota limited = new WorkspaceQuota(true, List::of,
                name -> WorkspaceQuota.FALLBACK_LIMIT_ENVIRONMENT.equals(name) ? "500" : null);
        assertThat(limited.snapshot(IDENTITY, 10).limitBytes()).isEqualTo(500);
        // A policy whose match_expr does not parse is skipped, not a failure.
        WorkspaceQuota broken = quotaOf(true, List.of(Map.of("policy_id", "broken", "match_expr",
                "bot_id > 'x'", "priority", 0, "limit_bytes", 10, "enabled", true)));
        assertThat(broken.snapshot(IDENTITY, 10).sourcePolicyId()).isEqualTo(WorkspaceQuota.FALLBACK_POLICY_ID);
    }

    @Test
    void aFailedPolicyReadKeepsThePoliciesReadBefore() {
        List<Map<String, Object>> policies = List.of(policy("tight", 0, "bot_id == 'bot-1'", 100));
        MutableClock clock = new MutableClock();
        WorkspaceQuota quota = new WorkspaceQuota(true, new SupplierThatFailsAfterFirstRead(policies),
                name -> null, clock);

        assertThat(quota.snapshot(IDENTITY, 0).sourcePolicyId()).isEqualTo("tight");
        // Past the policy cache lifetime the read runs again, and the gateway database is gone; the
        // snapshot still uses the policies read before.
        clock.advance(java.time.Duration.ofSeconds(3));
        assertThat(quota.snapshot(IDENTITY, 0).sourcePolicyId()).isEqualTo("tight");
    }

    static final class MutableClock extends java.time.Clock {
        private long millis;

        void advance(java.time.Duration duration) {
            millis += duration.toMillis();
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneId.of("UTC");
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            return java.time.Instant.ofEpochMilli(millis);
        }
    }

    @Test
    void theWriteEstimateCountsTheReplacedFileOnly() {
        assertThat(WorkspaceQuota.estimateWrite(Path.of("no-such-file"), new byte[300], false)).isEqualTo(300);
        assertThat(WorkspaceQuota.estimateWrite(Path.of("no-such-file"), new byte[300], true)).isEqualTo(300);
        assertThat(WorkspaceQuota.utf8("你好")).hasSize(6);
    }

    @Test
    void theUsageCacheAnswersTheLastMeasurement() {
        WorkspaceUsage usage = new WorkspaceUsage((userId, groupId, botId, usedBytes) -> { }, null);
        Path root = Path.of("profile-a").toAbsolutePath().normalize();

        assertThat(usage.cached(root)).isZero();
        assertThat(usage.hasValue(root)).isFalse();
        usage.markActive(root, new WorkspaceUsage.Identity("user-1", "group-1", "bot-1"));
        assertThat(usage.store(root, -5)).isZero();
        assertThat(usage.hasValue(root)).isTrue();
        assertThat(usage.cached(root)).isZero();
    }

    @Test
    void theReconcilerIntervalComesFromTheEnvironmentLikeThePythonOne() {
        assertThat(WorkspaceUsage.reconcileInterval(name -> null))
                .isEqualTo(WorkspaceUsage.DEFAULT_RECONCILE_INTERVAL);
        assertThat(WorkspaceUsage.reconcileInterval(name -> "0")).isNull();
        assertThat(WorkspaceUsage.reconcileInterval(name -> "1.5")).isEqualTo(java.time.Duration.ofMillis(1500));
        assertThat(WorkspaceUsage.reconcileInterval(name -> "soon"))
                .isEqualTo(WorkspaceUsage.DEFAULT_RECONCILE_INTERVAL);
    }

    private WorkspaceQuota quotaOf(boolean enterprise, List<Map<String, Object>> policies) {
        return new WorkspaceQuota(enterprise, () -> policies, name -> null);
    }

    private static Map<String, Object> policy(String id, int priority, String matchExpr, long limitBytes) {
        return policy(id, priority, matchExpr, limitBytes, true);
    }

    private static Map<String, Object> policy(String id, int priority, String matchExpr, long limitBytes,
            boolean enabled) {
        return Map.of("policy_id", id, "priority", priority, "match_expr", matchExpr, "limit_bytes", limitBytes,
                "enabled", enabled);
    }

    /** Serves the policies once and fails afterwards, the way a gateway database that went away does. */
    private static final class SupplierThatFailsAfterFirstRead implements java.util.function.Supplier<List<Map<String, Object>>> {
        private final List<Map<String, Object>> policies;
        private boolean read;

        private SupplierThatFailsAfterFirstRead(List<Map<String, Object>> policies) {
            this.policies = policies;
        }

        @Override
        public List<Map<String, Object>> get() {
            if (read) {
                throw new IllegalStateException("gateway database is gone");
            }
            read = true;
            return policies;
        }
    }

    @Test
    void aWritePayloadFollowsTheTextModeNewlinesAndTheNamedEncoding() {
        Map<String, Object> defaults = new java.util.LinkedHashMap<>();
        defaults.put("content", "hello");
        assertThat(new String(WorkspaceQuota.writePayload(defaults), java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("\nhello");

        Map<String, Object> noLeadingNewline = new java.util.LinkedHashMap<>();
        noLeadingNewline.put("content", "hello");
        noLeadingNewline.put("prepend_newline", false);
        noLeadingNewline.put("append_newline", true);
        assertThat(new String(WorkspaceQuota.writePayload(noLeadingNewline),
                java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("hello\n");

        Map<String, Object> binary = new java.util.LinkedHashMap<>();
        binary.put("content", new byte[] {1, 2, 3});
        binary.put("mode", "binary");
        assertThat(WorkspaceQuota.writePayload(binary)).containsExactly(1, 2, 3);

        Map<String, Object> utf16 = new java.util.LinkedHashMap<>();
        utf16.put("content", "hello");
        utf16.put("prepend_newline", false);
        utf16.put("encoding", "UTF-16BE");
        assertThat(WorkspaceQuota.writePayload(utf16)).hasSize(10);
    }
}
