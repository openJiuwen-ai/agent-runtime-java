/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Reads loosely typed values of requests and hub answers, and builds the answers the market pages share.
 *
 * @since 2026-12-28
 */
final class HubValues {
    /** Types of assets that are single skills. */
    static final Set<String> SINGLE_TYPES = Set.of("skill", "skillpack");

    /** Types of assets that are skills for a team of agents. */
    static final Set<String> TEAM_TYPES = Set.of("swarmskill", "swarm-skill", "teamskills", "team-skill");

    /** Largest number of characters of a failure text. */
    private static final int MAX_DETAIL = 500;
    private static final String SKILL_PACK = "skillpack";

    /** Marks a skill pack that is published as a plain skill. */
    private static final String SKILL_PACK_TAG = "openjiuwen-skillpack-v1";

    private HubValues() {
    }

    /**
     * Reads a text.
     *
     * @param values object
     * @param key its key
     * @return the text without surrounding blanks, empty when there is none
     */
    static String text(Map<String, ?> values, String key) {
        Object value = values.get(key);
        return value == null ? "" : value.toString().strip();
    }

    /**
     * Reads the first text that is not empty.
     *
     * @param values object
     * @param keys keys in order of precedence
     * @return the text, empty when no key has one
     */
    static String firstText(Map<String, ?> values, String... keys) {
        for (String key : keys) {
            String text = text(values, key);
            if (!text.isEmpty()) {
                return text;
            }
        }
        return "";
    }

    /**
     * Reads an integer.
     *
     * @param value a number, a decimal text or anything else
     * @return the integer, empty when the value is none
     */
    static OptionalLong integer(Object value) {
        if (value instanceof Number number) {
            return OptionalLong.of(number.longValue());
        }
        try {
            return value instanceof String text ? OptionalLong.of(Long.parseLong(text.strip())) : OptionalLong.empty();
        } catch (NumberFormatException ignored) {
            return OptionalLong.empty();
        }
    }

    /**
     * Reads a decimal number.
     *
     * @param value a number, a decimal text or anything else
     * @return the number, empty when the value is none
     */
    static OptionalDouble decimal(Object value) {
        try {
            if (value instanceof Number number) {
                return OptionalDouble.of(number.doubleValue());
            }
            return value instanceof String text ? OptionalDouble.of(Double.parseDouble(text)) : OptionalDouble.empty();
        } catch (NumberFormatException ignored) {
            return OptionalDouble.empty();
        }
    }

    /**
     * Gives a JSON object its type.
     *
     * @param object the object
     * @return the same entries
     */
    static Map<String, Object> object(Map<?, ?> object) {
        Map<String, Object> result = new LinkedHashMap<>();
        object.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    /**
     * Reads a counter or a time.
     *
     * @param values object
     * @param key its key
     * @return the number, 0 when there is none
     */
    static long count(Map<String, ?> values, String key) {
        return integer(values.get(key)).orElse(0);
    }

    /**
     * Tells what kind of skill a card stands for. Only a hint: the installation looks into the package.
     *
     * @param card asset as the hub lists it
     * @return {@code skillpack}, {@code swarm_skill} or {@code skill}
     */
    static String skillType(Map<String, ?> card) {
        Object type = card.get("plugin_type");
        if (SKILL_PACK.equals(type) || "skill".equals(type) && isPackTag(card.get("tags"))) {
            return SKILL_PACK;
        }
        return isTeamType(String.valueOf(type)) ? "swarm_skill" : "skill";
    }

    /**
     * Tells whether a tag list marks a skill pack.
     *
     * @param tags value of a {@code tags} entry
     * @return true when it does
     */
    static boolean isPackTag(Object tags) {
        return tags instanceof List<?> list && list.contains(SKILL_PACK_TAG);
    }

    /**
     * Tells whether an asset type stands for a team skill.
     *
     * @param type asset type
     * @return true for a team skill
     */
    static boolean isTeamType(String type) {
        return TEAM_TYPES.contains(type);
    }

    /**
     * Encodes one segment of a path, so that an asset id cannot lead to another resource.
     *
     * @param segment the segment
     * @return the encoded segment
     */
    static String segment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Builds the payload of a failure that the WebUI expects in a successful answer.
     *
     * @param detail text for the user
     * @param detailKey translation key, null when there is none
     * @param code business code, null when there is none
     * @return the payload
     */
    static Map<String, Object> failure(String detail, String detailKey, String code) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("detail", detail.length() > MAX_DETAIL ? detail.substring(0, MAX_DETAIL) : detail);
        if (detailKey != null) {
            result.put("detail_key", detailKey);
        }
        if (code != null) {
            result.put("code", code);
        }
        return result;
    }
}
