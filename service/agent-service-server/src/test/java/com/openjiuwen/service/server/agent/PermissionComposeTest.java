/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unit tests for the composition of the three permission layers.
 *
 * <p>The expected documents were produced by the reference implementation's
 * {@code compose_host_effective_permissions} for the same layers. Three keys of its output are left out of
 * the comparison: {@code categories}, {@code package_builtin_rules} and {@code shell_allowlist} are facts of
 * its own engine, which the permission engine of this kernel does not read.
 */
class PermissionComposeTest {
    /** Keys of the reference implementation's own engine, absent from this kernel's policy. */
    private static final Set<String> ENGINE_FACTS = Set.of("categories", "package_builtin_rules", "shell_allowlist");

    @Test
    void aDenyOfTheGlobalOrUserLayerIsNeverLifted() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "tools", Map.of("bash", "deny", "write_file", "allow", "web_free_search", "ask"),
                        "rules", List.of(Map.of("id", "g1"))),
                layer("tools", Map.of("bash", "allow"), "rules", List.of(Map.of("id", "u1"))),
                layer("tools", Map.of("bash", "allow", "read_file", "deny", "email", "ask"), "allow_tools",
                        List.of("extra")));

        Map<String, String> tools = levels(effective);
        assertEquals("deny", tools.get("bash"), "neither the user nor the session layer lifts a global deny");
        assertEquals("ask", tools.get("web_free_search"));
        assertEquals("allow", tools.get("write_file"));
        assertEquals("allow", tools.get("extra"), "a session allow is kept");
        assertNull(tools.get("read_file"), "a session deny is dropped: the session cannot tighten");
        assertNull(tools.get("email"), "a session ask is dropped: the session cannot tighten");
        assertEquals(List.of("bash"), effective.get("deny_tools"));
        assertEquals(List.of("web_free_search"), effective.get("ask_tools"));
        assertEquals(List.of("extra", "write_file"), effective.get("allow_tools"));
        assertEquals(List.of(Map.of("id", "g1"), Map.of("id", "u1")), effective.get("rules"),
                "rules follow layer order");
    }

    @Test
    void aUserAllowRelaxesAGlobalAsk() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "tools", Map.of("bash", "ask")),
                layer("tools", Map.of("bash", "allow")), Map.of());

        assertEquals("allow", levels(effective).get("bash"));
        assertEquals(List.of("bash"), effective.get("allow_tools"));
        assertEquals(List.of(), effective.get("ask_tools"));
    }

    @Test
    void aSessionAllowRelaxesAGlobalAsk() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "tools", Map.of("bash", "ask")),
                Map.of(), layer("tools", Map.of("bash", "allow")));

        assertEquals("allow", levels(effective).get("bash"));
    }

    @Test
    void aSessionAskDoesNotTighten() {
        Map<String, Object> effective = PermissionCompose.compose(layer("enabled", true), Map.of(),
                layer("tools", Map.of("bash", "ask"), "ask_tools", List.of("email"), "deny_tools", List.of("x"),
                        "enabled", false));

        assertTrue(levels(effective).isEmpty(), "levels: " + levels(effective));
        assertEquals(true, effective.get("enabled"), "a session cannot switch the engine off");
    }

    @Test
    void aPolicyWithoutTheEnabledKeyIsOff() {
        Map<String, Object> effective = PermissionCompose.compose(layer("tools", Map.of("bash", "ask")),
                Map.of(), Map.of());

        assertEquals(false, effective.get("enabled"));
        assertEquals("ask", levels(effective).get("bash"), "the levels are composed even when the engine is off");
    }

    @Test
    void aNumericSwitchReadsAsTheReferenceImplementationReadsIt() {
        assertEquals(true, PermissionCompose.compose(layer("enabled", 1), Map.of(), Map.of()).get("enabled"));
        assertEquals(false, PermissionCompose.compose(layer("enabled", 0), Map.of(), Map.of()).get("enabled"));
        assertEquals(true, PermissionCompose.compose(layer("enabled", "yes"), Map.of(), Map.of()).get("enabled"));
        assertEquals(false, PermissionCompose.compose(layer("enabled", "off"), Map.of(), Map.of()).get("enabled"));
        assertEquals(false, PermissionCompose.compose(layer("enabled", List.of()), Map.of(), Map.of()).get("enabled"));
    }

    @Test
    void theNetGuardIsComposedFromTheGlobalAndUserLayerOnly() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "net_guard",
                        layer("enabled", false, "defaults", "deny",
                                "urls", Map.of("example.com", "deny", "a.com", "allow")),
                        "shell_guard", Map.of("unknown_structure", false)),
                layer("net_guard", layer("defaults", "allow", "urls", Map.of("example.com", "allow", "b.com", "deny"))),
                layer("net_guard", Map.of("enabled", true), "shell_guard", Map.of("unknown_structure", true)));

        Map<String, Object> netGuard = section(effective, "net_guard");
        assertEquals(false, netGuard.get("enabled"), "only the global layer switches the net guard");
        assertEquals("deny", netGuard.get("defaults"), "a user cannot widen a global deny");
        assertEquals(Map.of("example.com", "deny", "a.com", "allow", "b.com", "deny"), netGuard.get("urls"),
                "a user allow does not lift a global deny");
        assertEquals(Map.of("unknown_structure", false, "interpreter_sink", true),
                effective.get("shell_guard"), "the user flag wins and a missing flag is on");
    }

    @Test
    void theFileGuardTakesThePathsOfAllThreeLayers() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "file_guard", layer("enabled", true, "paths",
                        List.of(Map.of("path", "/g", "match", "prefix")))),
                layer("file_guard", Map.of("paths", List.of(Map.of("path", "/u")))),
                layer("file_guard", Map.of("paths", List.of(Map.of("path", "/s")))));

        Map<String, Object> fileGuard = section(effective, "file_guard");
        assertEquals(true, fileGuard.get("enabled"));
        assertEquals(List.of(Map.of("path", "/g", "match", "prefix"), Map.of("path", "/u"), Map.of("path", "/s")),
                fileGuard.get("paths"));
    }

    @Test
    void theLevelListsAreMirrorsOfTheToolsMap() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "deny_tools", List.of("x"), "ask_tools", List.of("y"),
                        "allow_tools", List.of("z")),
                layer("ask_tools", List.of("y", "w")), layer("allow_tools", List.of("y")));

        assertEquals(Map.of("w", "ask", "x", "deny", "y", "allow", "z", "allow"), effective.get("tools"),
                "a user ask is relaxed by a session allow");
        assertEquals(List.of("x"), effective.get("deny_tools"));
        assertEquals(List.of("w"), effective.get("ask_tools"));
        assertEquals(List.of("y", "z"), effective.get("allow_tools"));
    }

    @Test
    void aLevelMayBeWrittenAsAWildcardEntry() {
        Map<String, Object> effective = PermissionCompose.compose(
                layer("enabled", true, "tools", Map.of("*", "ask", "bash", "allow")),
                layer("tools", Map.of("email", Map.of("*", "deny"))), Map.of());

        assertEquals(Map.of("*", "ask", "bash", "allow", "email", "deny"), effective.get("tools"));
    }

    @Test
    void theComposedPolicyCarriesNoFactOfTheReferenceImplementationEngine() {
        Map<String, Object> effective = PermissionCompose.compose(layer("enabled", true), Map.of(), Map.of());

        for (String key : ENGINE_FACTS) {
            assertFalse(effective.containsKey(key), key);
        }
        assertEquals(Set.of("tools", "deny_tools", "ask_tools", "allow_tools", "enabled", "rules", "approval_overrides",
                "net_guard", "shell_guard"), effective.keySet(), "keys: " + effective.keySet());
    }

    @Test
    void theLayersAreNotChangedByTheComposition() {
        Map<String, Object> global = layer("enabled", true, "rules",
                new java.util.ArrayList<>(List.of(Map.of("id", "g1"))),
                "file_guard", new LinkedHashMap<>(Map.of("paths", new java.util.ArrayList<>())));
        Map<String, Object> user = layer("rules", new java.util.ArrayList<>(List.of(Map.of("id", "u1"))));

        Map<String, Object> effective = PermissionCompose.compose(global, user, Map.of());

        ((List<?>) effective.get("rules")).clear();
        ((List<Object>) section(effective, "file_guard").get("paths")).add(Map.of("path", "/later"));
        assertEquals(1, ((List<?>) global.get("rules")).size(), "the global layer keeps its rules");
        assertEquals(1, ((List<?>) user.get("rules")).size(), "the user layer keeps its rules");
        assertTrue(((List<?>) section(Map.of("file_guard", global.get("file_guard")), "file_guard").get("paths"))
                .isEmpty(),
                "the global layer keeps its paths");
    }

    @Test
    void aMissingLayerCountsAsAnEmptyOne() {
        Map<String, Object> effective = PermissionCompose.compose(null, null, null);

        assertEquals(false, effective.get("enabled"));
        assertTrue(levels(effective).isEmpty());
    }

    @Test
    void aLevelIsReadFromAMapOrFromAWildcard() {
        assertEquals("ask", PermissionCompose.scalarLevel(" Ask "));
        assertEquals("allow", PermissionCompose.scalarLevel(Map.of("*", "allow")));
        assertNull(PermissionCompose.scalarLevel("maybe"));
        assertNull(PermissionCompose.scalarLevel(Map.of("bash", "allow")), "an entry of one tool is not a wildcard");
        assertNull(PermissionCompose.scalarLevel(3));
    }

    @Test
    void theLevelOfAToolIsReadFromItsMapOrFromItsLists() {
        Map<String, Object> layer = layer("tools", Map.of("a", "ask"), "ask_tools", List.of("b"),
                "allow_tools", List.of("c"));

        assertEquals("ask", PermissionCompose.levelOf(layer, "a"));
        assertEquals("ask", PermissionCompose.levelOf(layer, "b"));
        assertEquals("allow", PermissionCompose.levelOf(layer, "c"));
        assertNull(PermissionCompose.levelOf(layer, "d"));
        assertEquals(List.of("a", "b"), PermissionCompose.namesAtLevel(layer, "ask"));
    }

    @SafeVarargs
    private static Map<String, Object> layer(Object... pairs) {
        Map<String, Object> layer = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            layer.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return layer;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> levels(Map<String, Object> effective) {
        return (Map<String, String>) effective.get("tools");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> effective, String key) {
        return (Map<String, Object>) effective.get(key);
    }
}
