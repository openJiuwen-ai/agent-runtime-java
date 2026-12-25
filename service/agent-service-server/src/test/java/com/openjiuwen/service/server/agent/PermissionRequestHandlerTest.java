/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.session.SessionPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the thirteen permission configuration RPCs: what each answers, and what each write leaves
 * in {@code config.yaml} and in the user layer.
 */
class PermissionRequestHandlerTest {

    @TempDir
    Path root;

    private Path configFile;
    private Path userFile;
    private PermissionLayers layers;
    private PermissionRequestHandler handler;

    @BeforeEach
    void createHandler() throws IOException {
        configFile = Files.writeString(root.resolve("config.yaml"), "models:\n  defaults: []\n",
                StandardCharsets.UTF_8);
        SessionPaths paths = SessionPaths.personal(root.resolve("data"));
        Files.createDirectories(paths.sessionsRoot());
        layers = new PermissionLayers(paths, configFile, Map.of());
        // The user layer is written beside config.yaml.
        userFile = configFile.resolveSibling(PermissionLayers.USER_FILE);
        handler = new PermissionRequestHandler(layers, configFile, false);
    }

    // ---------- tools ----------

    @Test
    void toolsGetComposesTheGlobalAndUserLayers() throws IOException {
        updateGlobal(section -> {
            section.put("tools", Map.of("bash", "ask"));
            return section;
        });
        layers.saveUser(Map.of("allow_tools", List.of("bash"), "ask_tools", List.of(), "deny_tools", List.of()));

        HandlerResult result = handler.getPermissionTools(request("permissions.tools.get", Map.of()));

        assertEquals(Map.of("bash", "allow"), result.getResult().get("tools"));
    }

    @Test
    void toolsSetReplacesTheThreeListsOfTheUserLayer() throws IOException {
        Map<String, Object> submitted = new LinkedHashMap<>();
        submitted.put("bash", "deny");
        submitted.put("email", Map.of("*", "ask"));
        submitted.put("read_file", "allow");
        submitted.put("typo", "sometimes");
        submitted.put(" ", "allow");

        HandlerResult result = handler.setPermissionTools(
                request("permissions.tools.set", Map.of("tools", submitted)));

        assertEquals(true, result.getResult().get("ok"));
        Map<String, Object> user = new Yaml(new LoaderOptions()).load(Files.readString(userFile));
        assertEquals(List.of("bash"), user.get("deny_tools"));
        assertEquals(List.of("email"), user.get("ask_tools"));
        assertEquals(List.of("read_file"), user.get("allow_tools"));
    }

    @Test
    void toolsSetWithoutAnObjectIsABadRequest() {
        HandlerResult result = handler.setPermissionTools(request("permissions.tools.set", Map.of("tools", "bash")));

        assertEquals(E2AConstants.CODE_BAD_REQUEST, result.getCode());
    }

    @Test
    void toolsUpdateMergesOneLevelIntoTheFileAndAnswersTheWholeMap() {
        HandlerResult result = handler.updatePermissionTool(
                request("permissions.tools.update", Map.of("tool", "bash", "level", "ask")));

        assertEquals(Map.of("bash", "ask"), result.getResult().get("tools"));
        assertEquals(Map.of("bash", "ask"), sectionOfTheFile().get("tools"));
    }

    @Test
    void toolsUpdateKeepsTheToolsThatWereAlreadyThere() {
        handler.updatePermissionTool(request("permissions.tools.update", Map.of("tool", "bash", "level", "ask")));

        HandlerResult result = handler.updatePermissionTool(
                request("permissions.tools.update", Map.of("name", "email", "level", Map.of("*", "deny"))));

        assertEquals(Map.of("bash", "ask", "email", "deny"), result.getResult().get("tools"));
    }

    @Test
    void toolsUpdateWithALevelThatIsNotAllowedIsABadRequestAndChangesNothing() {
        HandlerResult result = handler.updatePermissionTool(
                request("permissions.tools.update", Map.of("tool", "bash", "level", "sometimes")));

        assertEquals(E2AConstants.CODE_BAD_REQUEST, result.getCode());
        assertTrue(PermissionSectionWriter.sectionOf(readFile()).isEmpty());
    }

    @Test
    void toolsDeleteRemovesTheToolAndAnswersTheRest() {
        handler.updatePermissionTool(request("permissions.tools.update", Map.of("tool", "bash", "level", "ask")));
        handler.updatePermissionTool(request("permissions.tools.update", Map.of("tool", "email", "level", "deny")));

        HandlerResult result = handler.deletePermissionTool(
                request("permissions.tools.delete", Map.of("tool", "bash")));

        assertEquals(Map.of("email", "deny"), result.getResult().get("tools"));
        assertEquals(E2AConstants.CODE_NOT_FOUND, handler.deletePermissionTool(
                request("permissions.tools.delete", Map.of("tool", "bash"))).getCode());
    }

    @Test
    void toolsUpdateUserAtAskRevokesWhatWasRememberedForTheTool() throws IOException {
        Map<String, Object> override = Map.of("id", "ov_1", "tools", List.of("bash", "email"));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("allow_tools", List.of("bash"));
        user.put("ask_tools", List.of());
        user.put("deny_tools", List.of());
        user.put("approval_overrides", new java.util.ArrayList<>(List.of(override)));
        layers.saveUser(user);
        Path sessionFile = layers.sessionFile("session-1");
        Files.createDirectories(sessionFile.getParent());
        layers.saveSession("session-1", Map.of("allow_tools", List.of("bash")));

        HandlerResult result = handler.updateUserPermissionTool(
                request("permissions.tools.update_user", Map.of("tool", "bash", "level", "ask")));

        Map<String, Object> revoked = cast(result.getResult().get("revoked"));
        assertEquals(1, revoked.get("user_allow"));
        assertEquals(1, revoked.get("session_allow"));
        assertEquals(1, revoked.get("approval_overrides"));
        assertEquals("bash", result.getResult().get("tool"));
        assertEquals("ask", result.getResult().get("level"));
        // The shared override keeps the other tool. The revocation reads the user and session layers
        // only; the permissions section of config.yaml is not touched by this RPC.
        assertEquals(List.of("email"), mapOf(listOf(layers.user().get("approval_overrides")).get(0)).get("tools"));
        assertTrue(sectionOfTheFile().isEmpty());
        // bash was the only remembered tool, so the session no longer has an allow list at all.
        assertFalse(PermissionCompose.namesAtLevel(layers.session("session-1"), "allow").contains("bash"));
    }

    @Test
    void toolsUpdateUserAtAllowKeepsTheRememberedEntries() {
        layers.saveUser(Map.of("allow_tools", List.of(), "ask_tools", List.of("bash"), "deny_tools", List.of()));

        HandlerResult result = handler.updateUserPermissionTool(
                request("permissions.tools.update_user", Map.of("tool", "bash", "level", "allow")));

        Map<String, Object> revoked = cast(result.getResult().get("revoked"));
        assertEquals(0, revoked.get("user_allow"));
        assertEquals(0, revoked.get("approval_overrides"));
        assertEquals(List.of("bash"), layers.user().get("allow_tools"));
    }

    @Test
    void toolsUpdateUserWithoutAToolIsABadRequest() {
        assertEquals(E2AConstants.CODE_BAD_REQUEST, handler.updateUserPermissionTool(
                request("permissions.tools.update_user", Map.of("level", "ask"))).getCode());
    }

    // ---------- rules ----------

    @Test
    void rulesCreateStoresTheRuleWithAGeneratedIdAndAnswersIt() {
        Map<String, Object> submitted = new LinkedHashMap<>();
        submitted.put("tools", "bash");
        submitted.put("pattern", "rm -rf");
        submitted.put("severity", "high");
        submitted.put("action", "ASK");
        submitted.put("layer", "builtin");

        HandlerResult result = handler.createPermissionRule(
                request("permissions.rules.create", Map.of("rule", submitted)));

        Map<?, ?> stored = cast(result.getResult().get("rule"));
        assertTrue(String.valueOf(stored.get("id")).startsWith("ui_rule_"), String.valueOf(stored.get("id")));
        assertEquals(List.of("bash"), stored.get("tools"));
        assertEquals("HIGH", stored.get("severity"));
        assertEquals("ask", stored.get("action"));
        assertFalse(stored.containsKey("layer"), "only the mutable keys are stored");
        assertEquals(List.of(stored), sectionOfTheFile().get("rules"));
    }

    @Test
    void rulesCreateWithoutToolsAndPatternIsABadRequest() {
        HandlerResult result = handler.createPermissionRule(
                request("permissions.rules.create", Map.of("rule", Map.of("pattern", "x"))));

        assertEquals(E2AConstants.CODE_BAD_REQUEST, result.getCode());
    }

    @Test
    void rulesCreateWithAnIdThatExistsIsABadRequest() {
        handler.createPermissionRule(request("permissions.rules.create",
                Map.of("rule", Map.of("id", "r1", "tools", List.of("bash"), "pattern", "a"))));

        HandlerResult result = handler.createPermissionRule(request("permissions.rules.create",
                Map.of("rule", Map.of("id", "r1", "tools", List.of("bash"), "pattern", "b"))));

        assertEquals(E2AConstants.CODE_BAD_REQUEST, result.getCode());
    }

    @Test
    void rulesUpdateMergesThePatchAndANullRemovesAKey() {
        Map<String, Object> original = new LinkedHashMap<>();
        original.put("id", "r1");
        original.put("tools", List.of("bash"));
        original.put("pattern", "a");
        original.put("description", "old");
        handler.createPermissionRule(request("permissions.rules.create", Map.of("rule", original)));

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("description", null);
        patch.put("severity", "low");
        patch.put("id", "other");
        HandlerResult result = handler.updatePermissionRule(
                request("permissions.rules.update", Map.of("id", "r1", "patch", patch)));

        Map<?, ?> merged = cast(result.getResult().get("rule"));
        assertEquals("r1", merged.get("id"), "the id of a rule cannot be patched");
        assertEquals("LOW", merged.get("severity"));
        assertFalse(merged.containsKey("description"));
        assertEquals(List.of(merged), sectionOfTheFile().get("rules"));
    }

    @Test
    void rulesUpdateOfAnUnknownRuleIsNotFound() {
        HandlerResult result = handler.updatePermissionRule(request("permissions.rules.update",
                Map.of("id", "missing", "patch", Map.of("description", "x"))));

        assertEquals(E2AConstants.CODE_NOT_FOUND, result.getCode());
    }

    @Test
    void rulesDeleteRemovesTheRuleAndAnswersNotFoundTheSecondTime() {
        handler.createPermissionRule(request("permissions.rules.create",
                Map.of("rule", Map.of("id", "r1", "tools", List.of("bash"), "pattern", "a"))));

        assertEquals(true, handler.deletePermissionRule(
                request("permissions.rules.delete", Map.of("id", "r1"))).getResult().get("ok"));
        assertEquals(E2AConstants.CODE_NOT_FOUND, handler.deletePermissionRule(
                request("permissions.rules.delete", Map.of("id", "r1"))).getCode());
        assertEquals(List.of(), sectionOfTheFile().get("rules"));
    }

    @Test
    void rulesGetAnswersTheRulesOfTheFile() {
        handler.createPermissionRule(request("permissions.rules.create",
                Map.of("rule", Map.of("id", "r1", "tools", List.of("bash"), "pattern", "a"))));

        HandlerResult result = handler.getPermissionRules(request("permissions.rules.get", Map.of()));

        List<?> rules = cast(result.getResult().get("rules"));
        assertEquals(1, rules.size());
    }

    // ---------- approval overrides ----------

    @Test
    void approvalOverridesDeleteRemovesTheOverrideOfTheId() {
        Map<String, Object> first = new LinkedHashMap<>(Map.of("id", "ov_1", "tools", List.of("bash")));
        Map<String, Object> second = new LinkedHashMap<>(Map.of("id", "ov_2", "tools", List.of("email")));
        updateGlobal(section -> {
            section.put("approval_overrides", new java.util.ArrayList<>(List.of(first, second)));
            return section;
        });

        HandlerResult listed = handler.getApprovalOverrides(request("permissions.approval_overrides.get", Map.of()));
        assertEquals(2, listOf(listed.getResult().get("approval_overrides")).size());

        assertEquals(true, handler.deleteApprovalOverride(
                request("permissions.approval_overrides.delete", Map.of("id", "ov_1"))).getResult().get("ok"));
        List<?> left = cast(sectionOfTheFile().get("approval_overrides"));
        assertEquals(1, left.size());
        assertEquals("ov_2", mapOf(listOf(sectionOfTheFile().get("approval_overrides")).get(0)).get("id"));
        assertEquals(E2AConstants.CODE_NOT_FOUND, handler.deleteApprovalOverride(
                request("permissions.approval_overrides.delete", Map.of("id", "ov_1"))).getCode());
    }

    // ---------- policy ----------

    @Test
    void policyGetAnswersTheWritablePartsAndEmptyFloors() {
        updateGlobal(section -> {
            section.put("tools", Map.of("bash", "ask"));
            section.put("file_guard", Map.of("enabled", true, "defaults", Map.of("read", "allow", "write", "ask",
                    "exec", "ask"), "paths", List.of()));
            return section;
        });

        HandlerResult result = handler.getPermissionPolicy(request("permissions.policy.get", Map.of()));

        Map<String, Object> policy = result.getResult();
        assertEquals(Map.of("bash", "ask"), policy.get("tools"));
        assertEquals(List.of(), policy.get("builtin_rules"));
        assertEquals(List.of(), policy.get("builtin_paths"));
        assertEquals(Map.of(), policy.get("builtin_urls"));
        Map<?, ?> fileGuard = cast(policy.get("file_guard"));
        assertEquals(true, fileGuard.get("enabled"));
        assertEquals(Map.of("read", "allow", "write", "ask", "exec", "ask"), fileGuard.get("defaults"));
        assertEquals(false, mapOf(policy.get("net_guard")).get("enabled"), "no net_guard in the section");
    }

    @Test
    void policyGetIgnoresTheRoutingIdentityOfTheGateway() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("user_id", "u1");
        params.put("session_id", "s1");

        HandlerResult result = handler.getPermissionPolicy(request("permissions.policy.get", params));

        assertTrue(result.isSuccess(), String.valueOf(result.getMessage()));
    }

    @Test
    void policyGetWithABusinessFieldIsInvalidParams() {
        HandlerResult result = handler.getPermissionPolicy(
                request("permissions.policy.get", Map.of("tools", Map.of())));

        assertEquals(PermissionRequestHandler.CODE_INVALID_PARAMS, result.getCode());
    }

    @Test
    void policySetWritesTheSubmittedSectionsAndAnswersTheView() {
        Map<String, Object> netGuard = new LinkedHashMap<>();
        netGuard.put("enabled", true);
        netGuard.put("urls", Map.of("*.example.com", "deny"));
        Map<String, Object> path = new LinkedHashMap<>();
        path.put("path", "C:/Users");
        path.put("match", "prefix");
        path.put("read", "allow");
        path.put("write", "ask");
        Map<String, Object> fileGuard = new LinkedHashMap<>();
        fileGuard.put("enabled", true);
        fileGuard.put("paths", List.of(path));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("tools", Map.of("bash", "ask"));
        params.put("defaults", Map.of("*", "ask"));
        params.put("rules", List.of(Map.of("id", "r1", "tools", List.of("bash"), "pattern", "a",
                "action", "deny")));
        params.put("file_guard", fileGuard);
        params.put("net_guard", netGuard);

        HandlerResult result = handler.setPermissionPolicy(request("permissions.policy.set", params));

        assertTrue(result.isSuccess(), String.valueOf(result.getMessage()));
        Map<String, Object> section = sectionOfTheFile();
        assertEquals(Map.of("bash", "ask"), section.get("tools"));
        assertEquals(List.of("r1"), listOf(section.get("rules")).stream().map(r -> mapOf(r).get("id")).toList());
        Map<?, ?> storedGuard = cast(section.get("file_guard"));
        assertEquals(true, storedGuard.get("enabled"));
        // The request named no defaults, so the guard starts from the built-in default axes: ask on all three.
        assertEquals(Map.of("read", "ask", "write", "ask", "exec", "ask"), storedGuard.get("defaults"));
        assertEquals("allow", mapOf(section.get("net_guard")).get("defaults"), "a missing default allows");
        Map<?, ?> view = cast(result.getResult().get("file_guard"));
        assertEquals(1, listOf(mapOf(result.getResult().get("file_guard")).get("paths")).size());
    }

    @Test
    void policySetWithNoWritableSectionIsInvalidParams() {
        HandlerResult result = handler.setPermissionPolicy(
                request("permissions.policy.set", Map.of("user_id", "u1")));

        assertEquals(PermissionRequestHandler.CODE_INVALID_PARAMS, result.getCode());
    }

    @Test
    void policySetWithAnUnknownFieldIsInvalidParams() {
        HandlerResult result = handler.setPermissionPolicy(
                request("permissions.policy.set", Map.of("owner_scopes", Map.of())));

        assertEquals(PermissionRequestHandler.CODE_INVALID_PARAMS, result.getCode());
    }

    @Test
    void policySetWithABuiltinRuleIsBuiltinReadOnly() {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", "r1");
        rule.put("tools", List.of("bash"));
        rule.put("pattern", "a");
        rule.put("layer", "builtin");

        HandlerResult result = handler.setPermissionPolicy(
                request("permissions.policy.set", Map.of("rules", List.of(rule))));

        assertEquals(PermissionRequestHandler.CODE_BUILTIN_READONLY, result.getCode());
        assertTrue(PermissionSectionWriter.sectionOf(readFile()).isEmpty(), "a refused write changes nothing");
    }

    @Test
    void policySetWithABuiltinPathIsBuiltinReadOnly() {
        Map<String, Object> fileGuard = Map.of("enabled", true,
                "paths", List.of(Map.of("path", "/etc", "layer", "builtin")));

        HandlerResult result = handler.setPermissionPolicy(
                request("permissions.policy.set", Map.of("file_guard", fileGuard)));

        assertEquals(PermissionRequestHandler.CODE_BUILTIN_READONLY, result.getCode());
    }

    @Test
    void policySetWithAToolAtAnUnknownLevelIsInvalidParams() {
        HandlerResult result = handler.setPermissionPolicy(
                request("permissions.policy.set", Map.of("tools", Map.of("bash", "sometimes"))));

        assertEquals(PermissionRequestHandler.CODE_INVALID_PARAMS, result.getCode());
    }

    @Test
    void policySetInTheEnterpriseEditionIsForbidden() {
        PermissionRequestHandler enterprise = new PermissionRequestHandler(layers, configFile, true);

        HandlerResult result = enterprise.setPermissionPolicy(
                request("permissions.policy.set", Map.of("tools", Map.of("bash", "ask"))));

        assertEquals(E2AConstants.CODE_FORBIDDEN, result.getCode());
        assertTrue(PermissionSectionWriter.sectionOf(readFile()).isEmpty(), "the enterprise edition writes nothing");
    }

    @Test
    void aWriteOutsideTheSectionLeavesTheOtherLinesOfTheFileAlone() {
        handler.updatePermissionTool(request("permissions.tools.update", Map.of("tool", "bash", "level", "ask")));

        assertEquals("models:\n  defaults: []\n\npermissions:\n  tools:\n    bash: ask\n", readFile());
    }

    @Test
    void aWriteInvalidatesTheCachedGlobalLayer() {
        assertEquals(null, PermissionCompose.levelOf(layers.global(), "email"));

        handler.updatePermissionTool(request("permissions.tools.update", Map.of("tool", "email", "level", "deny")));

        assertEquals("deny", PermissionCompose.levelOf(layers.global(), "email"));
    }

    // ---------- helpers ----------

    private void updateGlobal(java.util.function.UnaryOperator<Map<String, Object>> change) {
        Map<String, Object> section = PermissionSectionWriter.sectionOf(readFile());
        change.apply(section);
        writeFile(PermissionSectionWriter.replace(readFile(), section));
        layers.invalidate();
    }

    private Map<String, Object> sectionOfTheFile() {
        return PermissionSectionWriter.sectionOf(readFile());
    }

    private String readFile() {
        try {
            return Files.readString(configFile, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private void writeFile(String text) {
        try {
            Files.writeString(configFile, text, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private static E2ARequestContext request(String method, Map<String, Object> params) {
        return new E2ARequestContext(method, params, null, "req-1", E2ARequestContext.ANONYMOUS_USER, "web", false,
                Map.of());
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }

    private static Map<?, ?> mapOf(Object value) {
        return (Map<?, ?>) value;
    }

    private static List<?> listOf(Object value) {
        return (List<?>) value;
    }
}
