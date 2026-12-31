/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Covers the arguments, the search and the environment of connector programs, and the forms of their description.
 *
 * @since 2026-12-28
 */
class McpCliCommandTest {
    @TempDir
    private Path directory;

    @Test
    void split_quotesAndEscapes_areThoseOfPython() {
        // The expected values are those of shlex.split.
        assertThat(McpCliCommand.split("npm install -g  @x/cli@1.0.9")).containsExactly("npm", "install", "-g",
                "@x/cli@1.0.9");
        assertThat(McpCliCommand.split("node --eval \"f('a', \\\"b\\\\c\\\")\" version")).containsExactly("node",
                "--eval", "f('a', \"b\\c\")", "version");
        assertThat(McpCliCommand.split("a '' \"\" 'x\\y' \"x\\y\" x\\ y p\"q\"'r'")).containsExactly("a", "", "",
                "x\\y", "x\\y", "x y", "pqr");
        assertThat(McpCliCommand.split("rm -rf \"$HOME/.config/x\" | tee > f #c")).containsExactly("rm", "-rf",
                "$HOME/.config/x", "|", "tee", ">", "f", "#c");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "sh x", "BASH x", "/bin/sh x", "cmd /c x", "/bin/zsh -c x",
        "a 'b", "a \"b", "a\\"})
    void split_shellOrIncomplete_isRefused(String command) {
        assertThatThrownBy(() -> McpCliCommand.split(command)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolve_bareName_isSearchedInThePathOfTheProgram() throws IOException {
        assumeTrue(!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "POSIX PATH entries have no drive letters");
        Path first = Files.createDirectory(directory.resolve("first"));
        Path second = Files.createDirectory(directory.resolve("second"));
        Files.createDirectory(first.resolve("tool"));
        Path tool = executable(second.resolve("tool"));
        Map<String, String> environment = Map.of("PATH", first + ":relative::" + second);

        assertThat(McpCliCommand.resolve(List.of("tool", "x"), environment, false)).containsExactly(tool.toString(),
                "x");
        assertThat(McpCliCommand.resolve(List.of("./tool"), environment, false)).containsExactly("./tool");
        assertThatThrownBy(() -> McpCliCommand.resolve(List.of("other"), environment, false))
                .isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(() -> McpCliCommand.resolve(List.of("tool"), Map.of(), false))
                .isInstanceOf(NoSuchFileException.class);
    }

    @Test
    void resolve_onWindows_addsTheSuffixes() throws IOException {
        Path npm = executable(directory.resolve("npm.CMD"));
        Map<String, String> environment = Map.of("PATH", directory.toString(), "PATHEXT", ".EXE;.CMD");

        assertThat(McpCliCommand.resolve(List.of("npm"), environment, true)).containsExactly(npm.toString());
        assertThat(McpCliCommand.resolve(List.of("npm.CMD"), environment, true)).containsExactly(npm.toString());
    }

    @Test
    void environment_ofServer_isReducedToWhatProgramsNeed() {
        Map<String, String> server = Map.of("PATH", "/bin", "HOME", "/home/u", "LC_ALL", "C", "https_proxy", "http://p",
                "npm_config_registry", "http://r", "NPM_CONFIG__AUTH", "secret", "OPENAI_API_KEY", "secret",
                "JIUWENSWARM_LINK_SECRET", "secret", "NODE_OPTIONS", "--require=x");

        Map<String, String> result = McpCliCommand.environment(server, Path.of("/data/agent/workspace/mcp"),
                Map.of("GITCODE_TOKEN", "t", "BAD=NAME", "x", "NUL", "a\0b"), false);

        assertThat(result).containsExactlyInAnyOrderEntriesOf(Map.of("PATH", "/bin:/home/u/.local/bin", "HOME",
                "/home/u", "LC_ALL", "C", "https_proxy", "http://p", "npm_config_registry", "http://r",
                "JIUWENSWARM_DATA_DIR", Path.of("/data").toAbsolutePath().toString(), "GITCODE_TOKEN", "t"));
    }

    @Test
    void environment_otherLayoutOrWindows_hasNoDataDirectoryAndAnyCase() {
        Map<String, String> result = McpCliCommand.environment(Map.of("Path", "C:\\x", "SystemRoot", "C:\\Windows"),
                Path.of("/tenant/mcp"), Map.of(), true);

        assertThat(result).hasSize(2).containsEntry("Path", "C:\\x");
        assertThat(result.get("PATH")).isEqualTo("C:\\x");
    }

    @Test
    void manifest_withSteps_isReadForThePlatform() {
        McpCliManifest manifest = McpCliManifest.of(Map.of(
                "runtime", Map.of("type", "node"),
                "init", Map.of("darwin", "npm i x@{version}", "win32", "npm i w@{version}"),
                "versionCheck", Map.of("command", Map.of("darwin", "x --version"), "minVersion", "1.0.94"),
                "auth", List.of(Map.of("command", Map.of("darwin", "x init"), "skipIf", Map.of("darwin", "x show"),
                        "authWaitForExit", true, "authUrlDomain", "open.example"),
                        Map.of("command", Map.of("darwin", "x login")), "wrong"),
                "status", Map.of("darwin", "x status"),
                "statusMatchJson", Map.of("identity", "user")), "darwin");

        assertThat(manifest.runtime()).isEqualTo("node");
        assertThat(manifest.installCommand()).isEqualTo("npm i x@1.0.94");
        assertThat(manifest.versionCommand()).isEqualTo("x --version");
        assertThat(manifest.steps()).containsExactly(new McpCliManifest.Step("x init", "x show", "open.example", true),
                new McpCliManifest.Step("x login", "", "", false));
        assertThat(manifest.statusFields()).isEqualTo(Map.of("identity", "user"));
        assertThat(manifest.logoutCommand()).isEmpty();
    }

    @Test
    void manifest_withOneStep_takesTheSettingsOfTheFile() {
        McpCliManifest manifest = McpCliManifest.of(Map.of(
                "auth", Map.of("darwin", "d login", "linux", "l login"),
                "status", "x status", "statusMatch", "Logged in",
                "authUrlDomain", "login.example", "authWaitForExit", true, "authSuppressBrowser", true), "win32");

        assertThat(manifest.steps()).containsExactly(new McpCliManifest.Step("l login", "", "login.example", true));
        assertThat(manifest.statusCommand()).isEqualTo("x status");
        assertThat(manifest.statusPattern()).isEqualTo("Logged in");
        assertThat(manifest.isBrowserOpenedByProgram()).isTrue();
    }

    @Test
    void manifest_ofWrongForm_isEmpty() {
        McpCliManifest manifest = McpCliManifest.of(Map.of("auth", List.of(), "init", 3, "versionCheck", "x",
                "status", List.of()), "linux");

        assertThat(manifest).isEqualTo(new McpCliManifest("", "", "", "", List.of(), "", "", "", Map.of(), false));
        assertThat(McpCliManifest.platform("Mac OS X")).isEqualTo("darwin");
        assertThat(McpCliManifest.platform("Windows 11")).isEqualTo("win32");
        assertThat(McpCliManifest.platform("Linux")).isEqualTo("linux");
    }

    private static Path executable(Path file) throws IOException {
        Files.writeString(file, "");
        assertThat(file.toFile().setExecutable(true)).isTrue();
        return file;
    }
}
