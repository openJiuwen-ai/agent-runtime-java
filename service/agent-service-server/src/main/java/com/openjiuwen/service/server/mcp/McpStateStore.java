/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * The file {@code <mcp directory>/state.json}: definitions and states of the MCP servers, shared with the Python
 * kernel.
 *
 * <p>The file also holds records of packaged connectors. Every key this class does not know is written back unchanged.
 * A file that cannot be understood is never overwritten.
 *
 * @since 2026-12-23
 */
final class McpStateStore {
    /** Key of a record's connection state. */
    static final String STATE = "state";

    /** Defined, not connected. */
    static final String REGISTERED = "registered";

    /** A connect is running. */
    static final String CONNECTING = "connecting";

    /** Selectable in a conversation. */
    static final String CONNECTED = "connected";

    /** Directory of the packages that come with the product. */
    static final String BUILTIN_PACKAGES = "mcp_builtins";

    private static final String FILE = "state.json";
    private static final String SERVERS = "mcp";
    private static final List<String> PACKAGE_ROOTS = List.of(BUILTIN_PACKAGES, McpPackages.HUB_DIRECTORY,
            McpPackages.LOCAL_DIRECTORY);

    /** Connectors without an MCP server; only a package can define them. */
    private static final Set<String> PACKAGE_ONLY_TYPES = Set.of("cli", "skill-only");

    /** Keys an entry contributes to a record. */
    private static final Set<String> ENTRY_KEYS = Set.of("transport", "url", "headers", "command", "args", "env",
            "timeout_s", "server_id_scope", "cwd");

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    /** Sorted keys and indentation as the Python kernel writes them; exact numbers so that unknown values survive. */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT, SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Path directory;
    private final Path file;

    /**
     * Opens the state of one user. Nothing is read or created yet.
     *
     * @param mcpDirectory MCP directory of the user
     */
    McpStateStore(Path mcpDirectory) {
        this.directory = mcpDirectory.toAbsolutePath().normalize();
        this.file = directory.resolve(FILE);
    }

    /**
     * Reads the servers the user registered.
     *
     * @return name to record, in the order of the file; empty when there is no file
     * @throws McpStorageException when the file cannot be read
     */
    Map<String, Map<String, Object>> customServers() {
        Map<String, Object> servers = serversOf(load());
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        servers.keySet().forEach(name -> custom(servers, name).ifPresent(server -> result.put(name, server)));
        return result;
    }

    /**
     * Reads the records of packaged connectors. A package that is not connected usually has none.
     *
     * @return package id to record, in the order of the file
     * @throws McpStorageException when the file cannot be read
     */
    Map<String, Map<String, Object>> packages() {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        serversOf(load()).forEach((name, record) -> {
            if (record instanceof Map<?, ?> && McpNames.isPathSafe(name) && isPackaged(name)) {
                result.put(name, asRecord(record));
            }
        });
        return result;
    }

    /**
     * Creates or changes the record of a package, as {@code upsert_mcp_record} of the Python kernel does: keys the
     * entry does not name stay.
     *
     * @param servers every record by name, as {@link #update} passes them
     * @param entry entry of the package, with its {@code name}
     * @param state new connection state
     * @param integrationType integration type of the package
     * @param skills names of the installed skills; none leaves the old list
     */
    static void upsert(Map<String, Object> servers, Map<String, Object> entry, String state, String integrationType,
            List<String> skills) {
        String name = String.valueOf(entry.get("name"));
        Map<String, Object> server = new LinkedHashMap<>();
        if (servers.get(name) instanceof Map<?, ?> before) {
            server.putAll(asRecord(before));
        } else {
            server.put("enabled", false);
        }
        entry.forEach((key, value) -> {
            if (ENTRY_KEYS.contains(key)) {
                server.put(key, value);
            }
        });
        server.put(STATE, state);
        server.put("integration_type", integrationType);
        if (!skills.isEmpty()) {
            server.put("skills", skills);
        }
        servers.put(name, server);
    }

    /**
     * Changes the file under the lock of the directory. It is written only when the operation changed something.
     *
     * @param operation receives every record by name, those of packaged connectors included; it changes them in place
     * @param <T> result type
     * @return the result of the operation
     * @throws McpStorageException when the file cannot be read or written; it is then unchanged
     */
    <T> T update(Function<Map<String, Object>, T> operation) {
        ReentrantLock lock = McpFiles.lockOf(directory);
        lock.lock();
        try {
            Map<String, Object> before = load();
            Map<String, Object> after = load();
            T result = operation.apply(serversOf(after));
            if (!after.equals(before)) {
                write(after);
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Finds the record of a server the user registered.
     *
     * @param servers every record by name
     * @param name server name
     * @return the record itself, empty when there is none or it belongs to a packaged connector
     */
    Optional<Map<String, Object>> custom(Map<String, Object> servers, String name) {
        if (!(servers.get(name) instanceof Map<?, ?> raw) || !McpNames.isPathSafe(name) || isPackaged(name)) {
            return Optional.empty();
        }
        Map<String, Object> server = asRecord(raw);
        boolean hasServer = server.get("transport") != null || server.get("url") != null
                || server.get("command") != null;
        return hasServer && !PACKAGE_ONLY_TYPES.contains(String.valueOf(server.get("integration_type")))
                ? Optional.of(server) : Optional.empty();
    }

    /**
     * Tells whether a name belongs to a packaged connector. As in the Python kernel, the directory decides.
     *
     * @param name a name that is safe as a path component
     * @return true when a package of that name is installed
     */
    boolean isPackaged(String name) {
        return PACKAGE_ROOTS.stream().anyMatch(root -> hasPackage(root, name));
    }

    /**
     * Tells whether a name belongs to a connector that comes with the product.
     *
     * @param name a name that is safe as a path component
     * @return true when it does
     */
    boolean isBuiltin(String name) {
        return hasPackage(BUILTIN_PACKAGES, name);
    }

    @SuppressWarnings("unchecked") // Jackson creates every JSON object as Map<String, Object>.
    private static Map<String, Object> asRecord(Object raw) {
        return (Map<String, Object>) raw;
    }

    private boolean hasPackage(String root, String name) {
        try {
            return Files.isDirectory(directory.resolve(root).resolve(name));
        } catch (InvalidPathException e) {
            // Characters this file system does not allow; no directory can have that name.
            return false;
        }
    }

    /**
     * Reads the file and adds the keys every state has. An absent file is an empty state.
     *
     * @return the state of the file with the keys every state has
     */
    private Map<String, Object> load() {
        Map<String, Object> root;
        try {
            root = MAPPER.readValue(Files.readAllBytes(file), MAP_TYPE);
        } catch (NoSuchFileException e) {
            root = new LinkedHashMap<>();
        } catch (JsonProcessingException e) {
            // Not passed on as the cause: its message quotes the file, and definitions can contain literal secrets.
            throw new McpStorageException("The MCP definitions in " + FILE + " are not valid JSON"
                    + (e.getLocation() == null ? "" : " (line " + e.getLocation().getLineNr() + ")"), null);
        } catch (IOException e) {
            throw new McpStorageException("Cannot read the MCP definitions in " + FILE, e);
        }
        if (root == null || root.get(SERVERS) != null && !(root.get(SERVERS) instanceof Map)) {
            throw new McpStorageException("The MCP definitions in " + FILE + " have an unknown structure", null);
        }
        root.putIfAbsent("version", 1);
        root.putIfAbsent(SERVERS, new LinkedHashMap<>());
        root.putIfAbsent("mounts", new LinkedHashMap<>());
        return root;
    }

    /**
     * Returns the live map of records, so that a change to it is a change to the root.
     *
     * @param root the state that holds the records
     * @return the live map of records, so that a change to it is a change to the root
     */
    private static Map<String, Object> serversOf(Map<String, Object> root) {
        @SuppressWarnings("unchecked") // load() accepts nothing but an object here.
        Map<String, Object> servers = (Map<String, Object>) root.get(SERVERS);
        return servers;
    }

    private void write(Map<String, Object> root) {
        try {
            McpFiles.replace(file, MAPPER.writeValueAsBytes(root));
        } catch (IOException e) {
            throw new McpStorageException("Cannot write the MCP definitions to " + FILE, e);
        }
    }
}
