/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Finds the connector packages of one user and reads their manifests, as {@code common/mcp_package_manifest.py} of the
 * Python kernel does: wrong display data is logged and replaced, a wrong integration refuses the package.
 *
 * @since 2026-12-28
 */
final class McpPackages {
    /** Directory of the packages installed from the hub or a source. */
    static final String HUB_DIRECTORY = "mcp_hub";

    /** Directory of the packages imported from a local directory. */
    static final String LOCAL_DIRECTORY = "mcp_local";

    private static final Logger log = LoggerFactory.getLogger(McpPackages.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String MANIFEST = "manifest.json";
    private static final String ENTRYPOINT_ARGUMENT = "${MCP_PACKAGE_ENTRYPOINT}";
    private static final Set<String> INTEGRATION_TYPES = Set.of(McpPackage.TYPE_STDIO, McpPackage.TYPE_REMOTE,
            McpPackage.TYPE_CLI, McpPackage.TYPE_SKILLS);
    private static final Set<String> CREDENTIAL_TYPES = Set.of(McpPackage.CREDENTIALS_TOKEN,
            McpPackage.CREDENTIALS_CLI, McpPackage.CREDENTIALS_OAUTH);

    /** Directory by origin, in the order in which a package id is looked up. */
    private final Map<String, Path> roots = new LinkedHashMap<>();

    /**
     * Opens the packages of one user. Nothing is read yet.
     *
     * @param mcpDirectory MCP directory of the user
     */
    McpPackages(Path mcpDirectory) {
        roots.put(McpPackage.ORIGIN_BUILTIN, mcpDirectory.resolve(McpStateStore.BUILTIN_PACKAGES));
        roots.put(McpPackage.ORIGIN_HUB, mcpDirectory.resolve(HUB_DIRECTORY));
        roots.put(McpPackage.ORIGIN_LOCAL, mcpDirectory.resolve(LOCAL_DIRECTORY));
    }

    /**
     * Returns the directory new packages of an origin belong in.
     *
     * @param origin {@code hub} or {@code local}
     * @return the directory, which may not exist yet
     */
    Path directoryOf(String origin) {
        return roots.get(origin);
    }

    /**
     * Finds one package.
     *
     * @param id package id
     * @return the package, empty when there is none or its manifest is refused
     */
    Optional<McpPackage> find(String id) {
        if (id.startsWith(".") || !McpNames.isPathSafe(id)) {
            // A hidden directory is a package that is being installed or removed.
            return Optional.empty();
        }
        for (Map.Entry<String, Path> root : roots.entrySet()) {
            try {
                Path directory = root.getValue().resolve(id);
                if (Files.isDirectory(directory)) {
                    Optional<McpPackage> found = tryRead(directory, root.getKey());
                    if (found.isPresent()) {
                        return found;
                    }
                }
            } catch (InvalidPathException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Reads every package. Of two packages with the same id the one found first counts.
     *
     * @return the packages by origin and id; those with a refused manifest are left out and logged
     */
    List<McpPackage> list() {
        Map<String, McpPackage> result = new LinkedHashMap<>();
        roots.forEach((origin, root) -> {
            if (!Files.isDirectory(root)) {
                return;
            }
            try (Stream<Path> entries = Files.list(root)) {
                entries.filter(Files::isDirectory).filter(path -> !path.getFileName().toString().startsWith("."))
                        .sorted().forEach(path -> tryRead(path, origin)
                                .ifPresent(item -> result.putIfAbsent(item.id(), item)));
            } catch (IOException | UncheckedIOException e) {
                log.warn("Connector packages cannot be listed, origin={}", origin, e);
            }
        });
        return new ArrayList<>(result.values());
    }

    private static Optional<McpPackage> tryRead(Path directory, String origin) {
        try {
            return Optional.of(read(directory, origin));
        } catch (InvalidPackageException e) {
            log.warn("Connector package skipped, package={} reason={}", directory.getFileName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Reads one package.
     *
     * @param directory package directory; its name is the package id
     * @param origin origin to note
     * @return the package
     * @throws InvalidPackageException when the package does not satisfy the contract
     */
    static McpPackage read(Path directory, String origin) throws InvalidPackageException {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) {
            throw new InvalidPackageException("MCP package directory must be a directory and no symbolic link");
        }
        Path root;
        try {
            root = directory.toRealPath();
        } catch (IOException e) {
            throw new InvalidPackageException("MCP package directory cannot be read");
        }
        if (Files.isSymbolicLink(root.resolve(MANIFEST))) {
            throw new InvalidPackageException("manifest.json must not be a symbolic link");
        }
        Map<String, Object> manifest = json(root.resolve(MANIFEST), MANIFEST);
        if (!"mcp".equals(manifest.get("package_type"))) {
            throw new InvalidPackageException("manifest field package_type must equal mcp");
        }
        if (!(manifest.get("integration") instanceof Map<?, ?> integration)) {
            throw new InvalidPackageException("manifest field integration must be an object");
        }
        String type = McpServerDefinition.text(integration.get("type"));
        if (!INTEGRATION_TYPES.contains(type)) {
            throw new InvalidPackageException(
                    "manifest integration.type must be stdio-mcp, remote-mcp, cli, or skill-only");
        }
        Map<String, Object> declared = McpPackage.TYPE_SKILLS.equals(type) ? new LinkedHashMap<>()
                : json(declared(root, integration.get("file"), "integration.file", false), "integration.file");
        if (McpPackage.TYPE_STDIO.equals(type) || McpPackage.TYPE_REMOTE.equals(type)) {
            declared = server(declared, type);
        }
        if (integration.containsKey("entrypoint")) {
            insertEntrypoint(root, integration.get("entrypoint"), type, declared);
        }
        String id = root.getFileName().toString();
        String name = textOr(manifest.get("name"), id);
        Map<String, Object> credentials = new LinkedHashMap<>();
        String credentialsType = credentials(root, manifest.get("credentials"), credentials);
        return new McpPackage(root, id, origin, textOr(manifest.get("version"), ""), name,
                textOr(manifest.get("description"), ""), type, declared, credentialsType, credentials,
                icon(root, manifest.get("icon")).orElse(null), skills(root, manifest.get("skills")), manifest);
    }

    private static Map<String, Object> server(Map<String, Object> file, String type) throws InvalidPackageException {
        if (!(file.get("mcpServers") instanceof Map<?, ?> servers) || servers.size() != 1
                || !(servers.values().iterator().next() instanceof Map<?, ?> only)) {
            throw new InvalidPackageException("an MCP package must declare exactly one mcpServers entry");
        }
        Map<String, Object> server = new LinkedHashMap<>();
        only.forEach((key, value) -> server.put(String.valueOf(key), value));
        String required = McpPackage.TYPE_STDIO.equals(type) ? "command" : "url";
        if (!(server.get(required) instanceof String value) || value.isBlank()) {
            throw new InvalidPackageException(type + " integration requires server " + required);
        }
        return server;
    }

    private static void insertEntrypoint(Path root, Object entrypoint, String type, Map<String, Object> server)
            throws InvalidPackageException {
        if (!McpPackage.TYPE_STDIO.equals(type)) {
            throw new InvalidPackageException("manifest integration.entrypoint requires stdio-mcp");
        }
        String file = declared(root, entrypoint, "integration.entrypoint", false).toString();
        List<?> arguments = server.get("args") instanceof List<?> given ? given : List.of();
        if (arguments.stream().filter(ENTRYPOINT_ARGUMENT::equals).count() != 1) {
            throw new InvalidPackageException("integration.entrypoint requires exactly one " + ENTRYPOINT_ARGUMENT
                    + " argument");
        }
        server.put("args", arguments.stream().map(argument -> ENTRYPOINT_ARGUMENT.equals(argument) ? file
                : (Object) argument).toList());
    }

    /**
     * Returns the type and fills in the content of the file. A token login without a readable file is none.
     *
     * @param root real path of the package directory
     * @param value field {@code credentials} of the manifest
     * @param content receives the content of the credentials file
     * @return one of the {@code CREDENTIALS_} constants of {@link McpPackage}
     */
    private static String credentials(Path root, Object value, Map<String, Object> content) {
        if (!(value instanceof Map<?, ?> credentials)) {
            return McpPackage.CREDENTIALS_NONE;
        }
        String type = McpServerDefinition.text(credentials.get("type"));
        if (!CREDENTIAL_TYPES.contains(type)) {
            return McpPackage.CREDENTIALS_NONE;
        }
        if (McpPackage.CREDENTIALS_TOKEN.equals(type)) {
            try {
                content.putAll(json(declared(root, credentials.get("file"), "credentials.file", false),
                        "credentials.file"));
            } catch (InvalidPackageException e) {
                log.warn("Credentials of a connector package ignored, package={} reason={}", root.getFileName(),
                        e.getMessage());
                return McpPackage.CREDENTIALS_NONE;
            }
        }
        return type;
    }

    private static Optional<Path> icon(Path root, Object value) {
        if (value == null) {
            return Optional.empty();
        }
        try {
            Path icon = declared(root, value, "icon", false);
            return Optional.of(icon).filter(file -> file.toString().toLowerCase(Locale.ROOT).endsWith(".png"));
        } catch (InvalidPackageException e) {
            log.warn("Icon of a connector package ignored, package={} reason={}", root.getFileName(), e.getMessage());
            return Optional.empty();
        }
    }

    private static List<Path> skills(Path root, Object value) {
        List<Path> result = new ArrayList<>();
        for (Object skill : value instanceof List<?> declared ? declared : List.of()) {
            try {
                Path directory = declared(root, skill instanceof Map<?, ?> entry ? entry.get("dir") : null,
                        "skills[].dir", true);
                if (containsSkill(directory)) {
                    result.add(directory);
                }
            } catch (InvalidPackageException e) {
                log.warn("Skill of a connector package ignored, package={} reason={}", root.getFileName(),
                        e.getMessage());
            }
        }
        return result;
    }

    private static boolean containsSkill(Path directory) {
        try (Stream<Path> files = Files.walk(directory)) {
            return files.anyMatch(file -> file.endsWith("SKILL.md") && Files.isRegularFile(file));
        } catch (IOException | UncheckedIOException e) {
            // Unreadable, or removed while it was searched.
            return false;
        }
    }

    /**
     * Resolves a path of the manifest. Neither it nor a directory on the way may be a link or leave the package.
     *
     * @param root real path of the package directory
     * @param value path as the manifest gives it
     * @param field name of the field, for the message of a failure
     * @param isDirectory whether a directory is expected and not a file
     * @return the existing file or directory inside the package
     * @throws InvalidPackageException when the path is missing, leaves the package, is a link or names nothing suitable
     */
    private static Path declared(Path root, Object value, String field, boolean isDirectory)
            throws InvalidPackageException {
        String text = McpServerDefinition.text(value);
        if (!(value instanceof String) || text.isEmpty()) {
            throw new InvalidPackageException("manifest field " + field + " must be a non-empty relative path");
        }
        Path relative;
        try {
            relative = Path.of(text);
        } catch (InvalidPathException e) {
            throw new InvalidPackageException("manifest field " + field + " is not a path");
        }
        Path result = root;
        for (Path part : relative) {
            if (relative.isAbsolute() || "..".equals(part.toString())) {
                throw new InvalidPackageException("manifest field " + field + " must stay inside the package");
            }
            result = result.resolve(part);
            if (Files.isSymbolicLink(result)) {
                throw new InvalidPackageException("manifest field " + field + " must not reference a symbolic link");
            }
        }
        result = result.normalize();
        if (isDirectory ? !Files.isDirectory(result, LinkOption.NOFOLLOW_LINKS)
                : !Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS)) {
            throw new InvalidPackageException("manifest field " + field + " must reference an existing "
                    + (isDirectory ? "directory" : "file"));
        }
        return result;
    }

    private static Map<String, Object> json(Path file, String field) throws InvalidPackageException {
        Map<String, Object> result;
        try {
            result = MAPPER.readValue(Files.readAllBytes(file), MAP_TYPE);
        } catch (IOException e) {
            throw new InvalidPackageException(field + " is missing or not a JSON object");
        }
        if (result == null) {
            throw new InvalidPackageException(field + " must contain a JSON object");
        }
        return result;
    }

    private static String textOr(Object value, String fallback) {
        return value instanceof String text && !text.isBlank() ? text.strip() : fallback;
    }

    /** A package that does not satisfy the contract. The message is fit for the user. */
    static final class InvalidPackageException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidPackageException(String message) {
            super(message);
        }
    }
}
