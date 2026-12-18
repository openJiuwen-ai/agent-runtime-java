/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests of the script table ported from agent_runtime/resource_manager/lua_scripts.py: the 7 scripts are loaded
 * from {@code lua/resource_manager/*.lua}, distinct, listed by their Python constant names, and each has a no-Lua
 * equivalent (the {@code _HANDLERS} table of no_lua.py covers every script).
 *
 * @since 2026-12-18
 */
class LuaScriptsTest {
    @Test
    void byName_allSevenScripts_loadedInDeclarationOrder() {
        // Given / When
        Map<String, String> byName = LuaScripts.BY_NAME;
        // Then
        assertThat(byName.keySet()).containsExactly("LUA_ACQUIRE", "LUA_PLACEHOLDER", "LUA_REGISTER",
            "LUA_RELEASE", "LUA_POP_IDLE", "LUA_PURGE", "LUA_DEPLOY_FOLLOWER_GATE");
        assertThat(byName.values()).doesNotHaveDuplicates().allSatisfy(src -> {
            assertThat(src).contains("local pfx = ARGV[1]");
            assertThat(src).doesNotContainPattern("\\p{IsHan}");
        });
    }

    @Test
    void scripts_keyLayout_matchesRmKeySchema() {
        // Given / When / Then: the scripts build the same key suffixes as RMKeys
        assertThat(LuaScripts.LUA_ACQUIRE).contains("'resource:scope:' .. scope .. ':config'",
            "'resource:scope:' .. scope .. ':deploying'", "'resource:scope:' .. scope .. ':declared'",
            "'resource:scope:' .. scope .. ':idle'", "'resource:pod:' .. pod .. ':info'",
            "':drain_until'", "return {'reuse', pod, url}", "return {'max_reached', '', ''}",
            "return {'need_deploy', '', ''}", "return {'no_config', '', ''}");
        assertThat(LuaScripts.LUA_DEPLOY_FOLLOWER_GATE).contains("':deploy_followers'");
        assertThat(LuaScripts.LUA_PURGE).contains("':health_fails'", "'resource:pods:all'",
            "return {'ok', scope or ''}");
        assertThat(LuaScripts.LUA_REGISTER).contains("'external', '1'", "'phase', 'created'");
    }

    @Test
    void noLuaDispatch_everyScript_hasEquivalent() {
        // Given a no-Lua implementation (dispatch fails loudly for an unknown script)
        RmRedisFixture fixture = RmRedisFixture.start();
        try {
            ResourceNoLua noLua = new ResourceNoLua(fixture.redis(), new RMKeys(RmRedisFixture.PREFIX));
            // When / Then every RM script dispatches without the "missing implementation" error
            assertThat(noLua.dispatch(LuaScripts.LUA_PURGE, "ghost")).containsExactly("ok", "");
            assertThat(noLua.dispatch(LuaScripts.LUA_POP_IDLE, "ghost", "sc")).containsExactly("ok");
            assertThat(noLua.dispatch(LuaScripts.LUA_RELEASE, "ghost", "sc", 1L)).containsExactly("false");
            assertThat(noLua.dispatch(LuaScripts.LUA_ACQUIRE, "sc", "v", "t", 2L, 1L))
                .containsExactly("no_config", "", "");
            assertThat(noLua.dispatch(LuaScripts.LUA_PLACEHOLDER, "sc", "t", 2L, 1L)).containsExactly("no_config");
            assertThat(noLua.dispatch(LuaScripts.LUA_DEPLOY_FOLLOWER_GATE, "sc", "f", 1, 2L, 1L))
                .containsExactly("true");
            assertThat(noLua.dispatch(LuaScripts.LUA_REGISTER, "p", "sc", "u", "ip", "ns", "v", "t", "0", 1L, "",
                "", "0")).containsExactly("ok");
        } finally {
            fixture.close();
        }
    }
}
