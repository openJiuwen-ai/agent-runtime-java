/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Selects, sorts and pages the cards of {@code mcp.list}, as {@code listing.py} of the Python kernel does
 * (<a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a>, code repository, at {@code f30533dc}).
 *
 * @param sources wanted sources, empty for all
 * @param category display name of the wanted category, empty for all
 * @param query words that must all occur
 * @param isInstalled wanted state, null for both
 * @param sortBy field to sort by, empty to keep the order
 * @param isAscending direction
 * @param page wanted page, 0 for everything: the chat panel sends no page
 * @param pageSize cards per page
 * @since 2026-12-28
 */
record McpListQuery(Set<String> sources, String category, String query, Boolean isInstalled, String sortBy,
        boolean isAscending, int page, int pageSize) {
    private static final Map<String, String> CATEGORIES = Map.of(
            "software-development", "Software Development",
            "multimodal-media", "Multimodal & Media",
            "office-productivity", "Office & Productivity",
            "lifestyle-health", "Lifestyle & Health",
            "data-science-research", "Data Science & Research",
            "finance-wealth", "Finance & Wealth",
            "compliance-legal", "Compliance & Legal",
            "content-creation", "Content Creation");

    /** Stands for the cards without a category. */
    private static final String OTHER = "__other__";
    private static final Map<String, String> SOURCE_ALIASES = Map.of("built_in", "builtin", "customize", "local",
            "preset", "enterprise", "enterprise_preset", "enterprise");
    private static final Set<String> SOURCES = Set.of("builtin", "hub", "local", "enterprise");
    private static final Set<String> SORT_FIELDS = Set.of("name", "update_time", "hot_score", "install_count");
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    /**
     * Reads the parameters of a request.
     *
     * @param params the parameters
     * @return the query
     * @throws McpRequestException when a parameter has a value the list cannot honour
     */
    static McpListQuery of(Map<String, Object> params) {
        Set<String> sources = new LinkedHashSet<>();
        Object given = params.get("source");
        Stream<String> names = given instanceof Collection<?> several ? several.stream().map(McpServerDefinition::text)
                : Stream.of(McpServerDefinition.text(given).split(","));
        names.map(name -> name.strip().toLowerCase(Locale.ROOT)).filter(name -> !name.isEmpty())
                .map(name -> SOURCE_ALIASES.getOrDefault(name, name)).forEach(sources::add);
        sources.stream().filter(source -> !SOURCES.contains(source)).findFirst().ifPresent(source -> {
            throw McpRequestException.badRequest("unsupported source: " + source);
        });
        String sortBy = option(params, "sort_by");
        if (!sortBy.isEmpty() && !SORT_FIELDS.contains(sortBy)) {
            throw McpRequestException.badRequest("sort_by must be name, update_time, hot_score or install_count");
        }
        String order = option(params, "order");
        if (!List.of("", "asc", "desc").contains(order)) {
            throw McpRequestException.badRequest("order must be asc or desc");
        }
        if (params.get("installed") != null && !(params.get("installed") instanceof Boolean)) {
            throw McpRequestException.badRequest("installed must be a boolean");
        }
        String category = category(params.get("category"));
        int size = number(params.get("page_size"), DEFAULT_PAGE_SIZE);
        return new McpListQuery(sources, category.isEmpty() ? category(params.get("category_id")) : category,
                McpServerDefinition.text(params.get("query")), (Boolean) params.get("installed"), sortBy,
                "asc".equals(order),
                option(params, "page").isEmpty() ? 0 : Math.max(1, number(params.get("page"), 1)),
                size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE));
    }

    /**
     * Returns the display name of a category of the hub.
     *
     * @param id category id
     * @return the name, empty for an unknown id
     */
    static Optional<String> categoryLabel(String id) {
        return Optional.ofNullable(CATEGORIES.get(id.toLowerCase(Locale.ROOT)));
    }

    /**
     * Builds the answer.
     *
     * @param cards every card of the requested view
     * @return the answer
     */
    Map<String, Object> answer(Collection<Map<String, Object>> cards) {
        String[] terms = query.toLowerCase(Locale.ROOT).split("\\s+");
        List<Map<String, Object>> found = cards.stream()
                .filter(card -> sources.isEmpty() || sources.contains(text(card, "source")))
                .filter(card -> isInstalled == null || isInstalled == Boolean.TRUE.equals(card.get("installed")))
                .filter(card -> matches(card, terms)).toList();
        List<Map<String, Object>> shown = new ArrayList<>(found.stream().filter(this::hasCategory).toList());
        sort(shown);
        int from = page == 0 ? 0 : (int) Math.min((page - 1L) * pageSize, shown.size());
        int to = page == 0 ? shown.size() : Math.min(from + pageSize, shown.size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "list");
        result.put("items", List.copyOf(shown.subList(from, to)));
        result.put("total", shown.size());
        result.put("page", Math.max(1, page));
        result.put("page_size", pageSize);
        result.put("has_more", to < shown.size());
        result.put("degraded", false);
        result.put("truncated", false);
        result.put("categories", categories(found));
        return result;
    }

    /**
     * Counts the cards of every category before the category is applied, so that the user can change to another.
     *
     * @param cards cards that match the other conditions of the query
     * @return {@code category} and {@code count} of every category, the largest first
     */
    private static List<Map<String, Object>> categories(List<Map<String, Object>> cards) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        cards.forEach(card -> counts.merge(text(card, "category"), 1, Integer::sum));
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .map(entry -> Map.<String, Object>of("category", entry.getKey(), "count", entry.getValue())).toList();
    }

    private boolean hasCategory(Map<String, Object> card) {
        return category.isEmpty() || category(card.get("category")).equals(OTHER.equals(category) ? "" : category);
    }

    private static boolean matches(Map<String, Object> card, String[] terms) {
        StringBuilder searched = new StringBuilder();
        for (String key : List.of("package_name", "name", "display_name", "description", "category")) {
            searched.append(text(card, key)).append(' ');
        }
        if (card.get("tags") instanceof Collection<?> tags) {
            tags.forEach(tag -> searched.append(tag).append(' '));
        }
        String text = searched.toString().toLowerCase(Locale.ROOT);
        return Stream.of(terms).allMatch(text::contains);
    }

    private void sort(List<Map<String, Object>> cards) {
        if (sortBy.isEmpty()) {
            return;
        }
        Comparator<Map<String, Object>> order;
        if ("name".equals(sortBy)) {
            // Chinese names in the order of their pronunciation, as in the Python kernel.
            Collator collator = Collator.getInstance(Locale.CHINA);
            order = Comparator.comparing(card -> text(card, "display_name").toLowerCase(Locale.ROOT), collator);
        } else {
            order = Comparator.comparingDouble(card -> card.get(sortBy) instanceof Number number
                    ? number.doubleValue() : 0);
        }
        cards.sort((isAscending ? order : order.reversed())
                .thenComparing(card -> text(card, "package_name")));
    }

    private static String category(Object value) {
        String text = McpServerDefinition.text(value);
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "", "all" -> "";
            case "other" -> OTHER;
            // The hub names two categories differently from the list the ids are resolved with.
            case "office productivity" -> CATEGORIES.get("office-productivity");
            case "finance & wealth management" -> CATEGORIES.get("finance-wealth");
            default -> categoryLabel(text).orElse(text);
        };
    }

    private static String option(Map<String, Object> params, String key) {
        return McpServerDefinition.text(params.get(key)).toLowerCase(Locale.ROOT);
    }

    private static String text(Map<String, Object> card, String key) {
        return McpServerDefinition.text(card.get(key));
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
