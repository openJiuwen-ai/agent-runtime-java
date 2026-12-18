/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agentruntime.Util;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Port of tests/evaluation/test_rules.py: pure rule engine, static / dynamic trigger and non-trigger bounds.
 *
 * @since 2026-12-18
 */
class RulesTest {
    private static final String[] BASE_KEYS = {"p", "i", "d", "s", "w", "rt", "ef", "eq", "en", "ad", "ar", "rc",
        "dd"};

    /** A healthy active scope by default; tests override single fields through the copy helpers. */
    private static final class ViewBuilder {
        private String scopeId = "s1";
        private LocalDateTime expiresAt;
        private int scopeConcurrency = 3;
        private int podConcurrency = 2;
        private int sessionTtl = 60;
        private int minIdlePods = 1;
        private int maxPods = 2;
        private String phase = "active";
        private int rmMinIdle = 1;

        ViewBuilder scopeId(String v) {
            scopeId = v;
            return this;
        }

        ViewBuilder expiresAt(LocalDateTime v) {
            expiresAt = v;
            return this;
        }

        ViewBuilder sc(int v) {
            scopeConcurrency = v;
            return this;
        }

        ViewBuilder pc(int v) {
            podConcurrency = v;
            return this;
        }

        ViewBuilder sessionTtl(int v) {
            sessionTtl = v;
            return this;
        }

        ViewBuilder minIdle(int v) {
            minIdlePods = v;
            return this;
        }

        ViewBuilder maxPods(int v) {
            maxPods = v;
            return this;
        }

        ViewBuilder phase(String v) {
            phase = v;
            return this;
        }

        ViewBuilder rmMinIdle(int v) {
            rmMinIdle = v;
            return this;
        }

        ScopeConfigView build() {
            return new ScopeConfigView(scopeId, "t1", expiresAt, scopeConcurrency, podConcurrency, sessionTtl, 300,
                minIdlePods, maxPods, phase, rmMinIdle);
        }
    }

    private static ViewBuilder view() {
        return new ViewBuilder();
    }

    private static List<String> ids(List<Finding> findings) {
        return findings.stream().map(Finding::id).toList();
    }

    private static Finding find(List<Finding> findings, String id) {
        return findings.stream().filter(f -> f.id().equals(id)).findFirst().orElseThrow();
    }

    /** Hand-made sample series: (t, field overrides) to ascending maps. */
    private static Map<String, Object> sample(int t, Object... kv) {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("t", t);
        for (String k : BASE_KEYS) {
            rec.put(k, 0);
        }
        for (int i = 0; i < kv.length; i += 2) {
            rec.put((String) kv[i], kv[i + 1]);
        }
        return rec;
    }

    // ------------------------------------------------------------ static rules

    @Test
    void staticRules_minIdleExceedsMaxPods_isCritical() {
        // Given / When
        List<Finding> findings = Rules.staticRules(List.of(view().minIdle(3).maxPods(2).build()),
            new ServiceView(), null);
        // Then
        assertThat(ids(findings)).contains("S-CONTRADICTION-MIN-IDLE");
        Finding f = find(findings, "S-CONTRADICTION-MIN-IDLE");
        assertThat(f.severity()).isEqualTo("critical");
        assertThat(f.changeClass()).isEqualTo("B");
        assertThat(f.current()).isEqualTo("3 > max_pods=2");
        assertThat(f.suggested()).isEqualTo("≤ 2");
        assertThat(f.evidence()).containsExactly("min_idle_pods=3", "max_pods=⌈3/2⌉=2");
        assertThat(f.target()).containsExactly(Map.entry("scope_id", "s1"), Map.entry("template_id", "t1"));
    }

    @Test
    void staticRules_minIdleEqualMaxPods_notFlagged() {
        // Given / When / Then
        assertThat(ids(Rules.staticRules(List.of(view().minIdle(2).maxPods(2).build()), new ServiceView(), null)))
            .doesNotContain("S-CONTRADICTION-MIN-IDLE");
    }

    @Test
    void staticRules_ceilWaste_flaggedOnlyWhenNotAligned() {
        // Given / When
        List<Finding> waste = Rules.staticRules(List.of(view().sc(3).pc(2).maxPods(2).build()),
            new ServiceView(), null);
        List<Finding> aligned = Rules.staticRules(List.of(view().sc(4).pc(2).maxPods(2).build()),
            new ServiceView(), null);
        // Then
        assertThat(ids(waste)).contains("S-CEIL-WASTE");
        assertThat(ids(aligned)).doesNotContain("S-CEIL-WASTE");
        Finding f = find(waste, "S-CEIL-WASTE");
        assertThat(f.current()).isEqualTo("sc=3, pc=2");
        assertThat(f.suggested()).isEqualTo("sc 对齐 pc 倍数(如 4)");
        assertThat(f.evidence()).containsExactly("max_pods=2", "tail=1/2");
    }

    @Test
    void staticRules_podBudgetZero_disabled() {
        // Given
        List<ScopeConfigView> views = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            views.add(view().scopeId("s" + i).minIdle(5).build());
        }
        // When / Then
        assertThat(ids(Rules.staticRules(views, new ServiceView(0), null))).doesNotContain("S-POD-BUDGET");
    }

    @Test
    void staticRules_podBudgetExceeded_reportsSum() {
        // Given
        List<ScopeConfigView> views = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            views.add(view().scopeId("s" + i).minIdle(5).build());
        }
        // When
        Finding f = find(Rules.staticRules(views, new ServiceView(20), null), "S-POD-BUDGET");
        // Then
        assertThat(f.evidence()).contains("sum_min_idle=25", "pod_budget=20", "active_scopes=5");
        assertThat(f.target()).isEmpty();
        assertThat(f.current()).isEqualTo("Σmin_idle(active)=25");
    }

    @Test
    void staticRules_disabledPhaseWithoutExpiry_noFindings() {
        // Given: enabled was removed; the disabled phase only reports expires_at soon / past
        List<Finding> findings = Rules.staticRules(List.of(view().phase("disabled").build()), new ServiceView(),
            null);
        // Then
        assertThat(ids(findings)).doesNotContain("S-DISABLED-TEMPLATE-REF", "S-SCOPE-EXPIRY");
    }

    @Test
    void staticRules_scopeExpiry_soonAndPastFlaggedFarNot() {
        // Given
        LocalDateTime now = Util.utcNow();
        // When
        List<Finding> soon = Rules.staticRules(List.of(view().expiresAt(now.plusHours(2)).phase("disabled").build()),
            new ServiceView(), null);
        List<Finding> past = Rules.staticRules(List.of(view().expiresAt(now.minusHours(1)).phase("disabled").build()),
            new ServiceView(), null);
        List<Finding> far = Rules.staticRules(List.of(view().expiresAt(now.plusDays(30)).phase("disabled").build()),
            new ServiceView(), null);
        // Then
        assertThat(ids(soon)).contains("S-SCOPE-EXPIRY");
        assertThat(find(soon, "S-SCOPE-EXPIRY").severity()).isEqualTo("warn");
        assertThat(ids(past)).contains("S-SCOPE-EXPIRY");
        assertThat(find(past, "S-SCOPE-EXPIRY").severity()).isEqualTo("info");
        assertThat(ids(far)).doesNotContain("S-SCOPE-EXPIRY");
    }

    @Test
    void staticRules_activeScopeExpiringSoon_warns() {
        // Given a fixed reference time
        LocalDateTime now = LocalDateTime.of(2026, 12, 18, 10, 0, 0, 123_456_000);
        ScopeConfigView v = view().sc(4).expiresAt(now.plusHours(2)).build();
        // When
        Finding f = find(Rules.staticRules(List.of(v), new ServiceView(), null, now), "S-SCOPE-EXPIRY");
        // Then: Python datetime.isoformat() (microseconds only when non-zero)
        assertThat(f.current()).isEqualTo("expires at 2026-12-18T12:00:00.123456");
        assertThat(f.evidence()).containsExactly("phase=active");
    }

    @Test
    void staticRules_orphan_warnsOnPhantomWarmupElseInfo() {
        // Given / When
        Finding warn = find(Rules.staticRules(List.of(view().phase("orphan_rm").rmMinIdle(2).build()),
            new ServiceView(), null), "S-RM-ORPHAN-CONFIG");
        Finding info = find(Rules.staticRules(List.of(view().phase("orphan_rm").rmMinIdle(0).build()),
            new ServiceView(), null), "S-RM-ORPHAN-CONFIG");
        // Then
        assertThat(warn.severity()).isEqualTo("warn");
        assertThat(warn.suggested()).isEqualTo("0");
        assertThat(info.severity()).isEqualTo("info");     // min_idle=0 -> harmless leftover
        assertThat(info.changeClass()).isEmpty();
    }

    @Test
    void staticRules_missingRmConfig_flagged() {
        // Given / When / Then
        assertThat(ids(Rules.staticRules(List.of(view().phase("missing_rm_cfg").build()), new ServiceView(), null)))
            .containsExactly("S-RM-MISSING-CONFIG");
    }

    @Test
    void staticRules_healthyScope_noFindings() {
        // Given / When / Then
        assertThat(Rules.staticRules(List.of(view().sc(4).pc(2).maxPods(2).sessionTtl(300).minIdle(1).build()),
            new ServiceView(), null)).isEmpty();
    }

    // ------------------------------------------------------------ dynamic rules

    @Test
    void dynamicRules_saturation_triggers() {
        // Given: 40 samples in the 1h window, all sessions=3 (= sc, saturated)
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            samples.add(sample(1_000_000 + i * 90, "s", 3, "rt", i + 1, "i", 0, "p", 2));
        }
        // When
        List<Finding> findings = Rules.dynamicRules(view().build(), samples, null);
        // Then
        assertThat(ids(findings)).contains("D-CONCURRENCY-SATURATION");
        Finding f = find(findings, "D-CONCURRENCY-SATURATION");
        assertThat(f.rationale()).isEqualTo("窗口 3600s 内并发使用率 ≥95% 的采样占 100%,容量长期顶格");
        assertThat(f.evidence()).containsExactly(
            "saturated_share=1.00 (threshold=0.8)", "samples=40", "scope_concurrency=3");
        assertThat(f.suggested()).isEqualTo("6");
    }

    @Test
    void dynamicRules_lowUsage_noSaturation() {
        // Given
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            samples.add(sample(1_000_000 + i * 90, "s", 1, "rt", i + 1));
        }
        // When / Then
        assertThat(ids(Rules.dynamicRules(view().build(), samples, null))).doesNotContain("D-CONCURRENCY-SATURATION");
    }

    @Test
    void dynamicRules_capacityErrors_flaggedWithoutMaxPodsNote() {
        // Given: 40 samples in the 1h window, ef grows from 0 to 9 (~10/h > 6/h)
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            samples.add(sample(1_000_000 + i * 90, "s", 3, "rt", i + 1, "ef", Math.min(i / 4, 10)));
        }
        // When
        Finding f = find(Rules.dynamicRules(view().build(), samples, null), "D-CAPACITY-ERRORS");
        // Then
        assertThat(f.field()).isEqualTo("scope_concurrency");
        assertThat(f.rationale()).doesNotContain("联动");   // no max_pods coupling note when pods are not saturated
        assertThat(f.evidence()).containsExactly("err_rate_per_hour=9.2", "threshold=6.0", "pods_at_max_share=0.00");
    }

    @Test
    void dynamicRules_capacityErrorsWithPodsAtMax_addsCouplingNote() {
        // Given
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            samples.add(sample(1_000_000 + i * 90, "s", 3, "rt", i + 1, "ef", i, "p", 2));
        }
        // When
        Finding f = find(Rules.dynamicRules(view().build(), samples, null), "D-CAPACITY-ERRORS");
        // Then
        assertThat(f.rationale()).contains(";pods 长期=2(顶格占比 100%),升 sc 会联动抬升 max_pods=⌈sc/pc⌉");
    }

    @Test
    void dynamicRules_coldStartRate_flagged() {
        // Given: 80% cold starts
        List<Map<String, Object>> samples = List.of(
            sample(1_000_000, "ad", 0, "ar", 0, "rt", 10),
            sample(1_000_360, "ad", 8, "ar", 2, "rt", 100));
        // When
        Finding f = find(Rules.dynamicRules(view().build(), samples, null), "D-COLD-START-RATE");
        // Then
        assertThat(f.field()).isEqualTo("min_idle_pods");
        assertThat(f.suggested()).isEqualTo("2");
        assertThat(f.evidence()).containsExactly("cold_start_ratio=0.80", "deployed=8 reuse=2");
    }

    @Test
    void dynamicRules_warmPoolSlack_suggestsOneLess() {
        // Given: 70 samples in the 2h window, warm pool full (min_idle=1), low load, zero capacity errors
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            samples.add(sample(1_000_000 + i * 100, "s", 0, "i", 1, "rt", i + 1));
        }
        // When
        Finding f = find(Rules.dynamicRules(view().minIdle(1).build(), samples, null), "D-WARM-POOL-SLACK");
        // Then
        assertThat(f.suggested()).isEqualTo("0");
        assertThat(f.rationale()).isEqualTo("窗口 7200s 内暖池 100%时间满水位且负载低于 30% 分位、零容量错误——热备过剩");
    }

    @Test
    void dynamicRules_inactiveScope_skipped() {
        // Given / When / Then
        assertThat(Rules.dynamicRules(view().phase("disabled").build(), List.of(sample(1_000_000, "s", 3)), null))
            .isEmpty();
    }

    @Test
    void dynamicRules_noSamples_empty() {
        // Given / When / Then
        assertThat(Rules.dynamicRules(view().build(), List.of(), null)).isEmpty();
    }

    @Test
    void reclaimRedeployPairs_series_countsPairsWithinWindow() {
        // Given
        List<Map<String, Object>> samples = List.of(
            sample(1_000_000, "rc", 0, "ad", 0),
            sample(1_000_100, "rc", 1, "ad", 0),        // reclaim
            sample(1_000_400, "rc", 1, "ad", 1),        // redeploy within 300s -> churn pair
            sample(1_000_500, "rc", 2, "ad", 1),
            sample(1_000_800, "rc", 2, "ad", 2),        // within 300s -> pair
            sample(1_000_900, "rc", 3, "ad", 2),
            sample(1_002_000, "rc", 3, "ad", 3));       // 1100s later -> no pair
        // When / Then
        assertThat(Rules.reclaimRedeployPairs(samples, 600)).isEqualTo(2);
        // The default threshold is 3 pairs, so 2 pairs only trigger with a lowered threshold
        RuleThresholds th = new RuleThresholds(0.95, 0.80, 3600, 30, 6.0, 0.5, 7200, 0.3, 60, 600, 2, 86400);
        assertThat(ids(Rules.dynamicRules(view().build(), samples, th))).contains("D-POD-TTL-CHURN");
        Finding f = find(Rules.dynamicRules(view().build(), samples, th), "D-POD-TTL-CHURN");
        assertThat(f.evidence()).containsExactly("churn_pairs=2", "threshold=2");
        assertThat(ids(Rules.dynamicRules(view().build(), samples, null))).doesNotContain("D-POD-TTL-CHURN");
    }

    @Test
    void dynamicRules_podTtlChurn_flagged() {
        // Given: every pair closes within 200s
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 1; i < 6; i++) {
            samples.add(sample(1_000_000 + i * 200, "rc", i, "ad", i + 1));
        }
        // When
        List<Finding> findings = Rules.dynamicRules(view().build(), samples, null);
        // Then
        assertThat(ids(findings)).contains("D-POD-TTL-CHURN");
        Finding f = find(findings, "D-POD-TTL-CHURN");
        assertThat(f.current()).isEqualTo("300s");
        assertThat(f.suggested()).isEqualTo("600s");
    }

    @Test
    void dynamicRules_thresholdsOverride_relaxesMinSamples() {
        // Given: share 0.99 is still met when fully saturated; min_samples=5 relaxes the sample bar
        RuleThresholds th = new RuleThresholds().withSaturationMinSamples(5).withSaturationShare(0.99);
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            samples.add(sample(1_000_000 + i * 90, "s", 3, "rt", i + 1));
        }
        // When / Then
        assertThat(ids(Rules.dynamicRules(view().build(), samples, th))).contains("D-CONCURRENCY-SATURATION");
    }

    @Test
    void toPayload_finding_hasPythonKeys() {
        // Given
        List<Finding> findings = Rules.staticRules(List.of(view().minIdle(3).maxPods(2).build()), new ServiceView(),
            null);
        // When
        Map<String, Object> payload = findings.get(0).toPayload();
        // Then
        assertThat(payload.get("source")).isEqualTo("rule");
        assertThat(payload.keySet()).containsExactly(
            "id", "severity", "source", "target", "field", "current", "suggested",
            "rationale", "evidence", "change_class", "rebuild_cost");
    }

    @Test
    void formatHelpers_matchPythonFormatting() {
        // Given / When / Then: f"{x:.0%}", f"{x:.2f}", str(float), isoformat()
        assertThat(Rules.pct0(0.95)).isEqualTo("95%");
        assertThat(Rules.pct0(0.125)).isEqualTo("12%");
        assertThat(Rules.fixed(2.675, 2)).isEqualTo("2.67");
        assertThat(Rules.fixed(0.5, 0)).isEqualTo("0");
        assertThat(Rules.pyFloat(6.0)).isEqualTo("6.0");
        assertThat(Rules.pyFloat(0.8)).isEqualTo("0.8");
        assertThat(Rules.isoformat(LocalDateTime.of(2026, 1, 2, 3, 4, 5))).isEqualTo("2026-01-02T03:04:05");
    }
}
