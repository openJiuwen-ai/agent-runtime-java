/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubInstallState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The agent templates installed in one profile, as the {@code agent_templates} interface answers them (port
 * of the local part of the Python package manager).
 *
 * <p>A package is a directory under the profile's {@code agent/workspace/plugins/agent_templates/}, in the
 * {@code local} directory (what the user created or installed) or the {@code built_in} one. Each package has
 * a {@code manifest.json} naming {@code package_type: agent_template}. Packages a request may see are the
 * local and built-in ones — a user's own package is always allowed — plus the Hub packages the request
 * carries in its expert package list; a Hub package that is not installed is not listed, because the Hub
 * download of the Python package manager is not part of this migration.
 *
 * @since 2026-12-23
 */
public final class AgentTemplates {
    /** Most bytes a file preview returns. */
    public static final int PREVIEW_MAX_BYTES = 512 * 1024;

    private final Path pluginsRoot;
    private final List<ExpertPackages.Package> granted;
    private final HubInstallState hubState;

    /**
     * Creates the template access of one profile.
     *
     * @param agentWorkspace the {@code agent/workspace} directory of the profile
     * @param granted the expert packages the request is granted
     */
    public AgentTemplates(Path agentWorkspace, List<ExpertPackages.Package> granted) {
        this.pluginsRoot = agentWorkspace.toAbsolutePath().normalize().resolve("plugins").resolve("agent_templates");
        this.granted = List.copyOf(granted);
        this.hubState = new HubInstallState(this.pluginsRoot);
    }

    /**
     * Lists the templates the request may see.
     *
     * @return {@code templates}, one card per local or built-in package
     */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> cards = new ArrayList<>();
        for (String source : new String[] {"local", "built_in"}) {
            Path root = pluginsRoot.resolve(source);
            if (!Files.isDirectory(root)) {
                continue;
            }
            List<Path> directories = new ArrayList<>();
            try (Stream<Path> stream = Files.list(root)) {
                stream.filter(Files::isDirectory).forEach(directories::add);
            } catch (IOException error) {
                continue;
            }
            directories.sort(Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)));
            for (Path directory : directories) {
                Map<String, Object> card = card(directory, source);
                if (card != null && allowed(directory.getFileName().toString())) {
                    cards.add(card);
                }
            }
        }
        return cards;
    }

    /**
     * Shows one template.
     *
     * @param name the package directory name
     * @return the card
     * @throws IllegalArgumentException when the package is missing or not allowed
     */
    public Map<String, Object> show(String name) {
        Map<String, Object> card = card(directoryOf(name), sourceOf(name));
        if (card == null) {
            throw new IllegalArgumentException("agent_template not found: " + name);
        }
        return card;
    }

    /**
     * Lists the files of one template.
     *
     * @param name the package directory name
     * @return {@code tree}, one entry per file: path, size and directory flag
     * @throws IllegalArgumentException when the package is missing or not allowed
     */
    public List<Map<String, Object>> files(String name) {
        Path root = directoryOf(name);
        List<Map<String, Object>> tree = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                String relative = root.relativize(path).toString().replace('\\', '/');
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", relative.isEmpty() ? "." : relative);
                entry.put("is_dir", Files.isDirectory(path));
                entry.put("size_bytes", Files.isRegularFile(path) ? Files.size(path) : null);
                tree.add(entry);
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("agent_template files cannot be read: " + name);
        }
        tree.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));
        return tree;
    }

    /**
     * Reads one file of a template: text inline, or binary in base64 with its type.
     *
     * @param name the package directory name
     * @param relativePath the file inside the package
     * @return {@code path}, {@code truncated} and {@code content} for text, or {@code content_b64} and
     *         {@code content_type} for binary
     * @throws IllegalArgumentException when the path leaves the package or the file cannot be read
     */
    public Map<String, Object> readFile(String name, String relativePath) {
        Path root = directoryOf(name);
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        String normalized = relativePath.replace('\\', '/').strip();
        if (normalized.contains("..") || normalized.startsWith("/")) {
            throw new IllegalArgumentException("path escapes the package");
        }
        Path target = root.resolve(normalized).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("path not found: " + normalized);
        }
        byte[] content;
        try {
            content = Files.readAllBytes(target);
        } catch (IOException error) {
            throw new IllegalArgumentException("file cannot be read: " + normalized);
        }
        boolean isTruncated = content.length > PREVIEW_MAX_BYTES;
        byte[] limited = isTruncated ? java.util.Arrays.copyOf(content, PREVIEW_MAX_BYTES) : content;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", normalized);
        result.put("truncated", isTruncated);
        String fileName = target.getFileName().toString().toLowerCase(Locale.ROOT);
        if (looksText(limited)) {
            result.put("content", new String(limited, StandardCharsets.UTF_8));
        } else {
            result.put("content_b64", Base64.getEncoder().encodeToString(limited));
            result.put("content_type", mimeHint(fileName));
        }
        return result;
    }

    private Path directoryOf(String name) {
        if (name == null || name.isBlank() || !ExpertPackages.usableId(name.strip())) {
            throw new IllegalArgumentException("agent_template not found: " + name);
        }
        String trimmed = name.strip();
        if (!allowed(trimmed)) {
            throw new IllegalArgumentException("package not allowed: agent_template " + trimmed);
        }
        Path local = pluginsRoot.resolve("local").resolve(trimmed);
        if (Files.isDirectory(local)) {
            return local;
        }
        Path builtIn = pluginsRoot.resolve("built_in").resolve(trimmed);
        if (Files.isDirectory(builtIn)) {
            return builtIn;
        }
        throw new IllegalArgumentException("agent_template not found: " + trimmed);
    }

    private static String sourceOf(String name) {
        // The caller has resolved the directory through directoryOf; the source follows from existence.
        return name;
    }

    /**
     * A user's own or built-in package is always allowed; a Hub id needs the request's grant.
     *
     * @param packageId the id of the package the request names
     * @return whether the package may be shown or installed for this request
     */
    private boolean allowed(String packageId) {
        Set<String> candidates = candidateIds(packageId);
        if (candidates.stream().anyMatch(ExpertPackages::hiddenFromEnterprise)) {
            return false;
        }
        for (String source : new String[] {"built_in"}) {
            for (String id : candidates) {
                if (Files.isDirectory(pluginsRoot.resolve(source).resolve(id))) {
                    return true;
                }
            }
        }
        if (candidates.stream().anyMatch(this::isUserOwned)) {
            return true;
        }
        for (ExpertPackages.Package granted : this.granted) {
            if (granted.kind() == ExpertPackages.Kind.AGENT_TEMPLATE && candidates.contains(granted.id())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the ids a package can be named by: the requested one, its Hub asset id and its runtime package
     * id.
     *
     * @param packageId the package id named by the caller
     * @return the candidate ids of the package
     */
    private Set<String> candidateIds(String packageId) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(packageId);
        hubState.find(packageId).ifPresent(record -> {
            ids.add(record.assetId());
            ids.add(record.packageId());
        });
        return ids;
    }

    /**
     * A package in the local root is the user's own when neither the Hub ledger nor the marketplace names it
     * as a Hub package; the Python visibility rule makes the same distinction.
     *
     * @param packageId the package id to test
     * @return whether the local package belongs to the user
     */
    private boolean isUserOwned(String packageId) {
        if (hubState.find(packageId).isPresent()) {
            return false;
        }
        Map<String, Object> entry = marketplaceIndex().get(packageId);
        if (entry != null && "hub".equals(text(entry.get("source"), ""))) {
            return false;
        }
        return Files.isDirectory(pluginsRoot.resolve("local").resolve(packageId));
    }

    /**
     * The card of one package directory, {@code null} when the manifest is missing or names another type.
     *
     * @param directory the package directory to read
     * @param source the value written as the {@code source} of the card
     * @return the card of the package, {@code null} when it has no usable manifest
     */
    private Map<String, Object> card(Path directory, String source) {
        Path manifestFile = directory.resolve("manifest.json");
        if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Map<String, Object> manifest;
        try {
            manifest = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                    Files.readString(manifestFile, StandardCharsets.UTF_8),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (IOException error) {
            return null;
        }
        if (!"agent_template".equals(manifest.get("package_type"))) {
            return null;
        }
        String id = directory.getFileName().toString();
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", id);
        card.put("packageName", id);
        card.put("package_name", id);
        card.put("displayName", text(manifest.get("display_name"), id));
        card.put("displayDescription", manifest.get("display_description"));
        card.put("display_name_i18n", i18nMap(manifest.get("display_name"), id));
        card.put("description_i18n", i18nMap(manifest.get("display_description"), ""));
        card.put("details", text(manifest.get("description"), ""));
        card.put("category", text(manifest.get("category"), ""));
        card.put("source", source);
        card.put("editable", "local".equals(source));
        card.put("version", text(manifest.get("version"), ""));
        card.put("tags", manifest.get("tags") instanceof List<?> tags ? tags : List.of());
        card.put("avatar", avatarDataUrl(directory, manifest));
        card.put("update_time", marketplaceUpdateTime(id, directory, manifestFile));
        card.put("skills", mapSkills(directory, manifest));
        card.put("tools", mapClassEntries(manifest, "tools"));
        card.put("rails", mapClassEntries(manifest, "rails"));
        card.put("mcps", mapMcps(directory, manifest));
        Map<String, Object> marketplace = marketplaceIndex().get(id);
        card.put("installed", marketplace != null && Boolean.TRUE.equals(marketplace.get("installed")));
        card.put("quickInputs", manifest.get("quick_inputs") instanceof List<?> quick ? quick : List.of());
        if (manifest.get("runtime") instanceof Map<?, ?> runtime) {
            Map<String, Object> runtimeCard = new LinkedHashMap<>();
            runtime.forEach((key, value) -> runtimeCard.put(String.valueOf(key), value));
            card.put("runtime", runtimeCard);
        }
        card.put("persona", personaText(directory));
        return card;
    }

    /**
     * Returns the persona markdown of a template: the zh/cn file first, then en, then any markdown file.
     *
     * @param directory the package directory
     * @return the persona markdown, or an empty string when the package has none
     */
    private static String personaText(Path directory) {
        Path persona = directory.resolve("persona");
        if (!Files.isDirectory(persona)) {
            return "";
        }
        for (String language : new String[] {"zh", "cn", "en"}) {
            Path languageDirectory = persona.resolve(language);
            if (!Files.isDirectory(languageDirectory)) {
                continue;
            }
            String text = firstMarkdown(languageDirectory);
            if (text != null) {
                return text;
            }
        }
        for (String language : new String[] {"zh", "cn", "en"}) {
            try (Stream<Path> files = Files.list(persona)) {
                for (Path file : files.filter(path -> path.getFileName().toString().endsWith("." + language + ".md"))
                        .sorted().toList()) {
                    String text = readPackageText(directory, directory.relativize(file).toString());
                    if (text != null) {
                        return text;
                    }
                }
            } catch (IOException ignored) {
                // The next language or the flat files are tried.
            }
        }
        String text = firstMarkdown(persona);
        return text == null ? "" : text;
    }

    private static String firstMarkdown(Path directory) {
        String markdown = null;
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)
                    .endsWith(".md")).sorted().toList()) {
                String text = readPackageText(directory, file.getFileName().toString());
                if (text != null) {
                    markdown = text;
                    break;
                }
            }
        } catch (IOException ignored) {
            // A directory that cannot be listed has no persona.
        }
        return markdown;
    }

    /**
     * Ports {@code _map_mcps}: the manifest mcps entries from connector, id, file or dir references.
     *
     * @param directory the package directory the references are relative to
     * @param manifest the parsed {@code manifest.json}
     * @return the MCP entries of the manifest as the protocol writes them, empty when there are none
     */
    private List<Map<String, Object>> mapMcps(Path directory, Map<String, Object> manifest) {
        if (!(manifest.get("mcps") instanceof List<?> specs)) {
            return List.of();
        }
        List<Map<String, Object>> cards = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object spec : specs) {
            if (!(spec instanceof Map<?, ?> values)) {
                continue;
            }
            Object connector = values.get("connector");
            if (connector instanceof String text && !text.isBlank()) {
                String name = text.strip();
                // The connector catalog is not available here; the connector name is the display name
                // unless the entry overrides it, the same fallback the Python applier uses.
                Object rawName = values.get("display_name");
                Object displayName = rawName != null && !String.valueOf(rawName).isBlank() ? rawName : name;
                Object rawDescription = values.get("display_description");
                Object description = rawDescription != null && !String.valueOf(rawDescription).isBlank()
                        ? rawDescription : "";
                addMcpCard(cards, seen, name, displayName, description, "connector");
                continue;
            }
            Object id = values.get("id") != null ? values.get("id")
                    : values.get("server_id") != null ? values.get("server_id") : values.get("name");
            if (id instanceof String text && !text.isBlank()) {
                addMcpCard(cards, seen, text.strip(), values.get("display_name"),
                        values.get("display_description"), "package");
                continue;
            }
            Object file = values.get("file");
            if (file instanceof String text && !text.isBlank()) {
                addMcpCardsFromText(cards, seen, readPackageText(directory, text.strip()));
                continue;
            }
            Object dir = values.get("dir");
            if (dir instanceof String text && !text.isBlank()) {
                String prefix = text.strip().replace('\\', '/').replaceAll("/+$", "");
                for (String fileName : new String[] {"mcp.json", "mcps.json"}) {
                    String content = readPackageText(directory, prefix + "/" + fileName);
                    if (content != null) {
                        addMcpCardsFromText(cards, seen, content);
                        break;
                    }
                }
            }
        }
        return cards;
    }

    private void addMcpCardsFromText(List<Map<String, Object>> cards, Set<String> seen, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        Map<String, Object> data;
        try {
            data = new com.fasterxml.jackson.databind.ObjectMapper().readValue(content,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (Exception error) {
            return;
        }
        if (data.get("mcpServers") instanceof Map<?, ?> servers) {
            for (Object name : servers.keySet()) {
                if (name instanceof String text && !text.isBlank()) {
                    addMcpCard(cards, seen, text.strip(), text.strip(), "", "package");
                }
            }
            return;
        }
        if (data.get("servers") instanceof List<?> servers) {
            for (Object server : servers) {
                if (!(server instanceof Map<?, ?> values)) {
                    continue;
                }
                Object id = values.get("server_id") != null ? values.get("server_id") : values.get("name");
                if (id instanceof String text && !text.isBlank()) {
                    addMcpCard(cards, seen, text.strip(), text.strip(), values.get("description"), "package");
                }
            }
        }
    }

    private static void addMcpCard(List<Map<String, Object>> cards, Set<String> seen, String id,
            Object displayName, Object description, String kind) {
        if (id == null || id.isEmpty() || !seen.add(id)) {
            return;
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", id);
        card.put("displayName", i18n(displayName, id));
        card.put("displayDescription", i18n(description, ""));
        card.put("kind", kind);
        cards.add(card);
    }

    /**
     * Reads one package-relative text file, {@code null} when it is missing or outside the package.
     *
     * @param directory the package directory the path is relative to
     * @param relative the package-relative path of the file
     * @return the text of the file, {@code null} when it is missing or outside the package
     */
    private static String readPackageText(Path directory, String relative) {
        Path target = directory.resolve(relative.replace('\\', '/')).normalize();
        if (!target.startsWith(directory) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            return Files.readString(target, StandardCharsets.UTF_8);
        } catch (IOException error) {
            return null;
        }
    }

    /**
     * Ports {@code _resolve_package_avatar}: the manifest avatar file inlined as a data URL.
     *
     * @param directory the package directory the avatar is relative to
     * @param manifest the parsed {@code manifest.json}
     * @return the avatar as a data URL, an empty string when the manifest names none
     */
    private static String avatarDataUrl(Path directory, Map<String, Object> manifest) {
        Object reference = manifest.get("avatar");
        if (!(reference instanceof String text) || text.isBlank()) {
            return "";
        }
        String relative = text.strip();
        if (relative.contains("..") || relative.startsWith("/")) {
            return "";
        }
        Path file = directory.resolve(relative).normalize();
        if (!file.startsWith(directory) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        String mime = switch (name.endsWith(".png") ? "png" : name.endsWith(".jpg") || name.endsWith(".jpeg")
                ? "jpg" : name.endsWith(".svg") ? "svg" : name.endsWith(".gif") ? "gif"
                : name.endsWith(".webp") ? "webp" : "") {
            case "png" -> "image/png";
            case "jpg" -> "image/jpeg";
            case "svg" -> "image/svg+xml";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> "";
        };
        if (mime.isEmpty()) {
            return "";
        }
        try {
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(file));
        } catch (IOException error) {
            return "";
        }
    }

    /**
     * Ports {@code _plugin_update_time}: the marketplace entry first, then the manifest file time.
     *
     * @param id the id of the package as the marketplace names it
     * @param directory the package directory
     * @param manifestFile the manifest file of the package
     * @return the update time in the unit the marketplace uses
     */
    private long marketplaceUpdateTime(String id, Path directory, Path manifestFile) {
        Map<String, Object> entry = marketplaceIndex().get(id);
        if (entry != null && entry.get("update_time") instanceof Number number) {
            return number.longValue();
        }
        try {
            return Files.getLastModifiedTime(manifestFile).toMillis();
        } catch (IOException error) {
            return 0L;
        }
    }

    /**
     * The {@code marketplace.json} entries of the kind, indexed by id.
     *
     * @return the entries of the marketplace of this kind, keyed by id
     */
    private Map<String, Map<String, Object>> marketplaceIndex() {
        Path file = pluginsRoot.resolve("marketplace.json");
        Map<String, Map<String, Object>> index = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return index;
        }
        try {
            Map<String, Object> payload = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                    Files.readString(file, StandardCharsets.UTF_8),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            if (payload.get("plugins") instanceof List<?> entries) {
                for (Object entry : entries) {
                    if (entry instanceof Map<?, ?> values && values.get("id") instanceof String id && !id.isBlank()) {
                        Map<String, Object> map = new LinkedHashMap<>();
                        values.forEach((key, value) -> map.put(String.valueOf(key), value));
                        index.put(id, map);
                    }
                }
            }
        } catch (IOException error) {
            // A registry that cannot be read leaves the cards without marketplace data.
        }
        return index;
    }

    /**
     * The manifest skills mapped to ability cards, named by the frontmatter of their SKILL.md.
     *
     * @param directory the package directory the skills are relative to
     * @param manifest the parsed {@code manifest.json}
     * @return the ability cards of the manifest skills, in manifest order
     */
    private List<Map<String, Object>> mapSkills(Path directory, Map<String, Object> manifest) {
        if (!(manifest.get("skills") instanceof List<?> specs)) {
            return List.of();
        }
        List<Map<String, Object>> cards = new ArrayList<>();
        for (Object spec : specs) {
            String skillId = skillIdFromSpec(spec);
            if (skillId == null) {
                continue;
            }
            Map<String, Object> meta = frontmatter(directory, "skills/" + skillId + "/SKILL.md");
            String name = meta.get("name") instanceof String text && !text.isBlank() ? text : skillId;
            String description = meta.get("description") instanceof String text ? text : "";
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("id", skillId);
            card.put("displayName", i18n(name, skillId));
            card.put("displayDescription", i18n(description, ""));
            card.put("avatar", "");
            cards.add(card);
        }
        return cards;
    }

    /**
     * The manifest tools and rails mapped to ability cards: a class or an id names the ability.
     *
     * @param manifest the parsed {@code manifest.json}
     * @param key the manifest key that lists the entries, {@code tools} or {@code rails}
     * @return the ability cards of the entries, in manifest order
     */
    private List<Map<String, Object>> mapClassEntries(Map<String, Object> manifest, String key) {
        if (!(manifest.get(key) instanceof List<?> specs)) {
            return List.of();
        }
        List<Map<String, Object>> cards = new ArrayList<>();
        for (Object spec : specs) {
            if (!(spec instanceof Map<?, ?> values)) {
                continue;
            }
            Object entry = values.containsKey("class") ? values.get("class") : values.get("id");
            String id = entry instanceof String text && !text.isBlank() ? text.strip() : "";
            if (id.isEmpty()) {
                continue;
            }
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("id", id);
            card.put("displayName", i18n(values.get("display_name"), id));
            card.put("displayDescription", i18n(values.get("display_description"), ""));
            cards.add(card);
        }
        return cards;
    }

    /**
     * The skill id is the base name of the directory the entry names.
     *
     * @param spec a skill entry, a path or an object that names one
     * @return the id of the skill, {@code null} when the entry names none
     */
    private static String skillIdFromSpec(Object spec) {
        String raw = null;
        if (spec instanceof String text && !text.isBlank()) {
            raw = text.strip();
        } else if (spec instanceof Map<?, ?> values) {
            Object dir = values.containsKey("dir") ? values.get("dir") : values.get("id");
            raw = dir instanceof String text && !text.isBlank() ? text.strip() : null;
        }
        if (raw == null) {
            return null;
        }
        String base = raw.substring(raw.replace('\\', '/').lastIndexOf('/') + 1);
        return base.isEmpty() ? null : base;
    }

    /**
     * The {@code name} and {@code description} of a SKILL.md frontmatter block.
     *
     * @param directory the package directory the skill file is relative to
     * @param relative the package-relative path of the {@code SKILL.md}
     * @return the frontmatter fields that could be read, empty when the file has none
     */
    private Map<String, Object> frontmatter(Path directory, String relative) {
        Map<String, Object> meta = new LinkedHashMap<>();
        try {
            String text = Files.readString(directory.resolve(relative), StandardCharsets.UTF_8);
            if (!text.startsWith("---")) {
                return meta;
            }
            int end = text.indexOf("\n---", 3);
            if (end < 0) {
                return meta;
            }
            for (String line : text.substring(3, end).split("\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                meta.putIfAbsent(line.substring(0, colon).strip(),
                        line.substring(colon + 1).strip().replaceAll("\"+$", ""));
            }
        } catch (IOException error) {
            // A skill without a readable SKILL.md keeps the directory name.
        }
        return meta;
    }

    /**
     * An i18n value: a string as it is, an object by its zh value, else the fallback.
     *
     * @param value the value as the manifest writes it
     * @param fallback the value to use when the object names no usable language
     * @return the text of the value
     */
    private static Object i18n(Object value, String fallback) {
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Map<?, ?> values && values.get("zh") instanceof String text && !text.isBlank()) {
            return text;
        }
        return fallback;
    }

    private static String text(Object value, String fallback) {
        return value instanceof String text && !text.isBlank() ? text : fallback;
    }

    /**
     * Returns the zh/en projection of a display value, the shape the gateway cards carry.
     *
     * @param value the value of the manifest field
     * @param fallback the value used for a missing language
     * @return the map with {@code zh} and {@code en} entries
     */
    private static Map<String, String> i18nMap(Object value, String fallback) {
        String zh = fallback;
        String en = fallback;
        if (value instanceof String text) {
            zh = text;
            en = text;
        }
        if (value instanceof Map<?, ?> values) {
            if (values.get("zh") instanceof String text && !text.isBlank()) {
                zh = text;
            }
            if (values.get("en") instanceof String text && !text.isBlank()) {
                en = text;
            }
        }
        return Map.of("zh", zh, "en", en);
    }

    /**
     * Python's rule: a NUL byte, or many unprintable control characters, make a binary file.
     *
     * @param sample the leading bytes of the file
     * @return whether the bytes look like text rather than a binary file
     */
    private static boolean looksText(byte[] sample) {
        if (sample.length == 0) {
            return true;
        }
        int textish = 0;
        for (byte value : sample) {
            int unsigned = value & 0xFF;
            if (unsigned == 0) {
                return false;
            }
            if (unsigned == 9 || unsigned == 10 || unsigned == 13 || unsigned >= 32) {
                textish++;
            }
        }
        return textish / (double) sample.length >= 0.85D;
    }

    /**
     * Returns the MIME type of a file name, or the generic binary type when the extension is unknown.
     *
     * @param name the file name
     * @return the MIME type
     */
    private static String mimeHint(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "application/octet-stream";
        }
        return switch (name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "md" -> "text/markdown";
            case "txt" -> "text/plain";
            case "json" -> "application/json";
            case "yaml", "yml" -> "application/yaml";
            case "html", "htm" -> "text/html";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "svg" -> "image/svg+xml";
            case "pdf" -> "application/pdf";
            case "zip" -> "application/zip";
            default -> "application/octet-stream";
        };
    }
}
