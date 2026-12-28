/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import java.util.Map;

/**
 * An installation from SkillNet failed. The detail is fit for the user.
 *
 * @since 2026-12-28
 */
final class SkillNetFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private static final String KEY_PREFIX = "skills.skillNet.errors.";

    private final String detailKey;
    private final transient Map<String, Object> detailParams;

    /**
     * Creates the failure.
     *
     * @param key last part of the translation key, null when there is none
     * @param detail text for the user, may be empty when the key says all
     * @param detailParams values the translation inserts, null when there are none
     */
    SkillNetFailure(String key, String detail, Map<String, Object> detailParams) {
        super(detail);
        this.detailKey = key == null ? null : KEY_PREFIX + key;
        this.detailParams = detailParams;
    }

    /**
     * Returns the answer to the question for the state of the installation.
     *
     * @return the fields of a failed job
     */
    Map<String, Object> answer() {
        Map<String, Object> answer = OnlineParams.refusal(getMessage(), detailKey);
        answer.put("status", "failed");
        if (detailParams != null) {
            answer.put("detail_params", detailParams);
        }
        return answer;
    }
}
