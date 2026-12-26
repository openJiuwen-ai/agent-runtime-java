/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the answers of {@code mcp.list} and {@code mcp.show}: the cards, their selection and their order.
 *
 * @since 2026-12-23
 */
final class McpCards {

    private static final String LOCAL = "local";
    private static final String DESCRIPTION = "User-defined custom MCP server";
    private static final String DESCRIPTION_ZH = "\u7528\u6237\u81ea\u5b9a\u4e49\u7684 MCP \u670d\u52a1";
    private static final Set<String> MINE_FILTERS = Set.of("mine", LOCAL);
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private McpCards() {
    }

    /**
     * Builds the card of a server.
     *
     * @param name server name
     * @param server its record
     * @param connectionState state shown to the user
     * @return the card
     */
    static Map<String, Object> card(String name, Map<String, Object> server, String connectionState) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", name);
        card.put("package_name", name);
        card.put("name", name);
        card.put("display_name", name);
        card.put("display_name_i18n", Map.of("zh", name, "en", name));
        card.put("description", DESCRIPTION);
        card.put("description_i18n", Map.of("zh", DESCRIPTION_ZH, "en", DESCRIPTION));
        card.put("category", "");
        card.put("integration_type", McpServerDefinition.text(server.getOrDefault("integration_type", "remote-mcp")));
        card.put("editable", true);
        card.put("update_time", server.get("update_time") instanceof Number time ? time.longValue() : 0L);
        card.put("connection_state", connectionState);
        card.put("has_bundled_skills", false);
        card.put("icon", null);
        card.put("source", LOCAL);
        card.put("tags", List.of());
        card.put("tags_i18n", List.of());
        card.put("installed", true);
        return card;
    }

    /**
     * Extends a card by the fields of the detail page. The WebUI fills its edit form from them and sends them back, so
     * the values are not masked; references stay literal and no stored token is involved.
     *
     * @param card the card of the server
     * @param server its record
     * @param tools tools of the server
     * @return the detail
     */
    static Map<String, Object> detail(Map<String, Object> card, Map<String, Object> server, List<McpToolInfo> tools) {
        Map<String, Object> detail = new LinkedHashMap<>(card);
        detail.put("examples", List.of());
        detail.put("examples_i18n", Map.of("zh", List.of(), "en", List.of()));
        detail.put("mcp_spec", null);
        detail.put("cli_spec_present", false);
        detail.put("bundled_skills", List.of());
        detail.put("skills", List.of());
        detail.put("tools", tools.stream()
                .map(tool -> Map.of("name", tool.name(), "description", tool.description())).toList());
        detail.put("transport", McpServerDefinition.transportOf(server));
        detail.put("command", server.get("command"));
        detail.put("args", McpServerDefinition.textList(server.get("args")));
        detail.put("env", McpServerDefinition.textMap(server.get("env")));
        detail.put("url", server.get("url"));
        detail.put("headers", McpServerDefinition.textMap(server.get("headers")));
        for (String key : List.of("timeout_s", "dynamic_token_url", "ssl_verify", "server_tls_verify")) {
            detail.put(key, server.get(key));
        }
        return detail;
    }

    /**
     * Builds the {@code item} of register and connect answers. No client reads it, so every value of
     * {@code env} and {@code headers} is masked. The address and the arguments are returned as the user typed them.
     *
     * @param name server name
     * @param server its record
     * @return the item
     */
    static Map<String, Object> maskedItem(String name, Map<String, Object> server) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", name);
        item.put("package_name", name);
        item.put("name", name);
        item.put("enabled", true);
        item.put("source", LOCAL);
        item.put("editable", true);
        for (String key : List.of("transport", "server_id_scope", "integration_type", "command", "args", "url",
                "timeout_s", "update_time")) {
            if (server.get(key) != null) {
                item.put(key, server.get(key));
            }
        }
        for (String key : List.of("env", "headers")) {
            if (server.get(key) != null) {
                Map<String, String> masked = McpServerDefinition.textMap(server.get(key));
                masked.replaceAll((entry, value) -> "***");
                item.put(key, masked);
            }
        }
        return item;
    }

    /**
     * Tells whether a list request asks for the user's own servers. Everything else is a view of the marketplace, which
     * this kernel does not have.
     *
     * @param params parameters of the request
     * @return true for {@code mine} and its older name {@code local}
     */
    static boolean isMine(Map<String, Object> params) {
        return MINE_FILTERS.contains(option(params, "filter"));
    }

    /**
     * Selects, sorts and pages the cards of a list request. The WebUI also sends options that make sense for the
     * marketplace only, for example a category or an order by popularity; they are accepted and have no effect.
     *
     * @param cards every card of the requested view
     * @param params parameters of the request
     * @return the answer
     */
    static Map<String, Object> list(List<Map<String, Object>> cards, Map<String, Object> params) {
        Object source = params.get("source");
        List<String> sources = source instanceof Collection<?> ? McpServerDefinition.textList(source)
                : List.of(option(params, "source"));
        boolean isSelected = sources.isEmpty() || sources.contains("") || sources.contains(LOCAL);
        String[] terms = option(params, "query").split("\\s+");
        List<Map<String, Object>> found = new ArrayList<>(cards.stream()
                .filter(card -> isSelected && matches(card, terms)).toList());
        sort(found, option(params, "sort_by"), "asc".equals(option(params, "order")));

        int size = number(params.get("page_size"), DEFAULT_PAGE_SIZE);
        size = size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        // The chat panel sends no page and expects everything.
        boolean isPaged = !option(params, "page").isEmpty();
        int page = isPaged ? Math.max(1, number(params.get("page"), 1)) : 1;
        int from = isPaged ? (int) Math.min((page - 1L) * size, found.size()) : 0;
        int to = isPaged ? Math.min(from + size, found.size()) : found.size();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "list");
        result.put("items", List.copyOf(found.subList(from, to)));
        result.put("total", found.size());
        result.put("page", page);
        result.put("page_size", size);
        result.put("has_more", to < found.size());
        result.put("degraded", false);
        result.put("truncated", false);
        result.put("categories", List.of());
        return result;
    }

    /**
     * Any other field leaves the order of the file.
     *
     * @param cards the cards that are sorted
     * @param field the field the cards are sorted by, {@code name} or {@code update_time}
     * @param isAscending whether the order is ascending
     */
    private static void sort(List<Map<String, Object>> cards, String field, boolean isAscending) {
        Comparator<Map<String, Object>> byName = Comparator.comparing(McpCards::nameOf,
                String.CASE_INSENSITIVE_ORDER);
        if ("name".equals(field)) {
            cards.sort(isAscending ? byName : byName.reversed());
        } else if ("update_time".equals(field)) {
            Comparator<Map<String, Object>> byTime = Comparator.comparingLong(card -> (Long) card.get("update_time"));
            cards.sort((isAscending ? byTime : byTime.reversed()).thenComparing(byName));
        }
    }

    private static boolean matches(Map<String, Object> card, String[] terms) {
        String searched = (nameOf(card) + " " + card.get("description")).toLowerCase(Locale.ROOT);
        return Arrays.stream(terms).allMatch(searched::contains);
    }

    private static String nameOf(Map<String, Object> card) {
        return String.valueOf(card.get("name"));
    }

    private static String option(Map<String, Object> params, String key) {
        return McpServerDefinition.text(params.get(key)).toLowerCase(Locale.ROOT);
    }

    private static int number(Object value, int fallback) {
        try {
            return value instanceof Number given ? given.intValue()
                    : Integer.parseInt(McpServerDefinition.text(value));
        } catch (NumberFormatException e) {
            // The Python kernel answers with the default as well.
            return fallback;
        }
    }
}
