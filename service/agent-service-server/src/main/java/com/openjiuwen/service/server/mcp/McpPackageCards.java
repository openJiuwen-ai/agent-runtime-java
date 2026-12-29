/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Builds the cards and the details of installed packages, of connectors of a hub and of the servers an administrator
 * preset.
 *
 * @since 2026-12-28
 */
final class McpPackageCards {
    /** Source of a server an administrator preset. */
    static final String ENTERPRISE = "enterprise";

    private static final Logger log = LoggerFactory.getLogger(McpPackageCards.class);
    private static final String DISCONNECTED = "disconnected";
    private static final String SKILL_FILE = "SKILL.md";
    private static final String MASK = "***";
    private static final String ZH = "zh";
    private static final String EN = "en";
    private static final Pattern SKILL_DESCRIPTION = Pattern.compile("^description:[ \\t]*(\\S.*?)\\s*$",
            Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
    private static final int MAX_SKILL_BYTES = 64 * 1024;

    /** An icon is sent inside the answer, so a large one would slow every list down. */
    private static final int MAX_ICON_BYTES = 256 * 1024;
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G'};

    private McpPackageCards() {
    }

    /**
     * Builds the card of an installed package.
     *
     * @param item the package
     * @param state its state in {@code state.json}
     * @return the card
     */
    static Map<String, Object> card(McpPackage item, String state) {
        Map<String, Object> manifest = item.manifest();
        Map<String, Object> card = base(item.id(), item.id(),
                localized(manifest.get("display_name"), item.name()),
                localized(manifest.get("display_description"), item.description()));
        card.put("category", McpServerDefinition.text(manifest.get("category")));
        card.put("integration_type", item.integrationType());
        card.put("update_time", updateTime(item));
        card.put("connection_state", List.of(McpStateStore.CONNECTED, McpStateStore.CONNECTING).contains(state)
                ? state : DISCONNECTED);
        card.put("has_bundled_skills", !skills(item).isEmpty());
        card.put("icon", icon(item));
        card.put("source", item.origin());
        putTags(card, manifest.get("tags") instanceof Collection<?> tags ? tags : List.of());
        card.put("installed", true);
        card.put("version", item.version());
        card.put("installedVersion", item.version());
        return card;
    }

    /**
     * Extends the card of a package by the fields of the detail page.
     *
     * @param card the card
     * @param item the package
     * @return the detail; values of headers and environment variables are masked
     */
    static Map<String, Object> detail(Map<String, Object> card, McpPackage item) {
        Map<String, Object> detail = new LinkedHashMap<>(card);
        Object examples = item.manifest().get("examples") instanceof Map<?, ?> languages
                ? first(languages.get(ZH), languages.get(EN)) : List.of();
        boolean hasServer = McpPackage.TYPE_STDIO.equals(item.integrationType())
                || McpPackage.TYPE_REMOTE.equals(item.integrationType());
        List<Map<String, Object>> skills = skills(item);
        detail.put("examples", McpServerDefinition.textList(examples));
        detail.put("mcp_spec", hasServer ? masked(item.integration()) : null);
        detail.put("cli_spec_present", McpPackage.TYPE_CLI.equals(item.integrationType()));
        detail.put("bundled_skills", skills.stream().map(skill -> skill.get("name")).toList());
        detail.put("skills", skills);
        detail.put("tools", List.of());
        return detail;
    }

    /**
     * Builds the card of a connector that is not installed.
     *
     * @param asset the connector
     * @param sourceId configured source it comes from, empty in the personal edition
     * @return the card
     */
    static Map<String, Object> card(McpHubAsset asset, String sourceId) {
        Map<String, Object> card = base(asset.id(), asset.name(), both(asset.displayName()), both(asset.summary()));
        card.put("category", asset.category());
        card.put("integration_type", "");
        card.put("update_time", asset.updateTime());
        card.put("connection_state", DISCONNECTED);
        card.put("has_bundled_skills", false);
        card.put("icon", asset.icon().isEmpty() ? null : asset.icon());
        card.put("source", McpPackage.ORIGIN_HUB);
        putTags(card, asset.tags());
        card.put("installed", false);
        card.put("version", asset.version());
        card.put("version_id", asset.version());
        putPopularity(card, asset);
        if (!sourceId.isEmpty()) {
            card.put("source_id", sourceId);
        }
        return card;
    }

    /**
     * Adds what only the hub knows about an installed package.
     *
     * @param card card of the package
     * @param asset the same connector in the hub
     */
    static void putPopularity(Map<String, Object> card, McpHubAsset asset) {
        card.put("publisher_name", asset.publisher());
        card.putAll(asset.metrics());
        if ("".equals(card.get("category"))) {
            // Without it the package would vanish from its category when it is installed.
            card.put("category", asset.category());
        }
    }

    /**
     * Builds the detail of a connector that is not installed.
     *
     * @param asset the connector with its description
     * @param sourceId configured source it comes from, empty in the personal edition
     * @return the detail
     */
    static Map<String, Object> detail(McpHubAsset asset, String sourceId) {
        Map<String, Object> detail = card(asset, sourceId);
        Map<String, String> description = both(asset.description().isEmpty() ? asset.summary() : asset.description());
        detail.put("description", description.get(ZH));
        detail.put("description_i18n", description);
        putNoDetails(detail);
        return detail;
    }

    /**
     * Builds the card of a server an administrator preset. The administrator delivers it, so it counts as connected; a
     * turn that selects it reports when it is not.
     *
     * @param server entry of the template
     * @return the card with the fields of the detail page
     */
    static Map<String, Object> preset(Map<String, Object> server) {
        String name = McpServerDefinition.text(server.get("name"));
        String description = McpServerDefinition.text(server.get("description"));
        Map<String, Object> card = base(name, name, both(name),
                both(description.isEmpty() ? "Enterprise preset MCP" : description));
        card.put("category", McpServerDefinition.text(server.get("category")));
        card.put("integration_type", McpPackage.TYPE_REMOTE);
        card.put("update_time", McpHubAsset.timestamp(server.get("update_time")));
        card.put("connection_state", McpStateStore.CONNECTED);
        card.put("has_bundled_skills", false);
        card.put("icon", null);
        card.put("source", ENTERPRISE);
        putTags(card, List.of());
        card.put("installed", true);
        card.put("transport", McpServerDefinition.transportOf(server));
        String url = McpServerDefinition.text(server.get("url"));
        card.put("url", url.isEmpty() ? null : url);
        Map<String, String> headers = McpServerDefinition.textMap(server.get("headers"));
        headers.replaceAll((key, value) -> MASK);
        card.put("headers", headers);
        card.put("timeout_s", server.get("timeout_s"));
        card.put("server_tls_verify", server.get("server_tls_verify"));
        putNoDetails(card);
        return card;
    }

    /**
     * Returns the content time of a package.
     *
     * @param item the package
     * @return the time of the manifest, else that of its file
     */
    private static long updateTime(McpPackage item) {
        long result = McpHubAsset.timestamp(item.manifest().get("update_time"));
        if (result == 0) {
            try {
                result = Files.getLastModifiedTime(item.root().resolve("manifest.json")).toMillis();
            } catch (IOException e) {
                log.debug("Time of a connector package unknown, package={}", item.id());
            }
        }
        return result;
    }

    private static Map<String, Object> base(String id, String name, Map<String, String> displayName,
            Map<String, String> description) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", id);
        card.put("package_name", name);
        card.put("name", name);
        card.put("display_name", displayName.get(ZH));
        card.put("display_name_i18n", displayName);
        card.put("description", description.get(ZH));
        card.put("description_i18n", description);
        card.put("editable", false);
        return card;
    }

    private static void putNoDetails(Map<String, Object> card) {
        card.put("examples", List.of());
        card.put("mcp_spec", null);
        card.put("cli_spec_present", false);
        card.put("bundled_skills", List.of());
        card.put("skills", List.of());
        card.put("tools", List.of());
    }

    private static void putTags(Map<String, Object> card, Collection<?> tags) {
        List<String> plain = new ArrayList<>();
        List<Map<String, String>> localized = new ArrayList<>();
        for (Object tag : tags) {
            Map<String, String> languages = localized(tag, tag instanceof String text ? text.strip() : "");
            if (!languages.get(ZH).isEmpty()) {
                plain.add(languages.get(ZH));
                localized.add(languages);
            }
        }
        card.put("tags", plain);
        card.put("tags_i18n", localized);
    }

    private static Map<String, String> both(String text) {
        return Map.of(ZH, text, EN, text);
    }

    /**
     * Reads a text in two languages. One that is missing is replaced by the other, then by the fallback.
     *
     * @param value object with a text per language, anything else counts as no text
     * @param fallback text for a missing language, empty for none
     * @return the texts by language, empty ones when nothing is given
     */
    private static Map<String, String> localized(Object value, String fallback) {
        String zh = "";
        String en = "";
        if (value instanceof Map<?, ?> languages) {
            zh = McpServerDefinition.text(languages.get(ZH));
            en = McpServerDefinition.text(languages.get(EN));
        }
        String any = fallback.isEmpty() ? zh + (zh.isEmpty() ? en : "") : fallback;
        return Map.of(ZH, zh.isEmpty() ? any : zh, EN, en.isEmpty() ? any : en);
    }

    private static Object first(Object value, Object fallback) {
        return value instanceof Collection<?> items && !items.isEmpty() ? value : fallback;
    }

    private static Map<String, Object> masked(Map<String, Object> server) {
        Map<String, Object> result = new LinkedHashMap<>(server);
        for (String key : List.of("headers", "env")) {
            if (server.get(key) instanceof Map<?, ?>) {
                Map<String, String> values = McpServerDefinition.textMap(server.get(key));
                values.replaceAll((name, value) -> MASK);
                result.put(key, values);
            }
        }
        return result;
    }

    /**
     * Lists the skills of a package: a declared directory is one skill, or it holds one per directory.
     *
     * @param item the package
     * @return name and description of each skill, sorted by name within a declared directory
     */
    private static List<Map<String, Object>> skills(McpPackage item) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Path directory : item.skillDirectories()) {
            if (Files.isRegularFile(directory.resolve(SKILL_FILE), LinkOption.NOFOLLOW_LINKS)) {
                result.add(skill(item.id(), directory));
                continue;
            }
            try (Stream<Path> entries = Files.list(directory)) {
                entries.filter(entry -> Files.isRegularFile(entry.resolve(SKILL_FILE), LinkOption.NOFOLLOW_LINKS))
                        .sorted()
                        .forEach(entry -> result.add(skill(entry.getFileName().toString(), entry)));
            } catch (IOException | UncheckedIOException e) {
                log.warn("Skills of a connector package cannot be listed, package={}", item.id(), e);
            }
        }
        return result;
    }

    private static Map<String, Object> skill(String name, Path directory) {
        String text = "";
        try (InputStream content = Files.newInputStream(directory.resolve(SKILL_FILE))) {
            text = new String(content.readNBytes(MAX_SKILL_BYTES), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("Description of a bundled skill unreadable, skill={}", name);
        }
        Matcher matcher = SKILL_DESCRIPTION.matcher(text);
        return Map.of("name", name, "description",
                matcher.find() ? matcher.group(1).replaceAll("^[\"']+|[\"']+$", "") : "");
    }

    /**
     * Returns the icon as a data address, null when there is none the browser could show.
     *
     * @param item the package
     * @return the PNG as a {@code data:} address, or null
     */
    private static String icon(McpPackage item) {
        String result = null;
        if (item.icon() != null) {
            try (InputStream content = Files.newInputStream(item.icon())) {
                byte[] image = content.readNBytes(MAX_ICON_BYTES + 1);
                if (image.length <= MAX_ICON_BYTES && startsWithPngMark(image)) {
                    result = "data:image/png;base64," + Base64.getEncoder().encodeToString(image);
                }
            } catch (IOException e) {
                log.debug("Icon of a connector package unreadable, package={}", item.id());
            }
        }
        return result;
    }

    private static boolean startsWithPngMark(byte[] image) {
        boolean isPng = image.length > PNG.length;
        for (int i = 0; isPng && i < PNG.length; i++) {
            isPng = image[i] == PNG[i];
        }
        return isPng;
    }
}
