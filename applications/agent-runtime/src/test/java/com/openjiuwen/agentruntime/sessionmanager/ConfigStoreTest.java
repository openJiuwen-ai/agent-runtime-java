/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.isoFromNow;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.payload;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.podSpec;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.pool;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.pushesFor;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.scope;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.seed;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreTestSupport.tpl;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.openjiuwen.agentruntime.ConfigNotFound;
import com.openjiuwen.agentruntime.ConfigSyncBusy;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * Port of tests/session_manager/test_config_store.py (resolve / snapshot, config_sync storage and replacement,
 * eager warm-up, class A/B fan-out, routing-exclusion sunset, lock / 409 / red line, config_refresh).
 *
 * <p>The sidecar, mount and three-part contract cases of the same Python module are in
 * {@link ConfigStoreContainersTest}.
 *
 * @since 2026-12-18
 */
class ConfigStoreTest {
    private SmRuntimeFixture rt;

    @BeforeEach
    void setUp() {
        rt = SmRuntimeFixture.full();
    }

    @AfterEach
    void tearDown() {
        rt.close();
    }

    private Map<String, String> sessionBinding(String sessionId) {
        Map<Object, Object> raw = rt.redis.opsForHash().entries(rt.smState.k().session(sessionId));
        return raw.entrySet().stream().collect(Collectors.toMap(e -> (String) e.getKey(), e -> (String) e.getValue()));
    }

    private boolean exists(String key) {
        return Boolean.TRUE.equals(rt.redis.hasKey(key));
    }

    private String firstRegisteredPod() {
        return rt.smState.registeredPods().get(0).split(":", 2)[1];
    }

    private void syncOne(Map<String, Object> template, Map<String, Object> scope) {
        rt.configStore.configSync(payload(List.of(template), List.of(scope)));
    }

    // -------------------------------------------------------------- resolve / snapshot

    @Test
    void resolve_expressionScopes_returnsMatchingScopeAndNoPerScopeCacheKey() {
        // Given: a vip scope with and/or/parentheses/not in plus a fallback
        rt.configStore.configSync(payload(
                List.of(tpl("tpl-vip"), tpl("tpl-fb")),
                List.of(scope("vip", "tpl-vip", 0,
                                "user_id in ('u1') or (group_id in ('ga') and bot_id not in ('banned'))"),
                        scope("fallback", "tpl-fb", 100, null))));

        // When / Then: left or-branch, right or-branch (and), fallback
        Map.Entry<String, Template> r1 = rt.configStore.resolve("u1", "other", "bot");
        assertThat(r1.getKey()).isEqualTo("vip");
        assertThat(r1.getValue().templateId()).isEqualTo("tpl-vip");
        assertThat(rt.configStore.resolve("u2", "ga", "bot").getKey()).isEqualTo("vip");
        Map.Entry<String, Template> r3 = rt.configStore.resolve("u2", "ga", "banned");
        assertThat(r3.getKey()).isEqualTo("fallback");
        assertThat(r3.getValue().templateId()).isEqualTo("tpl-fb");
        // The old per-scope resolve cache keys no longer exist
        assertThat(rt.redis.keys(rt.smState.prefix() + "scope:*:config")).isEmpty();
    }

    @Test
    void resolve_noMatchingScope_throwsConfigNotFound() {
        // Given: no wildcard scope
        rt.configStore.configSync(payload(List.of(tpl("tpl-1")),
                List.of(scope("scoped", "tpl-1", 0, "bot_id in ('b1')"))));

        // When / Then
        assertThatThrownBy(() -> rt.configStore.resolve("u1", "g", "b-other")).isInstanceOf(ConfigNotFound.class);
    }

    @Test
    void scopeFromRow_scopeIdWithBraces_skippedWithWarning() {
        // Given: a hand-edited DB row whose scope_id contains '}'
        Map<String, Object> row = SmRuntimeFixture.map(
                "scope_id", "bad}scope", "match_index", 1, "template_id", "tpl-1", "routing_rules", "");
        ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(ConfigStoreModule.class);
        try {
            // When / Then
            assertThat(ConfigStoreModule.scopeFromRow(row)).isEmpty();
            assertThat(SmRedisFixture.messages(logs))
                    .anyMatch(m -> m.contains("row corrupt") && m.contains("bad}scope"));
        } finally {
            SmRedisFixture.releaseLogs(ConfigStoreModule.class, logs);
        }
    }

    @Test
    void resolve_snapshotFlushed_rebuildsFromDb() {
        // Given
        seed(rt);
        Map.Entry<String, Template> first = rt.configStore.resolve("u1", "grp", "bot");

        // When: the snapshot key is flushed (cold start / FLUSH)
        rt.redis.delete(rt.smState.k().routingSnapshot());
        Map.Entry<String, Template> second = rt.configStore.resolve("u1", "grp", "bot");

        // Then
        assertThat(first.getKey()).isEqualTo(SCOPE);
        assertThat(second.getKey()).isEqualTo(SCOPE);
        assertThat(rt.smState.routingSnapshotRaw()).isNotEmpty();
    }

    @Test
    void resolve_indexOrder_firstFitWins() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-a"), tpl("tpl-b")),
                List.of(scope("precise", "tpl-b", 10, "user_id in ('u-admin')"),
                        scope("broad", "tpl-a", 1, "group_id in ('ga', 'gb')"))));

        // When / Then: broad (index 1) comes first
        assertThat(rt.configStore.resolve("u-admin", "ga", "bot").getKey()).isEqualTo("broad");
        assertThat(rt.configStore.resolve("u-admin", "gx", "bot").getKey()).isEqualTo("precise");
    }

    // -------------------------------------------------------------- config_sync storage / replacement

    @Test
    void configSync_fullReplace_deletesMissingAndUpdatesKept() {
        // Given
        ConfigStore store = rt.configStore;
        store.configSync(payload(List.of(tpl("a"), tpl("b")), List.of(scope("s-a", "a"), scope("s-b", "b"))));
        assertThat(store.listScopes()).extracting(RoutingScopeDef::scopeId).containsExactlyInAnyOrder("s-a", "s-b");

        // When
        Map<String, Object> result = store.configSync(payload(List.of(tpl("b", "agent_image", "img:b2")),
                List.of(scope("s-b", "b", 7, null))));

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("templates_deleted")).isEqualTo(1);
        assertThat(result.get("scopes_deleted")).isEqualTo(1);
        assertThat(store.getTemplate("a")).isEmpty();
        assertThat(store.getTemplate("b").orElseThrow().agentImage()).isEqualTo("img:b2");
        List<RoutingScopeDef> remaining = store.listScopes();
        assertThat(remaining).extracting(RoutingScopeDef::scopeId).containsExactly("s-b");
        assertThat(remaining.get(0).index()).isEqualTo(7);
    }

    @Test
    void configSync_scopeLifecycle_presenceAndExpiry() {
        // Given
        ConfigStore store = rt.configStore;
        String past = isoFromNow(Duration.ofHours(-1));
        String future = isoFromNow(Duration.ofDays(1));

        // When
        store.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-fb")),
                List.of(scope("s-off", "tpl-1", 0, null, "enabled", false),
                        scope("s-exp", "tpl-1", 1, null, "expires_at", past),
                        scope("s-ok", "tpl-1", 2, "user_id in ('u-ok')", "expires_at", future),
                        scope("fallback", "tpl-fb", 100, null))));

        // Then: enabled=false is absent; expired and future scopes are stored with expires_at
        Map<String, RoutingScopeDef> byId = store.listScopes().stream()
                .collect(Collectors.toMap(RoutingScopeDef::scopeId, s -> s));
        assertThat(byId).doesNotContainKey("s-off");
        assertThat(byId.get("s-exp").expiresAt()).isNotNull();
        assertThat(byId.get("s-ok").expiresAt()).isNotNull();
        assertThat(store.resolve("u-ok", "g", "b").getKey()).isEqualTo("s-ok");
        assertThat(store.resolve("other", "g", "b").getKey()).isEqualTo("fallback");
        // Expired scope pushes min_idle=0 without pod_spec; active scope pushes the full spec
        assertThat(pushesFor(rt, "s-off")).isEmpty();
        Object[] exp = last(pushesFor(rt, "s-exp"));
        assertThat(pool(exp).get("min_idle_pods")).isEqualTo(0);
        assertThat(podSpec(exp)).isNull();
        assertThat(podSpec(last(pushesFor(rt, "s-ok")))).isNotNull();
    }

    @Test
    void configSync_legacyKindOpPayload_throwsInvalidParams() {
        assertThatThrownBy(() -> rt.configStore.configSync(
                SmRuntimeFixture.map("kind", "template", "op", "create", "template_id", "x")))
                .isInstanceOf(InvalidParams.class);
        assertThatThrownBy(() -> rt.configStore.configSync(
                SmRuntimeFixture.map("kind", "routing_rule", "op", "sync", "rules", List.of())))
                .isInstanceOf(InvalidParams.class);
    }

    @Test
    void configSync_invalidPayloads_throwInvalidParams() {
        ConfigStore store = rt.configStore;
        // templates/scopes must be lists
        assertThatThrownBy(() -> store.configSync(SmRuntimeFixture.map("templates", Map.of(), "scopes", List.of())))
                .isInstanceOf(InvalidParams.class);
        // template without template_id
        assertThatThrownBy(() -> store.configSync(SmRuntimeFixture.map(
                "templates", List.of(Map.of("agent_image", "i")), "scopes", List.of())))
                .isInstanceOf(InvalidParams.class);
        // scope references an unknown template
        assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("t")), List.of(scope("s", "nope")))))
                .isInstanceOf(InvalidParams.class);
        // scope_id containing ':'
        assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("t")), List.of(scope("a:b", "t")))))
                .isInstanceOf(InvalidParams.class);
        // duplicate scope_id
        assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("t")),
                List.of(scope("s", "t"), scope("s", "t"))))).isInstanceOf(InvalidParams.class);
        // expression syntax error
        assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("t")),
                List.of(scope("s", "t", 0, "user_id in ('a' and"))))).isInstanceOf(InvalidParams.class);
        // old structured format (list) is retired
        assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("t")),
                List.of(SmRuntimeFixture.map("scope_id", "s", "index", 0, "template_id", "t",
                        "routing_rules", List.of(Map.of("expressions", List.of())))))))
                .isInstanceOf(InvalidParams.class);
    }

    @Test
    void configSync_missingWildcard_warnsButApplies() {
        ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(ConfigStore.class);
        try {
            // When
            Map<String, Object> result = rt.configStore.configSync(payload(List.of(tpl("t")),
                    List.of(scope("s", "t", 0, "group_id in ('g')"))));

            // Then
            assertThat(result.get("ok")).isEqualTo(true);
            assertThat(result.get("wildcard_present")).isEqualTo(false);
            assertThat(SmRedisFixture.messages(logs)).anyMatch(m -> m.contains("NO wildcard scope"));
        } finally {
            SmRedisFixture.releaseLogs(ConfigStore.class, logs);
        }
    }

    @Test
    void configSync_idempotentReplay_noAffectedScopes() {
        // Given
        seed(rt);

        // When
        Map<String, Object> result = rt.configStore.configSync(payload(
                List.of(tpl("tpl-1", "agent_image", "agentserver:1.0")), List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(result.get("affected_scopes")).isEqualTo(List.of());
        Map.Entry<String, Template> resolved = rt.configStore.resolve("u", "grp", "bot");
        assertThat(resolved.getKey()).isEqualTo(SCOPE);
        assertThat(resolved.getValue().agentImage()).isEqualTo("agentserver:1.0");
    }

    // -------------------------------------------------------------- eager warm-up

    @Test
    void configSync_minIdle_warmsWithoutRequest() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-1", "min_idle_pods", 1, "scope_concurrency", 4)),
                List.of(scope(SCOPE, "tpl-1"))));

        // Then: the RM scope config was written proactively (with pod_spec_json/deploy_ver)
        Map<String, String> cfg = rt.rmState.loadScopeConfig(SCOPE);
        assertThat(cfg.get("min_idle_pods")).isEqualTo("1");
        assertThat(cfg.get("pod_spec_json")).isNotEmpty();
        // When: one autoscale tick grows one warm pod into the idle pool
        rt.rmSweeper.autoscaleOnce();
        assertThat(rt.rmState.idlePods(SCOPE)).hasSize(1);
    }

    @Test
    void configSync_survivingScopes_allPushedWithPodSpec() {
        // Given
        rt.poolPushes.clear();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-2")),
                List.of(scope("s-1", "tpl-1"), scope("s-2", "tpl-2"))));

        // Then
        assertThat(rt.poolPushes.stream().map(p -> (String) p[0]).collect(Collectors.toSet()))
                .isEqualTo(Set.of("s-1", "s-2"));
        assertThat(rt.poolPushes).allMatch(p -> p[2] != null);
    }

    @Test
    void configSync_deletedScope_pushedMinIdleZeroAndRetired() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-2")),
                List.of(scope("s-keep", "tpl-1"), scope("s-drop", "tpl-2"))));
        rt.poolPushes.clear();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1")), List.of(scope("s-keep", "tpl-1"))));

        // Then
        List<Object[]> drop = pushesFor(rt, "s-drop");
        assertThat(drop).hasSize(1);
        assertThat(pool(drop.get(0)).get("min_idle_pods")).isEqualTo(0);
        assertThat(podSpec(drop.get(0))).isNull();
        assertThat(pool(drop.get(0)).get("retired")).isEqualTo(1);
    }

    @Test
    void configSync_expiredScope_pushNotMarkedRetired() {
        // Given
        String past = isoFromNow(Duration.ofHours(-1));

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-fb")),
                List.of(scope("s-exp", "tpl-1", 0, null, "expires_at", past),
                        scope("fallback", "tpl-fb", 100, null))));

        // Then
        List<Object[]> pushes = pushesFor(rt, "s-exp");
        assertThat(pushes).isNotEmpty();
        Object[] lastPush = last(pushes);
        assertThat(((Number) pool(lastPush).get("min_idle_pods")).intValue()).isZero();
        assertThat(podSpec(lastPush)).isNull();
        assertThat(pool(lastPush).get("retired")).isNull();
    }

    // -------------------------------------------------------------- class A/B fan-out

    @Test
    void configSync_classB_takesEffectViaSnapshot() {
        // Given
        seed(rt, "session_ttl", 60);
        assertThat(rt.configStore.resolve("u", "grp", "bot").getValue().sessionTtl()).isEqualTo(60);
        rt.poolPushes.clear();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1", "session_ttl", 120)), List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(rt.configStore.resolve("u", "grp", "bot").getValue().sessionTtl()).isEqualTo(120);
        assertThat(rt.poolPushes).isNotEmpty();
        assertThat(podSpec(last(rt.poolPushes))).isNotNull();
    }

    @Test
    void configSync_leftoverMessageTimeout_ignoredSilently() {
        // Given
        Map<String, Object> body = payload(List.of(tpl("tpl-1")), List.of(scope(SCOPE, "tpl-1")));
        firstTemplate(body).put("message_timeout", 10);

        // When
        Map<String, Object> result = rt.configStore.configSync(body);

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        Template template = rt.configStore.resolve("u", "grp", "bot").getValue();
        assertThat(template.templateId()).isEqualTo("tpl-1");
        assertThat(Template.FIELDS).doesNotContain("message_timeout");
    }

    @Test
    void configSync_classA_sunsetsOldPods() {
        // Given
        seed(rt, "agent_image", "agentserver:1.0");
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();
        rt.poolPushes.clear();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1", "agent_image", "agentserver:2.0")),
                List.of(scope(SCOPE, "tpl-1"))));

        // Then: old pods soft-removed, existing session untouched
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        assertThat(exists(rt.smState.k().session("sess_1"))).isTrue();
        assertThat(rt.poolPushes).isNotEmpty();
        assertThat(podSpec(last(rt.poolPushes))).isNotNull();
        Map<String, String> cfg = rt.rmState.loadScopeConfig(SCOPE);
        assertThat(cfg.get("deploy_ver")).isNotEmpty();
        // The next route grows a pod of the new version
        Map<String, Object> result = rt.route("sess_2");
        assertThat(rt.smState.podDeployVer(SCOPE, (String) result.get("pod_id"))).isEqualTo(cfg.get("deploy_ver"));
    }

    @Test
    void configSync_scopeTemplateSwitch_sunsetsPods() {
        // Given
        List<Map<String, Object>> templates = List.of(tpl("tpl-a", "agent_image", "img:a"),
                tpl("tpl-b", "agent_image", "img:b"));
        rt.configStore.configSync(payload(templates, List.of(scope(SCOPE, "tpl-a"))));
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-a", "agent_image", "img:a"),
                tpl("tpl-b", "agent_image", "img:b")), List.of(scope(SCOPE, "tpl-b"))));

        // Then
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
    }

    // -------------------------------------------------------------- routing-exclusion sunset (#152)

    @Test
    void configSync_indexReorder_noBumpNoMigration() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-vip"), tpl("tpl-team")),
                List.of(scope("vip", "tpl-vip", 10, null), scope("team", "tpl-team", 20, null))));
        Map<String, Object> first = rt.route("sess_1");
        rt.genBumps.clear();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-vip"), tpl("tpl-team")),
                List.of(scope("vip", "tpl-vip", 10, null), scope("team", "tpl-team", 5, null))));

        // Then
        assertThat(rt.genBumps).isEmpty();
        assertThat(rt.rmState.drainUntil("vip")).isEmpty();
        assertThat(rt.rmState.drainUntil("team")).isEmpty();
        Map<String, Object> again = rt.route("sess_1");
        assertThat(again.get("pod_id")).isEqualTo(first.get("pod_id"));
        assertThat(sessionBinding("sess_1").get("scope_id")).isEqualTo("vip");
        Map<String, Object> fresh = rt.route("sess_2");
        assertThat(sessionBinding("sess_2").get("scope_id")).isEqualTo("team");
        assertThat(fresh.get("pod_id")).isNotEqualTo(first.get("pod_id"));
    }

    @Test
    void configSync_routingRulesChange_bumpsWithDrain() {
        // Given
        seed(rt);
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();
        rt.genBumps.clear();
        Map<String, Object> changed = payload(List.of(tpl("tpl-1")),
                List.of(scope(SCOPE, "tpl-1", 0, "user_id in ('someone-else')")));

        // When
        rt.configStore.configSync(changed);

        // Then
        assertThat(rt.genBumps).containsExactly(SCOPE);
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
        assertThat(exists(rt.smState.k().session("sess_1"))).isTrue();
        // Idempotent replay: no re-bump, the epoch stays active
        rt.genBumps.clear();
        rt.configStore.configSync(payload(List.of(tpl("tpl-1")),
                List.of(scope(SCOPE, "tpl-1", 0, "user_id in ('someone-else')"))));
        assertThat(rt.genBumps).isEmpty();
        assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
    }

    @Test
    void configSync_leftoverEnabledFalseScope_bumpsWithDrain() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-fb")),
                List.of(scope(SCOPE, "tpl-1", 0, "group_id in ('grp')"), scope("scope-fb", "tpl-fb", 100, null))));
        Map<String, Object> old = rt.route("sess_1");
        rt.genBumps.clear();

        // When
        rt.configStore.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-fb")),
                List.of(scope(SCOPE, "tpl-1", 0, "group_id in ('grp')", "enabled", false),
                        scope("scope-fb", "tpl-fb", 100, null))));

        // Then
        assertThat(rt.genBumps).containsExactly(SCOPE);
        assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
        Object[] disable = last(pushesFor(rt, SCOPE));
        assertThat(podSpec(disable)).isNull();
        assertThat(((Number) pool(disable).get("min_idle_pods")).intValue()).isZero();
        assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(old.get("pod_id"));
        rt.route("sess_2");
        assertThat(sessionBinding("sess_2").get("scope_id")).isEqualTo("scope-fb");
    }

    @Test
    void configSync_expiresAtShortened_bumpsWithDrain() {
        // Given
        String future = isoFromNow(Duration.ofDays(1));
        String past = isoFromNow(Duration.ofHours(-1));
        syncOne(tpl("tpl-1"), scope(SCOPE, "tpl-1", 0, null, "expires_at", future));
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();
        rt.genBumps.clear();

        // When
        syncOne(tpl("tpl-1"), scope(SCOPE, "tpl-1", 0, null, "expires_at", past));

        // Then
        assertThat(rt.genBumps).containsExactly(SCOPE);
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
    }

    @Test
    void configSync_deletedScope_bumpsOnlyOnce() {
        // Given
        rt.configStore.configSync(payload(List.of(tpl("tpl-1"), tpl("tpl-keep")),
                List.of(scope("s-drop", "tpl-1"), scope("s-keep", "tpl-keep"))));
        rt.genBumps.clear();

        // When
        syncOne(tpl("tpl-keep"), scope("s-keep", "tpl-keep"));

        // Then
        assertThat(rt.genBumps).containsExactly("s-drop");
        Object[] drop = last(pushesFor(rt, "s-drop"));
        assertThat(podSpec(drop)).isNull();
        assertThat(((Number) pool(drop).get("min_idle_pods")).intValue()).isZero();
        assertThat(pool(drop)).containsKey("session_ttl");
        // Replay: rm_known still has s-drop (re-pushed every round) but no re-bump
        rt.genBumps.clear();
        rt.poolPushes.clear();
        syncOne(tpl("tpl-keep"), scope("s-keep", "tpl-keep"));
        assertThat(rt.genBumps).isEmpty();
        assertThat(pushesFor(rt, "s-drop")).isNotEmpty();
    }

    @Test
    void configSync_classBPoolParams_noBump() {
        // Given
        seed(rt);
        rt.genBumps.clear();

        // When
        syncOne(tpl("tpl-1", "session_ttl", 99, "pod_ttl", 120), scope(SCOPE, "tpl-1"));

        // Then
        assertThat(rt.genBumps).isEmpty();
        assertThat(rt.rmState.drainUntil(SCOPE)).isEmpty();
    }

    // -------------------------------------------------------------- lock / 409 / red line

    @Test
    void configSync_lockHeld_throwsConfigSyncBusy() {
        // Given
        rt.redis.opsForValue().set(rt.smState.k().lockConfigSync(), "held-by-other", Duration.ofSeconds(30));

        // When / Then
        assertThatThrownBy(() -> syncOne(tpl("x"), scope("s", "x"))).isInstanceOf(ConfigSyncBusy.class);
    }

    @Test
    void configSync_sunsetPending_throwsBusyWithoutDbChange() {
        // Given: a real sunset leftover (soft-removed, pod info with an old version)
        seed(rt);
        rt.route("sess_1");
        String podId = firstRegisteredPod();
        rt.redis.opsForZSet().remove(rt.smState.k().scopePods(SCOPE), podId);
        rt.redis.opsForHash().put(rt.smState.k().podInfo(SCOPE, podId), "deploy_ver", "stale-ver-x");

        // When / Then
        assertThatThrownBy(() -> syncOne(tpl("tpl-1", "session_ttl", 99), scope(SCOPE, "tpl-1")))
                .isInstanceOf(ConfigSyncBusy.class);
        assertThat(rt.configStore.getTemplate("tpl-1").orElseThrow().sessionTtl()).isEqualTo(60);
    }

    @Test
    void configSync_classAWithCurrentVersionIdlePod_passesAndReclaimsAfterDrain() throws InterruptedException {
        // Given: legal intermediate state (soft-removed, version unchanged)
        seed(rt, "min_idle_pods", 1, "session_ttl", 1);
        rt.route("sess_1");
        String podId = firstRegisteredPod();
        rt.redis.opsForZSet().remove(rt.smState.k().scopePods(SCOPE), podId);

        // When
        Map<String, Object> result = rt.configStore.configSync(payload(
                List.of(tpl("tpl-1", "agent_image", "agentserver:2.0", "session_ttl", 1)),
                List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        rt.rmSweeper.reconcileOnce();
        rt.rmSweeper.reclaimOnce();
        assertThat(rt.rmState.allPodIds()).contains(podId);
        TimeUnit.MILLISECONDS.sleep(1200);
        rt.rmSweeper.reclaimOnce();
        assertThat(rt.rmState.allPodIds()).doesNotContain(podId);
        assertThat(rt.rmState.drainUntil(SCOPE)).isEmpty();
    }

    /**
     * Python {@code _flaky_write_factory}: a spied DB handler whose {@code failOnWrite}-th write (create / update /
     * delete) throws inside the transaction; reads pass.
     */
    private SQLiteHandler flakyDb(int failOnWrite) {
        SQLiteHandler flaky = spy(rt.db);
        AtomicInteger writes = new AtomicInteger();
        Answer<Object> failing = invocation -> {
            if (writes.incrementAndGet() == failOnWrite) {
                throw new DataAccessResourceFailureException("simulated db outage");
            }
            return invocation.callRealMethod();
        };
        doAnswer(failing).when(flaky).create(anyString(), anyMap());
        doAnswer(failing).when(flaky).update(anyString(), anyMap(), anyMap());
        doAnswer(failing).when(flaky).delete(anyString(), anyMap());
        return flaky;
    }

    private ConfigStore storeOn(SQLiteHandler handler, List<Object[]> pushes) {
        ConfigStore.Callbacks callbacks = new ConfigStore.Callbacks(
                (scopeId, pool, podSpec) -> {
                    pushes.add(new Object[] {scopeId, pool, podSpec});
                    rt.rmFacade.updatePoolConfig(scopeId, pool, podSpec);
                },
                rt.rmFacade::knownScopeIds,
                rt.rmFacade::bumpGeneration,
                rt.rmFacade::sunsetPendingPods,
                rt.rmFacade::declaredPods,
                rt.rmFacade::dropDeclared);
        return new ConfigStore(handler, rt.smState, callbacks);
    }

    private Set<String> containerIds() {
        return rt.db.listRecords(ConfigStoreModule.CONTAINER_TABLE, null, 100, 0).stream()
                .map(r -> (String) r.get("container_id")).collect(Collectors.toSet());
    }

    @Test
    void configSync_dbWriteFailure_skipsSnapshotAndPush() {
        // Given
        seed(rt);
        String snapshotBefore = rt.smState.routingSnapshotRaw();
        List<Object[]> pushes = new CopyOnWriteArrayList<>();
        try (ConfigStore store = storeOn(flakyDb(1), pushes)) {
            // When / Then
            assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("tpl-1", "session_ttl", 200)),
                    List.of(scope(SCOPE, "tpl-1"))))).isInstanceOf(DataAccessResourceFailureException.class);
        }
        assertThat(rt.smState.routingSnapshotRaw()).isEqualTo(snapshotBefore);
        assertThat(pushes).isEmpty();
        assertThat(rt.configStore.getTemplate("tpl-1").orElseThrow().sessionTtl()).isEqualTo(60);
    }

    @Test
    void configSync_dbFailureMidBatch_rollsBackWholeBatch() {
        // Given
        seed(rt);
        Map<String, Object> newPayload = payload(
                List.of(tpl("tpl-1"), tpl("tpl-2", "agent_image", "agentserver:2.0")),
                List.of(scope(SCOPE, "tpl-1"), scope("scope-new", "tpl-2", 5, null)));
        List<Object[]> pushes = new CopyOnWriteArrayList<>();
        try (ConfigStore store = storeOn(flakyDb(2), pushes)) {
            // When / Then
            assertThatThrownBy(() -> store.configSync(newPayload))
                    .isInstanceOf(DataAccessResourceFailureException.class);
        }
        // No half-synced DB: new template/container/scope absent, old scope kept
        assertThat(rt.configStore.getTemplate("tpl-2")).isEmpty();
        assertThat(containerIds()).containsExactly("c-tpl-1");
        assertThat(rt.configStore.listScopes()).extracting(RoutingScopeDef::scopeId).containsExactly(SCOPE);
        assertThat(pushes).isEmpty();

        // When: injection removed, same payload replayed
        Map<String, Object> result = rt.configStore.configSync(newPayload);

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("scopes_synced")).isEqualTo(2);
        assertThat(rt.configStore.listScopes()).extracting(RoutingScopeDef::scopeId)
                .containsExactlyInAnyOrder(SCOPE, "scope-new");
    }

    @Test
    void configSync_longWorkInsideLock_watchdogRenewsLock() throws Exception {
        // Given: baseline TTL 2s (Python monkeypatches CONFIG_SYNC_LOCK_TTL)
        List<String> pushes = new CopyOnWriteArrayList<>();
        AtomicLong delayMs = new AtomicLong();
        ConfigStore.Callbacks callbacks = new ConfigStore.Callbacks((scopeId, pool, podSpec) -> {
            pushes.add(scopeId);
            try {
                TimeUnit.MILLISECONDS.sleep(delayMs.get());
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
            }
        }, null, null, null, null, null);
        try (ConfigStore store = new ConfigStore(rt.db, rt.smState, callbacks, java.time.Clock.systemUTC(), 2)) {
            store.configSync(payload(List.of(tpl("tpl-1")), List.of(scope(SCOPE, "tpl-1"))));
            delayMs.set(3000);
            String lockKey = rt.smState.k().lockConfigSync();

            // When: work inside the lock takes 3s > TTL 2s
            CompletableFuture<Map<String, Object>> task = CompletableFuture.supplyAsync(() -> store.configSync(
                    payload(List.of(tpl("tpl-1", "session_ttl", 120)), List.of(scope(SCOPE, "tpl-1")))));
            TimeUnit.MILLISECONDS.sleep(2500);

            // Then
            assertThat(exists(lockKey)).as("watchdog did not renew, lock expired").isTrue();
            String token = rt.redis.opsForValue().get(lockKey);
            assertThat(token).startsWith("config_sync-");
            assertThat(token.length()).isGreaterThan(40);
            assertThatThrownBy(() -> store.configSync(payload(List.of(tpl("tpl-x")), List.of(scope("s-x", "tpl-x")))))
                    .isInstanceOf(ConfigSyncBusy.class);
            task.get(30, TimeUnit.SECONDS);
            assertThat(exists(lockKey)).isFalse();
            assertThat(pushes).hasSize(2);
        }
    }

    // -------------------------------------------------------------- config_refresh (scenario M-R)

    @Test
    void configRefresh_liveScope_sunsetsCandidatesAndBumpsGeneration() {
        // Given
        seed(rt, "agent_image", "agentserver:1.0");
        rt.route("sess_1");
        assertThat(rt.smState.scopePodIds(SCOPE)).isNotEmpty();

        // When
        Map<String, Object> result = rt.configStore.configRefresh();

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("scopes_refreshed")).isEqualTo(1);
        assertThat(result.get("pods_sunset")).isEqualTo(1);
        assertThat(result.get("generations")).isEqualTo(Map.of(SCOPE, 1));
        assertThat(rt.genBumps).containsExactly(SCOPE);
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        Map<String, String> cfg = rt.rmState.loadScopeConfig(SCOPE);
        assertThat(cfg.get("generation")).isEqualTo("1");
        assertThat(cfg.get("deploy_ver")).isNotEmpty();
        assertThat(rt.configStore.getTemplate("tpl-1").orElseThrow().agentImage()).isEqualTo("agentserver:1.0");
    }

    @Test
    void configRefresh_previousSunsetPending_throwsBusyWithoutSideEffects() {
        // Given
        seed(rt);
        rt.route("sess_1");
        assertThat(rt.configStore.configRefresh().get("generations")).isEqualTo(Map.of(SCOPE, 1));

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configRefresh())
                .isInstanceOf(ConfigSyncBusy.class).hasMessageContaining("pending reclaim");
        assertThat(rt.genBumps).containsExactly(SCOPE);
        assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
        assertThat(exists(rt.smState.k().lockConfigSync())).isFalse();
        assertThat(rt.rmState.loadScopeConfig(SCOPE).get("generation")).isEqualTo("1");
    }

    @Test
    void configRefresh_existingSession_keepsAffinity() {
        // Given
        seed(rt);
        Map<String, Object> first = rt.route("sess_1");

        // When
        rt.configStore.configRefresh();

        // Then
        assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(first.get("pod_id"));
        assertThat(rt.orchestrator.touch("sess_1")).isTrue();
    }

    @Test
    void configRefresh_withPayload_throwsInvalidParamsWithoutSideEffects() {
        // Given
        seed(rt);

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configRefresh(SmRuntimeFixture.map("templates", List.of())))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("takes no payload");
        assertThat(rt.genBumps).isEmpty();
        assertThat(exists(rt.smState.k().lockConfigSync())).isFalse();
        assertThat(rt.rmState.loadScopeConfig(SCOPE).get("generation")).isNull();
    }

    @Test
    void configRefresh_lockHeld_throwsConfigSyncBusy() {
        // Given
        seed(rt);
        rt.redis.opsForValue().set(rt.smState.k().lockConfigSync(), "held-by-other", Duration.ofSeconds(30));

        // When / Then
        assertThatThrownBy(() -> rt.configStore.configRefresh()).isInstanceOf(ConfigSyncBusy.class);
    }

    @Test
    void configRefresh_emptyDb_isNoop() {
        // When
        Map<String, Object> result = rt.configStore.configRefresh();

        // Then
        assertThat(result).isEqualTo(Map.of("ok", true, "scopes_refreshed", 0, "pods_sunset", 0,
                "generations", Map.of()));
        assertThat(rt.genBumps).isEmpty();
    }

    @Test
    void configRefresh_touchesNeitherDbNorSnapshot_rePushesPodSpec() {
        // Given
        seed(rt);
        rt.route("sess_1");
        String snapshotBefore = rt.smState.routingSnapshotRaw();
        List<Map<String, Object>> templatesBefore = rt.configStore.listTemplates();
        List<RoutingScopeDef> scopesBefore = rt.configStore.listScopes();
        rt.poolPushes.clear();

        // When
        rt.configStore.configRefresh();

        // Then
        assertThat(rt.smState.routingSnapshotRaw()).isEqualTo(snapshotBefore);
        assertThat(rt.configStore.listTemplates()).isEqualTo(templatesBefore);
        assertThat(rt.configStore.listScopes()).isEqualTo(scopesBefore);
        assertThat(rt.poolPushes).isNotEmpty();
        assertThat(last(rt.poolPushes)[0]).isEqualTo(SCOPE);
        assertThat(podSpec(last(rt.poolPushes))).isNotNull();
    }

    @Test
    void configRefresh_scopeWithMissingTemplate_skippedWithWarning() {
        // Given: template row deleted directly (dangling reference)
        seed(rt);
        rt.db.delete(ConfigStoreModule.TEMPLATE_TABLE, Map.of("template_id", "tpl-1"));
        ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(ConfigStore.class);
        try {
            // When
            Map<String, Object> result = rt.configStore.configRefresh();

            // Then
            assertThat(result.get("scopes_refreshed")).isEqualTo(0);
            assertThat(((Map<?, ?>) result.get("generations")).containsKey(SCOPE)).isFalse();
            assertThat(rt.genBumps).isEmpty();
            assertThat(SmRedisFixture.messages(logs)).anyMatch(m -> m.contains("template missing"));
        } finally {
            SmRedisFixture.releaseLogs(ConfigStore.class, logs);
        }
    }

    @Test
    void configSync_refreshSunsetPods_doNotBlockSameVersionSync() {
        // Given
        seed(rt, "agent_image", "agentserver:1.0");
        rt.route("sess_1");
        rt.configStore.configRefresh();
        assertThat(rt.smState.registeredPods()).isNotEmpty();

        // When
        Map<String, Object> result = rt.configStore.configSync(payload(
                List.of(tpl("tpl-1", "agent_image", "agentserver:1.0", "session_ttl", 99)),
                List.of(scope(SCOPE, "tpl-1"))));

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
    }

    @Test
    void ensureSnapshot_rebuild_logsEffectiveTemplateParams() {
        // Given
        seed(rt, "scope_concurrency", 7, "pod_concurrency", 3, "min_idle_pods", 1);
        ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(ConfigStore.class);
        try {
            // When
            rt.configStore.ensureSnapshot();

            // Then
            List<String> lines = new ArrayList<>();
            for (String m : SmRedisFixture.messages(logs)) {
                if (m.contains("snapshot template")) {
                    lines.add(m);
                }
            }
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0)).contains("sc=7", "pc=3", "min_idle=1", "session_ttl=60s", "max_pods=3");
        } finally {
            SmRedisFixture.releaseLogs(ConfigStore.class, logs);
        }
    }

    @Test
    void configSync_emptyNamespace_roundTrips() {
        // Given / When
        seed(rt, "namespace", "");

        // Then
        Template t = rt.configStore.getTemplate("tpl-1").orElseThrow();
        assertThat(t.namespace()).isEmpty();
        assertThat(t.deploySubset().get("namespace")).isEqualTo("");
    }

    // -------------------------------------------------------------- helpers

    private static Object[] last(List<Object[]> pushes) {
        assertThat(pushes).isNotEmpty();
        return pushes.get(pushes.size() - 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstTemplate(Map<String, Object> body) {
        return ((List<Map<String, Object>>) body.get("templates")).get(0);
    }
}
