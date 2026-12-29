/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Covers the manifest contract: wrong display data is replaced, a wrong integration refuses the package.
 *
 * @since 2026-12-28
 */
class McpPackagesTest {
    @TempDir
    private Path directory;

    @Test
    void read_completePackage_returnsEveryDeclaredPart() throws Exception {
        McpPackage item = McpPackages.read(PackageFiles.stdio(directory.resolve("amap")), "hub");

        assertThat(item.id()).isEqualTo("amap");
        assertThat(item.name()).isEqualTo("Maps");
        assertThat(item.integration()).containsEntry("command", "npx");
        assertThat(item.credentialsType()).isEqualTo("token");
        assertThat(item.credentials()).containsKey("MAP_KEY");
        assertThat(item.icon()).hasFileName("icon.png");
        assertThat(item.skillDirectories()).singleElement().satisfies(skills ->
                assertThat(skills).hasFileName("skills"));
    }

    @Test
    void read_wrongDisplayData_isReplaced() throws Exception {
        Path root = PackageFiles.manifest(directory.resolve("pack"), Map.of("integration", Map.of("type", "skill-only"),
                "id", "other", "icon", "../x.png", "skills", List.of("x", Map.of("dir", "none")), "credentials",
                Map.of("type", "token", "file", "missing.json")));

        McpPackage item = McpPackages.read(root, "local");

        assertThat(item.id()).isEqualTo("pack");
        assertThat(item.name()).isEqualTo("pack");
        assertThat(item.icon()).isNull();
        assertThat(item.skillDirectories()).isEmpty();
        assertThat(item.credentialsType()).isEqualTo("none");
    }

    @Test
    void read_skillsThatCannotBeSearched_areLeftOut() throws Exception {
        Path root = PackageFiles.manifest(directory.resolve("pack"), Map.of("integration",
                Map.of("type", "skill-only"), "skills", List.of(Map.of("dir", "skills"))));
        Path closed = Files.createDirectories(root.resolve("skills/closed"));
        assumeTrue(Files.getFileStore(closed).supportsFileAttributeView("posix"),
                "POSIX permissions are required");
        Files.setPosixFilePermissions(closed, Set.of());
        try {
            assertThat(McpPackages.read(root, "hub").skillDirectories()).isEmpty();
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void read_entrypoint_replacesTheOnePlaceholder() throws Exception {
        Path root = Files.createDirectories(directory.resolve("pack"));
        Files.writeString(root.resolve("run.py"), "");
        Files.writeString(root.resolve("mcp.json"),
                "{\"mcpServers\":{\"a\":{\"command\":\"python\",\"args\":[\"${MCP_PACKAGE_ENTRYPOINT}\"]}}}");
        PackageFiles.manifest(root, Map.of("integration",
                Map.of("type", "stdio-mcp", "file", "mcp.json", "entrypoint", "run.py")));

        assertThat(McpPackages.read(root, "hub").integration().get("args"))
                .isEqualTo(List.of(root.toRealPath().resolve("run.py").toString()));
    }

    @Test
    void read_brokenIntegration_isRefused() throws IOException {
        Path root = Files.createDirectories(directory.resolve("pack"));
        Files.writeString(directory.resolve("secret.json"), "{\"mcpServers\":{\"a\":{\"url\":\"u\"}}}");
        Files.writeString(root.resolve("two.json"), "{\"mcpServers\":{\"a\":{\"url\":\"u\"},\"b\":{\"url\":\"u\"}}}");
        try {
            Files.createSymbolicLink(root.resolve("link.json"), directory.resolve("secret.json"));
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available: " + unsupported.getMessage());
            return;
        }

        assertRefused(root, Map.of("package_type", "plugin"), "package_type must equal mcp");
        assertRefused(root, Map.of("integration", Map.of("type", "x")), "integration.type must be");
        assertRefused(root, Map.of("integration", Map.of("type", "remote-mcp", "file", "../secret.json")),
                "must stay inside");
        assertRefused(root, Map.of("integration", Map.of("type", "remote-mcp", "file", "link.json")), "symbolic link");
        assertRefused(root, Map.of("integration", Map.of("type", "remote-mcp", "file", "two.json")), "exactly one");
        assertRefused(root, Map.of("integration", Map.of("type", "cli", "file", "none.json")), "existing file");
    }

    @Test
    void list_sameIdTwice_takesTheFirstOriginAndSkipsHiddenAndBroken() throws IOException {
        PackageFiles.stdio(directory.resolve("mcp_builtins/amap"));
        PackageFiles.stdio(directory.resolve("mcp_hub/amap"));
        PackageFiles.stdio(directory.resolve("mcp_hub/.staging-1"));
        Files.createDirectories(directory.resolve("mcp_hub/broken"));
        PackageFiles.stdio(directory.resolve("mcp_local/mine"));
        McpPackages packages = new McpPackages(directory);

        assertThat(packages.list()).extracting(item -> item.origin() + "/" + item.id())
                .containsExactly("builtin/amap", "local/mine");
        assertThat(packages.find("amap")).get().extracting(McpPackage::origin).isEqualTo("builtin");
        assertThat(packages.find("../mcp_hub/amap")).isEmpty();
        assertThat(packages.find(".staging-1")).isEmpty();
        assertThat(packages.find("broken")).isEmpty();
    }

    private static void assertRefused(Path root, Map<String, Object> fields, String reason) throws IOException {
        PackageFiles.manifest(root, fields);
        assertThatThrownBy(() -> McpPackages.read(root, "hub"))
                .isInstanceOf(McpPackages.InvalidPackageException.class).hasMessageContaining(reason);
    }
}
