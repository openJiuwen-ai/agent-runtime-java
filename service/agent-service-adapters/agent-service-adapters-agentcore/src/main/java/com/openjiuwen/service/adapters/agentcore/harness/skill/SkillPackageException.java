/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.util.Map;

/**
 * A skill directory or package that must not be installed or packaged.
 *
 * @since 2026-12-23
 */
public final class SkillPackageException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;
    private final String detailKey;
    private final transient Map<String, Object> detailParams;

    /**
     * Creates a failure the WebUI can translate.
     *
     * @param code business code, for example {@code SKILL_INVALID_PACKAGE}
     * @param message human readable text
     * @param detailKey translation key of the WebUI, {@code null} when it has none
     * @param detailParams values the translation inserts, may be {@code null}
     */
    public SkillPackageException(String code, String message, String detailKey, Map<String, Object> detailParams) {
        super(message);
        this.code = code;
        this.detailKey = detailKey;
        this.detailParams = detailParams == null ? Map.of() : Map.copyOf(detailParams);
    }

    /**
     * Returns the business code.
     *
     * @return the business code
     */
    public String code() {
        return code;
    }

    /**
     * Returns the translation key of the WebUI, {@code null} when it has none.
     *
     * @return the translation key of the WebUI, {@code null} when it has none
     */
    public String detailKey() {
        return detailKey;
    }

    /**
     * Returns the values the translation inserts, never {@code null}.
     *
     * @return the values the translation inserts, never {@code null}
     */
    public Map<String, Object> detailParams() {
        return detailParams == null ? Map.of() : detailParams;
    }
}
