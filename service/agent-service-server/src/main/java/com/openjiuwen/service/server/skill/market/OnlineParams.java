/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads the loosely typed values of requests and market answers the way the Python kernel does.
 *
 * @since 2026-12-28
 */
final class OnlineParams {

    private static final Set<String> TRUE_TEXTS = Set.of("1", "true", "yes", "on");

    private OnlineParams() {
    }

    /**
     * Returns the first value that is not empty, as text.
     *
     * @param values the values by key
     * @param keys keys in order of preference
     * @return the text without surrounding blanks, empty when every value is missing, empty, zero or false
     */
    static String text(Map<?, ?> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (isGiven(value)) {
                return value.toString().strip();
            }
        }
        return "";
    }

    /** Python's truth value of a JSON value that is not a container. */
    static boolean isGiven(Object value) {
        return value != null && !"".equals(value) && !Boolean.FALSE.equals(value)
                && !(value instanceof Number number && number.doubleValue() == 0);
    }

    /**
     * Reads a flag. Over HTTP it may arrive as query text.
     *
     * @param value the value
     * @return true for {@code true} and the texts that mean it
     */
    static boolean isTrue(Object value) {
        return value != null && TRUE_TEXTS.contains(value.toString().strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Reads an integer; a fraction is cut off, but a text must be an integer.
     *
     * @param value the value
     * @return the number, empty when the value is none
     */
    static Optional<Long> integer(Object value) {
        try {
            if (value instanceof Number number) {
                return Optional.of(number.longValue());
            }
            return value instanceof String text ? Optional.of(Long.valueOf(text.strip())) : Optional.empty();
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Reads a decimal number.
     *
     * @param value the value
     * @return the number, empty when the value is none
     */
    static Optional<Double> decimal(Object value) {
        try {
            if (value instanceof Number number) {
                return Optional.of(number.doubleValue());
            }
            return value instanceof String text ? Optional.of(new BigDecimal(text.strip()).doubleValue())
                    : Optional.empty();
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Builds a query string.
     *
     * @param values parameters; null values are left out
     * @return the encoded parameters without a question mark
     */
    static String query(Map<String, ?> values) {
        return values.entrySet().stream().filter(entry -> entry.getValue() != null)
                .map(entry -> entry.getKey() + "=" + encode(entry.getValue().toString()))
                .collect(Collectors.joining("&"));
    }

    /**
     * Encodes one path segment or parameter value.
     *
     * @param value the text
     * @return the encoded text
     */
    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Starts the answer of a refused call. The RPC itself succeeds, as the WebUI expects of the markets.
     *
     * @param detail text for the user
     * @param detailKey translation key, null when there is none
     * @return the answer, open for further fields
     */
    static Map<String, Object> refusal(String detail, String detailKey) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("success", false);
        answer.put("detail", detail);
        if (detailKey != null) {
            answer.put("detail_key", detailKey);
        }
        return answer;
    }
}
