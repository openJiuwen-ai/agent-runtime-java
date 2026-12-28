/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * An installed connector package, read from its {@code manifest.json}.
 *
 * @param root real path of the package directory
 * @param id package id, the name of the directory; the state and the credentials are kept under this name
 * @param origin where the package came from: {@code builtin}, {@code hub} or {@code local}
 * @param version declared version, may be empty
 * @param name declared name
 * @param description declared description, may be empty
 * @param integrationType one of the {@code TYPE_} constants
 * @param integration content of the integration file: the one server of {@code mcpServers} for the types
 *     {@code stdio-mcp} and {@code remote-mcp}, the description of the program for {@code cli}, else empty
 * @param credentialsType one of the {@code CREDENTIALS_} constants
 * @param credentials content of the credentials file, empty when there is none
 * @param icon PNG file, null when there is none
 * @param skillDirectories directories with bundled skills
 * @param manifest the whole manifest
 * @since 2026-12-28
 */
record McpPackage(Path root, String id, String origin, String version, String name, String description,
        String integrationType, Map<String, Object> integration, String credentialsType,
        Map<String, Object> credentials, Path icon, List<Path> skillDirectories, Map<String, Object> manifest) {

    static final String TYPE_STDIO = "stdio-mcp";
    static final String TYPE_REMOTE = "remote-mcp";
    static final String TYPE_CLI = "cli";
    static final String TYPE_SKILLS = "skill-only";

    static final String CREDENTIALS_NONE = "none";
    static final String CREDENTIALS_TOKEN = "token";
    static final String CREDENTIALS_CLI = "cli-oauth";
    static final String CREDENTIALS_OAUTH = "oauth";

    static final String ORIGIN_BUILTIN = "builtin";
    static final String ORIGIN_HUB = "hub";
    static final String ORIGIN_LOCAL = "local";
}
