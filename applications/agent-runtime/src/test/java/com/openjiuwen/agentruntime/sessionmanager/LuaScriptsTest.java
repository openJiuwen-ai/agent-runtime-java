/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Tests of {@link LuaScripts} (port of agent_runtime/session_manager/lua_scripts.py).
 *
 * <p>The resource files keep the Python Lua code verbatim with translated (English) comments. The
 * fingerprints below are SHA-256 digests of the Python scripts after removing {@code --} comments,
 * trailing whitespace and blank lines; they pin the executable code to the Python source.
 *
 * @since 2026-12-18
 */
class LuaScriptsTest {
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "LUA_ROUTE_PLACE, f9bda4f52f81c19b3601b26e63e2e02adaa1dd3bf9703355b3de20a08195b687",
        "LUA_EVICT, 5776b6b67879ab946625ee16b79cb13f8ce8b739576dcf84c089db661fa90c21",
        "LUA_REBIND, ade922f1fab2ddd796ce4772a305c360baa8dfe7e0ae3be6a95840beea35b577",
        "LUA_TOUCH, 5292beeada01ff34e54a905c7814f4c7c5facc0b477152caa4fa5330bb3ae34a",
        "LUA_SWEEP_IDLE_NOTIFY, 3098cbe8e26278a8873fe88a3cc8e0166c16f3f3353f836fa833a7dc49455cad",
        "LUA_REGISTER_POD, b1c69cfb98d2771085806448c4f61f01b6de283dbafebf7b12ea8d52ba41cfb2",
        "LUA_CLEANUP_POD, 76becb0f07884453f43c264cae9d87de57647a608fdfb460e3540147799b15e3",
    })
    void script_codeWithoutComments_matchesPythonFingerprint(String name, String expectedSha256)
        throws NoSuchAlgorithmException {
        // Given the loaded script
        String script = LuaScripts.BY_NAME.get(name);
        // When its executable code is normalized
        String code = codeOnly(script);
        // Then it equals the Python code byte for byte
        String actual = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8)));
        assertThat(actual).isEqualTo(expectedSha256);
    }

    @Test
    void byName_allScripts_listedInDeclarationOrder() {
        // Given / When / Then: the seven LUA_* constants of lua_scripts.py
        assertThat(LuaScripts.BY_NAME.keySet()).containsExactly("LUA_ROUTE_PLACE", "LUA_EVICT", "LUA_REBIND",
            "LUA_TOUCH", "LUA_SWEEP_IDLE_NOTIFY", "LUA_REGISTER_POD", "LUA_CLEANUP_POD");
        assertThat(LuaScripts.BY_NAME.get("LUA_EVICT")).isSameAs(LuaScripts.LUA_EVICT);
    }

    @Test
    void resources_allScripts_containOnlyAsciiText() {
        // Given / When / Then: comments are English only (no translated-away text left behind)
        for (String script : LuaScripts.BY_NAME.values()) {
            assertThat(script.chars().allMatch(c -> c < 128)).isTrue();
        }
    }

    /** Drops {@code --} comments, trailing whitespace and blank lines (the scripts have no "--" in strings). */
    private static String codeOnly(String script) {
        List<String> lines = new ArrayList<>();
        for (String line : script.split("\n", -1)) {
            int comment = line.indexOf("--");
            String code = (comment >= 0 ? line.substring(0, comment) : line).stripTrailing();
            if (!code.isEmpty()) {
                lines.add(code);
            }
        }
        return String.join("\n", lines);
    }
}
