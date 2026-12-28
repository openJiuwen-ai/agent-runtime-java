/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the cards and the details of the servers a user registered. {@link McpPackageCards} does so for packages.
 *
 * @since 2026-12-23
 */
final class McpCards {
    private static final String LOCAL = "local";
    private static final String DESCRIPTION = "User-defined custom MCP server";
    private static final String DESCRIPTION_ZH = "\u7528\u6237\u81ea\u5b9a\u4e49\u7684 MCP \u670d\u52a1";
    private static final Set<String> MINE_FILTERS = Set.of("mine", LOCAL);
    private static final String MASK = "***";
    private static final List<String> SECRET_NAMES = List.of("api_key", "access_key", "secret_key", "project_id",
            "auth_code", "auth_token", "amap_key", "map_ak", "token", "authorization", "secret");
    private static final List<String> SECRET_VALUES = List.of("bearer ", "api-key ", "secret-");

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
     * Builds the {@code item} of register and connect answers. As in the Python kernel, a value is masked when its name
     * or its content looks like a secret; the other values are returned as the user typed them.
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
                item.put(key, isSecret(key, server.get(key)) ? MASK : server.get(key));
            }
        }
        for (String key : List.of("env", "headers")) {
            if (server.get(key) != null) {
                Map<String, String> masked = McpServerDefinition.textMap(server.get(key));
                masked.replaceAll((entry, value) -> isSecret(entry, value) ? MASK : value);
                item.put(key, masked);
            }
        }
        return item;
    }

    /**
     * The rule of {@code sanitize.py} of the Python kernel
     * (<a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a>, code repository, at {@code f30533dc}).
     *
     * @param name name of a header or an environment variable
     * @param value its value, checked when it is a text
     * @return true when the name or the value looks like a credential
     */
    private static boolean isSecret(String name, Object value) {
        String lowerName = name.toLowerCase(Locale.ROOT);
        String lowerValue = value instanceof String text ? text.toLowerCase(Locale.ROOT) : "";
        return SECRET_NAMES.stream().anyMatch(lowerName::contains)
                || SECRET_VALUES.stream().anyMatch(lowerValue::contains);
    }

    /**
     * Tells whether a list request asks for the user's own connectors. Everything else is a view of the store.
     *
     * @param params parameters of the request
     * @return true for {@code mine} and its older name {@code local}
     */
    static boolean isMine(Map<String, Object> params) {
        return MINE_FILTERS.contains(McpServerDefinition.text(params.get("filter")).toLowerCase(Locale.ROOT));
    }

    /**
     * Selects, sorts and pages the cards of a list request.
     *
     * @param cards every card of the requested view
     * @param params parameters of the request
     * @return the answer
     * @throws McpRequestException when a parameter has a value the list cannot honour
     */
    static Map<String, Object> list(List<Map<String, Object>> cards, Map<String, Object> params) {
        return McpListQuery.of(params).answer(cards);
    }
}
