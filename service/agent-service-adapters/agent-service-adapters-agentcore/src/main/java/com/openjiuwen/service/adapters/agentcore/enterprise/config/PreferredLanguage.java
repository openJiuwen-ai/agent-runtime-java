/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayAccess;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;

/**
 * Resolves the language a request is answered in (port of the Python {@code preferred_language}): the
 * user's row of {@code user_preference}, then the default row, then the configured language, then {@code en}.
 *
 * <p>The personal edition reads only the configured language. The enterprise edition reads the preference
 * once per request from the gateway database; a user without a row falls back to the default row
 * {@code __default__}, a failed read to the configured language. The normalized result is {@code zh} or
 * {@code en}, mapped to the prompt language names the Java side uses.
 *
 * @since 2026-12-23
 */
public final class PreferredLanguage {
    /** The row that holds the language of users without a preference of their own. */
    public static final String DEFAULT_USER_ID = "__default__";

    /** The language used when nothing else applies. */
    public static final String FALLBACK_LANGUAGE = "en";

    private static final Logger LOG = LoggerFactory.getLogger(PreferredLanguage.class);

    private PreferredLanguage() {
    }

    /**
     * Maps a raw language value to {@code zh} or {@code en}.
     *
     * @param raw the value, may be {@code null}
     * @return the language, or {@code null} when the value names neither
     */
    public static String normalize(Object raw) {
        if (!(raw instanceof String text)) {
            return null;
        }
        String value = text.strip().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return null;
        }
        String compact = value.replace('-', '_');
        if ("zh".equals(value) || "cn".equals(value) || "zh_cn".equals(compact) || "zh_cn".equals(compact)) {
            return "zh";
        }
        if ("en".equals(value) || "en_us".equals(compact)) {
            return "en";
        }
        return null;
    }

    /**
     * Resolves the language of a request.
     *
     * @param isEnterprise whether the process runs the enterprise edition
     * @param gateway the gateway database access
     * @param userId the user of the request, may be blank
     * @param configured the configured language, may be {@code null}
     * @return the prompt language name the Java side uses
     */
    public static String resolve(boolean isEnterprise, GatewayAccess gateway, String userId, String configured) {
        String fallback = normalize(configured) == null ? FALLBACK_LANGUAGE : normalize(configured);
        if (!isEnterprise) {
            return promptName(fallback);
        }
        String uid = userId == null ? "" : userId.strip();
        if (!uid.isEmpty() && !DEFAULT_USER_ID.equals(uid)) {
            String language = lookup(gateway, uid);
            if (language != null) {
                return promptName(language);
            }
        }
        String language = lookup(gateway, DEFAULT_USER_ID);
        if (language != null) {
            return promptName(language);
        }
        return promptName(fallback);
    }

    private static String lookup(GatewayAccess gateway, String userId) {
        try {
            return gateway.findUserPreference(userId)
                    .map(row -> normalize(row.get("preferred_language")))
                    .orElse(null);
        } catch (RuntimeException error) {
            LOG.warn("[preferred_language] read failed user_id={}: {}", userId, error.getMessage());
            return null;
        }
    }

    /**
     * The prompt language of an explicit request value, or {@code null} when the value names neither
     * {@code zh} nor {@code en}.
     *
     * @param raw the value of {@code preferred_response_language}
     * @return {@code zh-CN}, {@code en-US} or {@code null}
     */
    public static String promptNameOf(Object raw) {
        String language = normalize(raw);
        String resolved = null;
        if (language != null) {
            resolved = promptName(language);
        }
        return resolved;
    }

    /**
     * The language a turn's instruction suggests, when the request does not name one: a CJK character makes
     * the turn Chinese. The detection is only a fallback for a request without an explicit language; the
     * preference chain remains the default.
     *
     * @param content the instruction text of the turn
     * @return {@code zh-CN} when the text contains CJK, otherwise {@code null}
     */
    public static String detectPromptName(Object content) {
        if (!(content instanceof String text) || text.isBlank()) {
            return null;
        }
        for (int index = 0; index < text.length(); index++) {
            if (Character.UnicodeScript.of(text.charAt(index)) == Character.UnicodeScript.HAN) {
                return "zh-CN";
            }
        }
        return null;
    }

    /**
     * {@code zh} is the {@code zh-CN} prompt language the Java side uses; anything else is {@code en-US}.
     *
     * @param language the language of the request
     * @return the name of the prompt file of the language
     */
    private static String promptName(String language) {
        return "zh".equals(language) ? "zh-CN" : "en-US";
    }

    /**
     * Convenience for one row: the normalized language of a user preference row, {@code null} when none.
     *
     * @param row a user preference row
     * @return the normalized language, {@code null} when the row names none
     */
    public static String fromRow(Map<String, Object> row) {
        return row == null ? null : normalize(row.get("preferred_language"));
    }
}
