/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.service.adapters.agentcore.harness.rails.HarnessPermissionRail;
import com.openjiuwen.service.server.session.SessionPaths;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for the files behind the three permission layers: where they are read from, when they are read
 * again, and what is written back to them.
 */
class PermissionLayersTest {
    @TempDir
    Path root;

    private Path configDir;
    private Path configFile;

    /** Layers without a base: what the files hold is the whole policy, so the file rules can be tested alone. */
    private PermissionLayers layers;

    @BeforeEach
    void createLayers() throws IOException {
        configDir = Files.createDirectories(root.resolve("config"));
        configFile = configDir.resolve("config.yaml");
        SessionPaths paths = SessionPaths.personal(root.resolve("data"));
        Files.createDirectories(paths.sessionsRoot());
        layers = new PermissionLayers(paths, configFile, Map.of());
    }

    @Test
    void withoutAnyFileTheEffectivePolicyIsOffAndEmpty() {
        Map<String, Object> effective = layers.effective("session-1");

        assertEquals(false, effective.get("enabled"));
        assertTrue("{}".equals(effective.get("tools").toString()), "tools: " + effective.get("tools"));
    }

    @Test
    void withoutAConfigurationSectionTheGlobalLayerIsTheBasePolicy() throws IOException {
        write(configFile, "models:\n  defaults: []\n");
        SessionPaths paths = SessionPaths.personal(root.resolve("data"));
        PermissionLayers overBase = new PermissionLayers(paths, configFile);

        Map<String, Object> effective = overBase.effective("session-1");

        // The gateway's configuration file has no permission section; the shell rules of the built-in policy
        // are what keeps the shell tool behind an approval on such an installation.
        assertEquals(true, effective.get("enabled"));
        assertEquals("ask", PermissionCompose.levelOf(effective, HarnessPermissionRail.COMMAND_TOOL));
        assertTrue(effective.get("rules") instanceof List<?> rules && !rules.isEmpty(), "the shell rules stay");
    }

    @Test
    void aConfigurationSectionWinsOverTheBasePolicyForTheKeysItNames() throws IOException {
        write(configFile, "permissions:\n  enabled: false\n  defaults:\n    \"*\": ask\n  tools:\n    bash: deny\n"
                + "    email: ask\n");
        SessionPaths paths = SessionPaths.personal(root.resolve("data"));
        PermissionLayers overBase = new PermissionLayers(paths, configFile);

        Map<String, Object> global = overBase.global();

        // The switch the Web UI writes when the user picks full access is applied without a restart.
        assertEquals(false, global.get("enabled"));
        assertEquals("deny", PermissionCompose.levelOf(global, "bash"), "a tool level of the section wins");
        assertEquals("ask", PermissionCompose.levelOf(global, "email"), "a tool the section adds is kept");
        assertEquals("allow", PermissionCompose.levelOf(global, "read_file"), "a tool of the base stays");
        assertEquals("ask", section(global, "defaults").get("*"), "defaults of the section win");
        assertTrue(global.get("rules") instanceof List<?> rules && !rules.isEmpty(), "the base rules stay");
    }

    @Test
    void aRuleOfTheSectionReplacesTheBaseRuleOfTheSameId() throws IOException {
        write(configFile, "permissions:\n  rules:\n    - id: shell_allow_dir\n      tools: [bash]\n"
                + "      pattern: \"dir *\"\n      severity: HIGH\n");
        SessionPaths paths = SessionPaths.personal(root.resolve("data"));
        Map<String, Object> global = new PermissionLayers(paths, configFile).global();

        List<?> rules = (List<?>) global.get("rules");
        long sameId = rules.stream().filter(rule -> rule instanceof Map<?, ?> map
                && "shell_allow_dir".equals(map.get("id"))).count();
        assertEquals(1L, sameId, "the rule is replaced, not duplicated");
        assertTrue(rules.stream().anyMatch(rule -> rule instanceof Map<?, ?> map && "HIGH".equals(map.get("severity"))),
                "the severity of the section is the one in force");
        assertTrue(rules.size() > 1, "the other base rules stay");
    }

    @Test
    void theGlobalLayerIsThePermissionsSectionOfTheConfigurationFile() throws IOException {
        write(configFile, "models:\n  defaults: []\npermissions:\n  enabled: true\n  tools:\n    bash: ask\n");

        assertEquals(true, layers.effective(null).get("enabled"));
        assertEquals("ask", PermissionCompose.levelOf(layers.effective(null), "bash"));
        assertEquals("ask", PermissionCompose.levelOf(layers.global(), "bash"));
    }

    @Test
    void theUserLayerIsReadFromTheFileBesideTheConfiguration() throws IOException {
        write(configFile, "permissions:\n  enabled: true\n  tools:\n    bash: ask\n");
        write(configDir.resolve("user_permissions.yaml"), "tools:\n  bash: allow\n");

        assertEquals("allow", PermissionCompose.levelOf(layers.effective("any"), "bash"));
    }

    @Test
    void theSessionLayerIsReadFromTheSessionDirectory() throws IOException {
        write(configFile, "permissions:\n  enabled: true\n  tools:\n    bash: ask\n    email: allow\n");
        Path directory = Files.createDirectories(root.resolve("data/agent/sessions-java/session-1"));
        write(directory.resolve("session_permissions.yaml"), "allow_tools:\n  - bash\nask_tools:\n  - email\n");

        Map<String, Object> effective = layers.effective("session-1");
        assertEquals("allow", PermissionCompose.levelOf(effective, "bash"), "a session allow is applied");
        assertEquals("allow", PermissionCompose.levelOf(effective, "email"), "a session ask cannot tighten");
        assertEquals("ask", PermissionCompose.levelOf(layers.effective("session-2"), "bash"),
                "another session is not affected");
    }

    @Test
    void aLayerFileIsReadAgainAfterItChanged() throws IOException {
        write(configDir.resolve("user_permissions.yaml"), "tools:\n  bash: deny\n");
        assertEquals("deny", PermissionCompose.levelOf(layers.effective("s"), "bash"));

        // Hot update: a change made by hand, or by the other kernel, is seen without a restart. The stamp is the
        // modification time and the size; a different size is enough to tell the files apart.
        write(configDir.resolve("user_permissions.yaml"), "tools:\n  bash: allow\n  email: allow\n");

        assertEquals("allow", PermissionCompose.levelOf(layers.effective("s"), "bash"));
    }

    @Test
    void anUnreadableLayerFileCountsAsEmpty() throws IOException {
        write(configFile, "permissions:\n  enabled: true\n  tools:\n    bash: ask\n");
        write(configDir.resolve("user_permissions.yaml"), "tools: [unclosed\n  - broken: {\n");

        Map<String, Object> effective = layers.effective("s");

        assertEquals("ask", PermissionCompose.levelOf(effective, "bash"));
    }

    @Test
    void aDocumentMayWrapItsKeysInAPermissionsSection() throws IOException {
        write(configDir.resolve("user_permissions.yaml"), "permissions:\n  tools:\n    bash: deny\n");

        assertEquals("deny", PermissionCompose.levelOf(layers.effective("s"), "bash"));
    }

    @Test
    void savingTheUserLayerWritesAFileTheReferenceImplementationReads() throws IOException {
        layers.saveUser(Map.of("allow_tools", List.of("bash")));

        String text = Files.readString(configDir.resolve("user_permissions.yaml"));
        assertTrue(text.contains("allow_tools"), text);
        assertEquals("allow", PermissionCompose.levelOf(layers.effective("s"), "bash"));
    }

    @Test
    void savingASessionLayerCreatesTheSessionDirectory() throws IOException {
        layers.saveSession("session-new", Map.of("allow_tools", List.of("bash")));

        Path file = root.resolve("data/agent/sessions-java/session-new/session_permissions.yaml");
        assertTrue(Files.isRegularFile(file), "missing " + file);
        assertEquals("allow", PermissionCompose.levelOf(layers.effective("session-new"), "bash"));
    }

    @Test
    void aSessionIdThatWouldLeaveTheSessionRootIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> layers.sessionFile("../other"));
        assertThrows(IllegalArgumentException.class, () -> layers.sessionFile("a/b"));
        assertThrows(IllegalArgumentException.class, () -> layers.sessionFile(""));
        assertThrows(IllegalArgumentException.class, () -> layers.sessionFile(null));
    }

    @Test
    void mergingAUserOverlayDropsTheComposedOnlyKeysAndTheLists() throws IOException {
        write(configDir.resolve("user_permissions.yaml"), "enabled: true\ntools:\n  bash: deny\nallow_tools:\n  - old\n"
                + "net_guard:\n  enabled: false\nfile_guard:\n  enabled: true\n  paths:\n    - path: /old\n");

        layers.mergeUserOverlay(Map.of("allow_tools", List.of("bash")));

        Map<String, Object> stored = layers.user();
        assertEquals(List.of("bash"), stored.get("allow_tools"));
        assertFalse(stored.containsKey("enabled"), "the switch is never stored in an overlay");
        assertFalse(stored.containsKey("tools"), "the tools map is never stored in an overlay");
        assertFalse(stored.containsKey("net_guard"), "net_guard is composed only");
        assertEquals(true, section(stored, "file_guard").get("enabled"), "the other file guard keys are kept");
        assertFalse(section(stored, "file_guard").containsKey("paths"), "the paths are replaced by the overlay's");
    }

    @Test
    void mergingASessionOverlayNeverStoresAskOrDenyListsOrTheSwitch() throws IOException {
        write(root.resolve("data/agent/sessions-java/session-1/session_permissions.yaml"),
                "allow_tools:\n  - old\n");

        Map<String, Object> overlay = new LinkedHashMap<>();
        overlay.put("allow_tools", List.of("bash"));
        overlay.put("ask_tools", List.of("email"));
        overlay.put("deny_tools", List.of("x"));
        overlay.put("enabled", false);
        layers.mergeSessionOverlay("session-1", overlay);

        Map<String, Object> stored = layers.session("session-1");
        assertEquals(List.of("bash"), stored.get("allow_tools"));
        assertFalse(stored.containsKey("ask_tools"));
        assertFalse(stored.containsKey("deny_tools"));
        assertFalse(stored.containsKey("enabled"));
    }

    @Test
    void settingAToolLevelKeepsTheToolInExactlyOneList() {
        Map<String, Object> layer = new LinkedHashMap<>();
        layer.put("allow_tools", List.of("bash", "email"));
        layer.put("tools", Map.of("bash", "allow"));

        // Setting a level takes the tool out of every list and appends it to the chosen one, the way the
        // reference implementation does, so a tool that stays at its level moves to the end of its list.
        assertFalse(PermissionLayers.setToolLevel(layer, "bash", "allow"), "the allow entry stays");
        assertEquals(List.of("email", "bash"), layer.get("allow_tools"));

        assertTrue(PermissionLayers.setToolLevel(layer, "bash", "ask"), "the allow entry is removed");
        assertEquals(List.of("email"), layer.get("allow_tools"));
        assertEquals(List.of("bash"), layer.get("ask_tools"));
        assertFalse(layer.containsKey("tools"), "the tools map is emptied and removed");

        PermissionLayers.setToolLevel(layer, "bash", "deny");
        assertEquals(List.of("bash"), layer.get("deny_tools"));
        assertFalse(layer.containsKey("ask_tools"), "the tool is in one list only");
    }

    @Test
    void droppingASessionAllowRemovesTheToolFromTheListAndTheMap() {
        Map<String, Object> layer = new LinkedHashMap<>();
        layer.put("allow_tools", List.of("bash", "email"));
        layer.put("tools", Map.of("bash", "allow", "email", "allow", "other", "ask"));

        assertTrue(PermissionLayers.dropSessionAllow(layer, "bash"));
        assertEquals(List.of("email"), layer.get("allow_tools"));
        assertEquals(Map.of("email", "allow", "other", "ask"), layer.get("tools"));

        assertFalse(PermissionLayers.dropSessionAllow(layer, "missing"), "nothing to drop");
        assertFalse(PermissionLayers.dropSessionAllow(layer, "other"), "an ask entry is not a remembered allow");
    }

    @Test
    void droppingSessionAllowsTouchesOnlyTheSessionsThatRememberTheTool() throws IOException {
        write(root.resolve("data/agent/sessions-java/session-1/session_permissions.yaml"), "allow_tools:\n  - bash\n");
        write(root.resolve("data/agent/sessions-java/session-2/session_permissions.yaml"), "allow_tools:\n  - email\n");
        Files.createDirectories(root.resolve("data/agent/sessions-java/session-3"));

        List<String> changed = layers.dropSessionAllows("bash");

        assertEquals(List.of("session-1"), changed);
        assertFalse(layers.session("session-1").containsKey("allow_tools"));
        assertEquals(List.of("email"), layers.session("session-2").get("allow_tools"));
    }

    @Test
    void anOverlayIsWhatTheComposedPolicyHoldsBeyondTheLowerLayers() throws IOException {
        write(configFile, "permissions:\n  enabled: true\n  tools:\n    bash: ask\n    read_file: allow\n");
        Map<String, Object> effective = layers.effective("s");
        effective.put("tools", Map.of("bash", "allow", "read_file", "allow", "email", "ask"));

        Map<String, Object> overlay = layers.overlayFromEffective(effective, false);

        assertEquals(List.of("bash"), overlay.get("allow_tools"), "a global allow is not the overlay's doing");
        assertEquals(List.of("email"), overlay.get("ask_tools"));
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> layer, String key) {
        return (Map<String, Object>) layer.get(key);
    }
}
