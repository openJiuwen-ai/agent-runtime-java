/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.openjiuwen.agentruntime.Util;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of agent_runtime/evaluation/rules.py (module-level functions and constants).
 *
 * <p>Deterministic config evaluation rules (pure functions, zero I/O; the evaluator assembles the data and calls
 * them). Two kinds:
 * <ul>
 *   <li><b>Static rules</b> (input = snapshot config view + service env summary): contradictions / risks that
 *       the config itself reveals, e.g. min_idle_pods &gt; max_pods (the config layer only checks lower bounds
 *       and does not block this contradiction).</li>
 *   <li><b>Dynamic rules</b> (input = sample series): infer from runtime behaviour whether the config is
 *       reasonable, e.g. concurrency saturated for a long time means scope_concurrency is too small; a high
 *       cold start rate means min_idle_pods is too small.</li>
 * </ul>
 *
 * <p>Suggestions only target <b>class B policy fields</b> (effective immediately, spec_fields.POLICY_FIELDS);
 * class A (deploy subset) changes trigger a Pod sunset rebuild + 409 intermediate state, which the report caveat
 * explicitly advises against.
 *
 * <p>The finding texts (current / suggested / rationale / rebuild_cost) are report wire data and are kept
 * verbatim from Python, including the Chinese wording, for output parity.
 *
 * @since 2026-12-18
 */
public final class Rules {
    /** Severity: informational. */
    public static final String SEV_INFO = "info";

    /** Severity: warning. */
    public static final String SEV_WARN = "warn";

    /** Severity: critical. */
    public static final String SEV_CRITICAL = "critical";

    /** Finding source: deterministic rule. */
    public static final String SOURCE_RULE = "rule";

    /** Class B policy field whitelist (LLM supplementary suggestions may only reference these too, see llm.py). */
    public static final Set<String> POLICY_FIELD_WHITELIST = Set.of(
        "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods");

    private static final String NO_REBUILD = "即时生效,无重建";

    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");

    private Rules() {
    }

    // ------------------------------------------------------------------ static rules

    /**
     * Static rules evaluated at the current naive UTC time.
     *
     * @param scopes scope config views
     * @param service service summary
     * @param thresholds thresholds, null for the defaults
     * @return findings
     */
    public static List<Finding> staticRules(List<ScopeConfigView> scopes, ServiceView service,
            RuleThresholds thresholds) {
        return staticRules(scopes, service, thresholds, Util.utcNow());
    }

    /**
     * Contradictions / risks the config itself reveals (no runtime data dependency).
     *
     * @param scopes scope config views
     * @param service service summary
     * @param thresholds thresholds, null for the defaults
     * @param now naive UTC reference time (Python {@code utc_now()})
     * @return findings
     */
    public static List<Finding> staticRules(List<ScopeConfigView> scopes, ServiceView service,
            RuleThresholds thresholds, LocalDateTime now) {
        RuleThresholds th = thresholds != null ? thresholds : new RuleThresholds();
        List<Finding> findings = new ArrayList<>();

        for (ScopeConfigView v : scopes) {
            if ("orphan_rm".equals(v.phase())) {
                if (v.rmMinIdle() > 0) {
                    findings.add(new Finding(
                        "S-RM-ORPHAN-CONFIG", SEV_WARN, SOURCE_RULE,
                        Map.of("scope_id", v.scopeId()), "min_idle_pods",
                        String.valueOf(v.rmMinIdle()), "0",
                        "scope 已从快照消失但 RM config 残留且 min_idle>0,"
                            + "幻影预热仍在发生(autoscale 持续补热备 Pod)",
                        List.of("rm_min_idle=" + v.rmMinIdle(), "phase=orphan_rm"),
                        "B", "即时生效;建议经 Manager 重下发收敛"));
                } else {
                    findings.add(new Finding(
                        "S-RM-ORPHAN-CONFIG", SEV_INFO, SOURCE_RULE,
                        Map.of("scope_id", v.scopeId()), "",
                        "RM config 键残留(min_idle=0)", "",
                        "scope 已删,RM 侧 config 键为无害残留;建议清理防误读",
                        List.of("rm_min_idle=0", "phase=orphan_rm")));
                }
                continue;
            }

            if ("missing_rm_cfg".equals(v.phase())) {
                findings.add(new Finding(
                    "S-RM-MISSING-CONFIG", SEV_INFO, SOURCE_RULE,
                    Map.of("scope_id", v.scopeId()), "",
                    "快照生效但 RM 无池配置键", "",
                    "config_sync 推送失败或尚未推送;无请求预热不生效,"
                        + "首个请求走冷部署",
                    List.of("phase=missing_rm_cfg")));
                continue;
            }

            if (!"active".equals(v.phase())) {
                // disabled: expiry hint (enabled was removed, lifecycle = existence + expires_at; a dangling
                // template reference is a data-corruption defence with its own collector warning).
                if (v.expiresAt() != null) {
                    if (!v.expiresAt().isAfter(now)) {
                        findings.add(new Finding(
                            "S-SCOPE-EXPIRY", SEV_INFO, SOURCE_RULE,
                            Map.of("scope_id", v.scopeId()), "",
                            "expired at " + isoformat(v.expiresAt()), "",
                            "scope 已过期不再参与匹配,占 DB/枚举;建议清理",
                            List.of("phase=disabled")));
                    } else if (!v.expiresAt().isAfter(now.plusSeconds(th.expirySoonSec()))) {
                        findings.add(new Finding(
                            "S-SCOPE-EXPIRY", SEV_WARN, SOURCE_RULE,
                            Map.of("scope_id", v.scopeId()), "",
                            "expires at " + isoformat(v.expiresAt()),
                            "续期或安排迁移",
                            "scope 24h 内到期,届时流量将落兜底 scope",
                            List.of("phase=disabled")));
                    }
                }
                continue;
            }

            // ---- active: per-item static checks
            if (v.minIdlePods() > v.maxPods()) {
                findings.add(new Finding(
                    "S-CONTRADICTION-MIN-IDLE", SEV_CRITICAL, SOURCE_RULE,
                    scopeTarget(v.scopeId(), v.templateId()),
                    "min_idle_pods",
                    v.minIdlePods() + " > max_pods=" + v.maxPods(),
                    "≤ " + v.maxPods(),
                    "config 层只校验下界不拦此矛盾:autoscale 永远"
                        + "skip_max 补不满暖池,min_idle 实际无效",
                    List.of(
                        "min_idle_pods=" + v.minIdlePods(),
                        "max_pods=⌈" + v.scopeConcurrency() + "/" + v.podConcurrency() + "⌉=" + v.maxPods()),
                    "B", NO_REBUILD));
            }

            int tail = Math.floorMod(v.scopeConcurrency(), v.podConcurrency());
            if (tail != 0) {
                int aligned = (Math.floorDiv(v.scopeConcurrency(), v.podConcurrency()) + 1) * v.podConcurrency();
                findings.add(new Finding(
                    "S-CEIL-WASTE", SEV_INFO, SOURCE_RULE,
                    scopeTarget(v.scopeId(), v.templateId()),
                    "scope_concurrency",
                    "sc=" + v.scopeConcurrency() + ", pc=" + v.podConcurrency(),
                    "sc 对齐 pc 倍数(如 " + aligned + ")",
                    "max_pods=⌈sc/pc⌉ 取整浪费:第 " + v.maxPods() + " 个 Pod"
                        + "仅承载 " + tail + "/"
                        + v.podConcurrency() + " 并发",
                    List.of(
                        "max_pods=" + v.maxPods(),
                        "tail=" + tail + "/" + v.podConcurrency()),
                    "B", NO_REBUILD));
            }

            if (v.expiresAt() != null) {
                if (!v.expiresAt().isAfter(now.plusSeconds(th.expirySoonSec())) && v.expiresAt().isAfter(now)) {
                    findings.add(new Finding(
                        "S-SCOPE-EXPIRY", SEV_WARN, SOURCE_RULE,
                        Map.of("scope_id", v.scopeId()), "",
                        "expires at " + isoformat(v.expiresAt()),
                        "续期或安排迁移",
                        "生效中的 scope 24h 内到期,届时流量将落兜底 scope",
                        List.of("phase=active")));
                }
            }
        }

        // ---- cluster budget (one global finding, not attached to a scope)
        if (service.podBudget() > 0) {
            long totalMinIdle = 0;
            long activeScopes = 0;
            for (ScopeConfigView v : scopes) {
                if ("active".equals(v.phase())) {
                    totalMinIdle += v.minIdlePods();
                    activeScopes += 1;
                }
            }
            if (totalMinIdle > service.podBudget()) {
                findings.add(new Finding(
                    "S-POD-BUDGET", SEV_WARN, SOURCE_RULE,
                    Map.of(), "min_idle_pods",
                    "Σmin_idle(active)=" + totalMinIdle,
                    "≤ " + service.podBudget(),
                    "生效 scope 的热备底数之和超过集群 AgentServer Pod"
                        + "预算;多 scope 共享模板不共享热备,每 scope 独占"
                        + "min_idle 个 Pod",
                    List.of(
                        "pod_budget=" + service.podBudget(),
                        "sum_min_idle=" + totalMinIdle,
                        "active_scopes=" + activeScopes),
                    "B", NO_REBUILD));
            }
        }

        return findings;
    }

    // ------------------------------------------------------------------ dynamic rules (input = sample series)

    /** Counter growth per hour within the window (first/last difference; counters are monotonic). */
    private static double counterRate(List<Map<String, Object>> samples, String key) {
        if (samples.size() < 2) {
            return 0.0;
        }
        Map<String, Object> first = samples.get(0);
        Map<String, Object> last = samples.get(samples.size() - 1);
        long span = Math.max(t(last) - t(first), 1L);
        return (double) (get(last, key) - get(first, key)) / span * 3600.0;
    }

    /**
     * Infers from the sample series whether the config is reasonable (samples ascending, at most a 24h window).
     *
     * @param view scope config view
     * @param samples sample records (keys t/p/i/d/s/rt/ef/en/ad/ar/rc/dd)
     * @param thresholds thresholds, null for the defaults
     * @return findings
     */
    public static List<Finding> dynamicRules(ScopeConfigView view, List<Map<String, Object>> samples,
            RuleThresholds thresholds) {
        RuleThresholds th = thresholds != null ? thresholds : new RuleThresholds();
        List<Finding> findings = new ArrayList<>();
        if (!"active".equals(view.phase()) || samples == null || samples.isEmpty()) {
            return findings;
        }

        int sc = Math.max(view.scopeConcurrency(), 1);
        Map<String, String> target = scopeTarget(view.scopeId(), view.templateId());

        // ---- concurrency saturated for a long time -> raise scope_concurrency
        long now = t(samples.get(samples.size() - 1));
        List<Map<String, Object>> window = new ArrayList<>();
        for (Map<String, Object> s : samples) {
            if (t(s) >= now - th.saturationWindowSec()) {
                window.add(s);
            }
        }
        if (window.size() >= th.saturationMinSamples()) {
            long hits = 0;
            for (Map<String, Object> s : window) {
                if (getDouble(s, "s") >= sc * th.saturationRatio()) {
                    hits += 1;
                }
            }
            double share = (double) hits / window.size();
            if (share >= th.saturationShare() && getDouble(window.get(window.size() - 1), "rt") > 0) {
                findings.add(new Finding(
                    "D-CONCURRENCY-SATURATION", SEV_WARN, SOURCE_RULE, target, "scope_concurrency",
                    String.valueOf(view.scopeConcurrency()),
                    String.valueOf(Math.max(view.scopeConcurrency() * 2, 1)),
                    "窗口 " + th.saturationWindowSec() + "s 内并发使用率 ≥"
                        + pct0(th.saturationRatio()) + " 的采样占 " + pct0(share) + ","
                        + "容量长期顶格",
                    List.of(
                        "saturated_share=" + fixed(share, 2) + " (threshold=" + pyFloat(th.saturationShare()) + ")",
                        "samples=" + window.size(),
                        "scope_concurrency=" + view.scopeConcurrency()),
                    "B", NO_REBUILD));
            }
        }

        // ---- frequent capacity errors -> raise scope_concurrency (note the max_pods coupling)
        double errRate = !window.isEmpty() ? counterRate(window, "ef") : 0.0;
        if (errRate > th.capacityErrPerHour()) {
            long atMax = 0;
            for (Map<String, Object> s : window) {
                if (getDouble(s, "p") >= view.maxPods()) {
                    atMax += 1;
                }
            }
            double podsAtMax = (double) atMax / Math.max(window.size(), 1);
            String note = podsAtMax >= 0.5
                ? ";pods 长期=" + view.maxPods() + "(顶格占比 " + pct0(podsAtMax) + "),"
                    + "升 sc 会联动抬升 max_pods=⌈sc/pc⌉"
                : "";
            findings.add(new Finding(
                "D-CAPACITY-ERRORS", SEV_WARN, SOURCE_RULE, target, "scope_concurrency",
                String.valueOf(view.scopeConcurrency()),
                String.valueOf(Math.max(view.scopeConcurrency() * 2, 1)),
                "容量错误(SCOPE_FULL 快失败)速率 "
                    + fixed(errRate, 1) + "/h 超阈值 " + pyFloat(th.capacityErrPerHour()) + "/h"
                    + note,
                List.of(
                    "err_rate_per_hour=" + fixed(errRate, 1),
                    "threshold=" + pyFloat(th.capacityErrPerHour()),
                    !window.isEmpty() ? "pods_at_max_share=" + fixed(podsAtMax, 2) : ""),
                "B", NO_REBUILD));
        }

        // ---- high cold start rate -> raise min_idle_pods
        Map<String, Object> firstSample = samples.get(0);
        Map<String, Object> lastSample = samples.get(samples.size() - 1);
        long deployed = get(lastSample, "ad") - get(firstSample, "ad");
        long reuse = get(lastSample, "ar") - get(firstSample, "ar");
        double coldRatio = (deployed + reuse) > 0 ? (double) deployed / (deployed + reuse) : 0.0;
        if (coldRatio > th.coldStartRatio() && (deployed + reuse) >= 3) {
            findings.add(new Finding(
                "D-COLD-START-RATE", SEV_INFO, SOURCE_RULE, target, "min_idle_pods",
                String.valueOf(view.minIdlePods()),
                String.valueOf(view.minIdlePods() + 1),
                "冷部署占比 " + pct0(coldRatio) + "(deployed=" + deployed + ","
                    + "reuse=" + reuse + ")——暖池深度不足,请求在等冷启动",
                List.of(
                    "cold_start_ratio=" + fixed(coldRatio, 2),
                    "deployed=" + deployed + " reuse=" + reuse),
                "B", NO_REBUILD));
        }

        // ---- warm pool at full level for a long time with low load -> lower min_idle_pods (save resources)
        List<Map<String, Object>> slackWindow = new ArrayList<>();
        for (Map<String, Object> s : samples) {
            if (t(s) >= now - th.warmSlackWindowSec()) {
                slackWindow.add(s);
            }
        }
        if (slackWindow.size() >= th.warmSlackMinSamples()) {
            long floorHits = 0;
            long lowLoadHits = 0;
            for (Map<String, Object> s : slackWindow) {
                if (getDouble(s, "i") >= view.minIdlePods() && view.minIdlePods() > 0) {
                    floorHits += 1;
                }
                if (getDouble(s, "s") < sc * th.warmSlackUtil()) {
                    lowLoadHits += 1;
                }
            }
            double atFloor = (double) floorHits / slackWindow.size();
            double lowLoad = (double) lowLoadHits / slackWindow.size();
            long errTotal = get(lastSample, "ef") - get(firstSample, "ef");
            if (atFloor >= 0.9 && lowLoad >= 0.8 && errTotal == 0 && view.minIdlePods() > 0) {
                findings.add(new Finding(
                    "D-WARM-POOL-SLACK", SEV_INFO, SOURCE_RULE, target, "min_idle_pods",
                    String.valueOf(view.minIdlePods()),
                    String.valueOf(view.minIdlePods() - 1),
                    "窗口 " + th.warmSlackWindowSec() + "s 内暖池 " + pct0(atFloor)
                        + "时间满水位且负载低于 " + pct0(th.warmSlackUtil()) + " 分位、"
                        + "零容量错误——热备过剩",
                    List.of(
                        "at_floor_share=" + fixed(atFloor, 2),
                        "low_load_share=" + fixed(lowLoad, 2),
                        "capacity_errors=" + errTotal),
                    "B", NO_REBUILD));
            }
        }

        // ---- reclaim-redeploy churn -> raise pod_ttl
        if (samples.size() >= 2) {
            int pairs = reclaimRedeployPairs(samples, th.churnWindowSec());
            if (pairs >= th.churnPairs()) {
                findings.add(new Finding(
                    "D-POD-TTL-CHURN", SEV_INFO, SOURCE_RULE, target, "pod_ttl",
                    view.podTtl() + "s",
                    (view.podTtl() * 2) + "s",
                    "24h 内回收后 " + th.churnWindowSec() + "s 内重建 "
                        + pairs + " 次——空闲 Pod 被回收后很快又要用,"
                        + "pod_ttl 偏短造成部署churn",
                    List.of("churn_pairs=" + pairs, "threshold=" + th.churnPairs()),
                    "B", NO_REBUILD));
            }
        }

        // (The former D-WAITER-PRESSURE rule was dropped together with the bounded wait queue: after the 2026-09
        // scenario F fast-fail there is no waiters/max_waiters concept; capacity pressure is covered by the
        // SCOPE_FULL rate of D-CAPACITY-ERRORS.)

        return findings;
    }

    /** Number of reclaim -> redeploy-within-a-short-window pairs (counters are monotonic; differences mark events). */
    static int reclaimRedeployPairs(List<Map<String, Object>> samples, int churnWindowSec) {
        int pairs = 0;
        long prevRc = 0;
        long prevAd = 0;
        Long reclaimT = null;
        for (Map<String, Object> s : samples) {
            long rc = get(s, "rc");
            long ad = get(s, "ad");
            if (rc > prevRc) {
                reclaimT = t(s);
            }
            if (ad > prevAd && reclaimT != null) {
                if (t(s) - reclaimT <= churnWindowSec) {
                    pairs += 1;
                }
                reclaimT = null;       // one redeploy closes one reclaim point
            }
            prevRc = rc;
            prevAd = ad;
        }
        return pairs;
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, String> scopeTarget(String scopeId, String templateId) {
        Map<String, String> target = new LinkedHashMap<>();
        target.put("scope_id", scopeId);
        target.put("template_id", templateId);
        return target;
    }

    /** Python {@code s["t"]}: required sample timestamp. */
    private static long t(Map<String, Object> sample) {
        Object value = sample.get("t");
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("sample has no numeric 't': " + sample);
        }
        return number.longValue();
    }

    /** Python {@code s.get(key, 0)} as an integer. */
    private static long get(Map<String, Object> sample, String key) {
        Object value = sample.get(key);
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** Python {@code s.get(key, 0)} for comparisons against float thresholds. */
    private static double getDouble(Map<String, Object> sample, String key) {
        Object value = sample.get(key);
        return value instanceof Number number ? number.doubleValue() : 0.0;
    }

    /** Python {@code f"{x:.Nf}"} (exact binary value, round-half-even like CPython). */
    static String fixed(double value, int decimals) {
        BigDecimal rounded = new BigDecimal(value).setScale(decimals, RoundingMode.HALF_EVEN);
        String text = rounded.toPlainString();
        if (rounded.signum() == 0 && (value < 0 || (value == 0.0 && 1.0 / value < 0))) {
            return "-" + text;
        }
        return text;
    }

    /** Python {@code f"{x:.0%}"}. */
    static String pct0(double value) {
        return fixed(value * 100.0, 0) + "%";
    }

    /** Python {@code str(float)} for the threshold values used here. */
    static String pyFloat(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e16) {
            return (long) value + ".0";
        }
        return Double.toString(value);
    }

    /** Python naive {@code datetime.isoformat()} (seconds always present, microseconds only when non-zero). */
    static String isoformat(LocalDateTime value) {
        String text = value.format(ISO_SECONDS);
        int micros = value.getNano() / 1000;
        if (micros != 0) {
            text += String.format(".%06d", micros);
        }
        return text;
    }
}
