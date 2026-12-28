/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A connector as the hub describes it. Everything in it was written by the publisher.
 *
 * @param id asset id
 * @param name package name
 * @param displayName name for the user
 * @param summary short description
 * @param description long description, known only after the version was read
 * @param version latest public version, may be empty
 * @param icon address of the icon, may be empty; it is signed and valid for minutes
 * @param tags tags
 * @param category display name of the category, may be empty
 * @param publisher name of the publisher
 * @param updateTime time of the last change in Unix milliseconds, 0 when unknown
 * @param metrics popularity by field name of the cards
 * @since 2026-12-28
 */
record McpHubAsset(String id, String name, String displayName, String summary, String description, String version,
        String icon, List<String> tags, String category, String publisher, long updateTime,
        Map<String, Number> metrics) {
    /** Type of a connector in {@code plugin_type} and {@code asset_type}. */
    static final String TYPE = "agent-mcp";

    private static final List<String> COUNTS = List.of("install_count", "view_count", "like_count", "star_count");
    private static final BigDecimal SECONDS_BELOW = BigDecimal.TEN.pow(12);
    private static final BigDecimal NANOSECONDS_ABOVE = BigDecimal.TEN.pow(15);

    /**
     * Reads one item of a listing or one version.
     *
     * @param data the object the hub sent
     * @param baseUrl address of the hub, for relative icons
     * @return the connector, empty when the object has no asset id or is of another type
     */
    static Optional<McpHubAsset> of(Map<?, ?> data, String baseUrl) {
        String id = McpServerDefinition.text(data.get("asset_id"));
        if (id.isEmpty() || !isConnector(data)) {
            return Optional.empty();
        }
        String name = first(text(data, "name"), id);
        List<String> tags = new ArrayList<>();
        if (data.get("tags") instanceof Collection<?> given) {
            given.stream().map(McpServerDefinition::text).filter(tag -> !tag.isEmpty()).forEach(tags::add);
        }
        Map<String, Number> metrics = new LinkedHashMap<>();
        COUNTS.forEach(key -> metrics.put(key, number(data.get(key)).max(BigDecimal.ZERO).intValue()));
        metrics.put("hot_score", number(data.get("hot_score")).doubleValue());
        String category = first(text(data, "category_name"),
                McpListQuery.categoryLabel(text(data, "category_id")).orElse(""));
        return Optional.of(new McpHubAsset(id, name, first(text(data, "display_name"), name), text(data, "short_desc"),
                text(data, "detail_desc"), first(text(data, "version"), text(data, "public_latest_version")),
                icon(data, baseUrl), List.copyOf(tags), category, text(data, "publisher_name"),
                timestamp(data.get("update_time")), Map.copyOf(metrics)));
    }

    /**
     * Tells whether an object of the hub is a connector.
     *
     * @param data the object
     * @return true when its type says so
     */
    static boolean isConnector(Map<?, ?> data) {
        return TYPE.equals(first(text(data, "plugin_type"), text(data, "asset_type")));
    }

    /**
     * Completes this listing entry by its version, which has no popularity of its own on some hubs.
     *
     * @param detail the version
     * @return the connector
     */
    McpHubAsset with(McpHubAsset detail) {
        Map<String, Number> merged = new LinkedHashMap<>(metrics);
        detail.metrics().forEach((key, value) -> {
            if (value.doubleValue() != 0) {
                merged.put(key, value);
            }
        });
        return new McpHubAsset(id, detail.name(), detail.displayName(), detail.summary(), detail.description(),
                detail.version(), first(detail.icon(), icon), detail.tags(), first(category, detail.category()),
                first(detail.publisher(), publisher), detail.updateTime() > 0 ? detail.updateTime() : updateTime,
                Map.copyOf(merged));
    }

    /**
     * Returns the connector without its icon.
     *
     * @return the connector
     */
    McpHubAsset withoutIcon() {
        return new McpHubAsset(id, name, displayName, summary, description, version, "", tags, category, publisher,
                updateTime, metrics);
    }

    /**
     * Reads a time given as seconds, milliseconds, nanoseconds or ISO text.
     *
     * @param value the time
     * @return Unix milliseconds, 0 when it is none
     */
    static long timestamp(Object value) {
        BigDecimal number = number(value);
        if (number.signum() > 0) {
            BigDecimal millis;
            if (number.compareTo(SECONDS_BELOW) < 0) {
                millis = BigDecimal.valueOf(number.longValue() * 1000);
            } else if (number.compareTo(NANOSECONDS_ABOVE) > 0) {
                millis = number.movePointLeft(6);
            } else {
                millis = number;
            }
            return millis.longValue();
        }
        String text = value instanceof String given ? given.strip() : "";
        long result = 0L;
        if (text.indexOf('-') > 0) {
            try {
                result = text.matches(".*(Z|[+-]\\d\\d:?\\d\\d)") && text.indexOf('T') > 0
                        ? OffsetDateTime.parse(text).toInstant().toEpochMilli()
                        : LocalDateTime.parse(text.replace(' ', 'T')).atZone(ZoneId.systemDefault()).toInstant()
                                .toEpochMilli();
            } catch (DateTimeParseException e) {
                // As in the Python kernel, an unreadable time is an unknown one.
                result = 0;
            }
        }
        return result;
    }

    private static BigDecimal number(Object value) {
        BigDecimal result = BigDecimal.ZERO;
        if (value instanceof Number || value instanceof String) {
            try {
                BigDecimal given = new BigDecimal(value.toString().strip());
                // A huge exponent would make the conversion to an integer expensive.
                result = Math.abs((long) given.precision() - given.scale()) > 20 ? BigDecimal.ZERO : given;
            } catch (NumberFormatException e) {
                // Not a number, for example a time as text or NaN.
                result = BigDecimal.ZERO;
            }
        }
        return result;
    }

    /**
     * The hub uses several names for the icon.
     *
     * @param data the object the hub sent
     * @param baseUrl address of the hub, for relative icons
     * @return absolute address of the icon, empty when there is no usable one
     */
    private static String icon(Map<?, ?> data, String baseUrl) {
        for (String key : List.of("icon_uri", "icon_url", "icon", "avatar")) {
            String icon = data.get(key) instanceof Map<?, ?> nested ? first(text(nested, "uri"), text(nested, "url"))
                    : text(data, key);
            if (!icon.isEmpty()) {
                return absolute(icon, baseUrl);
            }
        }
        return "";
    }

    private static String absolute(String icon, String baseUrl) {
        String result = "";
        try {
            URI address = URI.create(baseUrl + "/").resolve(icon);
            if ("https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme())) {
                result = address.toString();
            }
        } catch (IllegalArgumentException e) {
            // The WebUI draws the first letter of the name instead.
            result = "";
        }
        return result;
    }

    private static String text(Map<?, ?> data, String key) {
        return data.get(key) instanceof String value ? value.strip() : "";
    }

    private static String first(String value, String fallback) {
        return value.isEmpty() ? fallback : value;
    }
}
