/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

/**
 * Port of agent_runtime/evaluation/rules.py (dataclass RuleThresholds).
 *
 * <p>Dynamic rule thresholds (constant table; the evaluator and tests may override it as a whole).
 *
 * @param saturationRatio sessions/sc at or above this counts as one saturated sample
 * @param saturationShare share of saturated samples in the window that triggers the rule
 * @param saturationWindowSec saturation window in seconds
 * @param saturationMinSamples minimum samples in the saturation window
 * @param capacityErrPerHour SCOPE_FULL fast-fail rate threshold per hour
 * @param coldStartRatio deployed/(deployed+reuse) threshold
 * @param warmSlackWindowSec warm pool slack observation window (2h)
 * @param warmSlackUtil sessions below sc times this count as low load
 * @param warmSlackMinSamples minimum samples in the slack window
 * @param churnWindowSec a redeploy within this many seconds after a reclaim counts as one churn
 * @param churnPairs churn pair threshold within the 24h window
 * @param expirySoonSec "expires soon" threshold (24h)
 * @since 2026-12-18
 */
public record RuleThresholds(
        double saturationRatio,
        double saturationShare,
        int saturationWindowSec,
        int saturationMinSamples,
        double capacityErrPerHour,
        double coldStartRatio,
        int warmSlackWindowSec,
        double warmSlackUtil,
        int warmSlackMinSamples,
        int churnWindowSec,
        int churnPairs,
        int expirySoonSec) {

    /**
     * Default thresholds (same values as the Python dataclass defaults).
     */
    public RuleThresholds() {
        this(0.95, 0.80, 3600, 30, 6.0, 0.5, 7200, 0.3, 60, 600, 3, 86400);
    }

    /**
     * Copy with another {@code saturation_min_samples} (Python keyword override).
     *
     * @param value new value
     * @return the copy
     */
    public RuleThresholds withSaturationMinSamples(int value) {
        return new RuleThresholds(saturationRatio, saturationShare, saturationWindowSec, value,
            capacityErrPerHour, coldStartRatio, warmSlackWindowSec, warmSlackUtil, warmSlackMinSamples,
            churnWindowSec, churnPairs, expirySoonSec);
    }

    /**
     * Copy with another {@code saturation_share} (Python keyword override).
     *
     * @param value new value
     * @return the copy
     */
    public RuleThresholds withSaturationShare(double value) {
        return new RuleThresholds(saturationRatio, value, saturationWindowSec, saturationMinSamples,
            capacityErrPerHour, coldStartRatio, warmSlackWindowSec, warmSlackUtil, warmSlackMinSamples,
            churnWindowSec, churnPairs, expirySoonSec);
    }

    /**
     * Copy with another {@code warm_slack_min_samples} (Python keyword override).
     *
     * @param value new value
     * @return the copy
     */
    public RuleThresholds withWarmSlackMinSamples(int value) {
        return new RuleThresholds(saturationRatio, saturationShare, saturationWindowSec, saturationMinSamples,
            capacityErrPerHour, coldStartRatio, warmSlackWindowSec, warmSlackUtil, value,
            churnWindowSec, churnPairs, expirySoonSec);
    }
}
