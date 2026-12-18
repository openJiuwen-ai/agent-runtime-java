/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceaccess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests of manager_server/core/instance_access/instance_grant_service.py {@code InstanceGrantService} and
 * {@code GatewayBindingService} on a SQLite temp file.
 *
 * <p>The Python suite only mocks {@code InstanceGrantService.is_admitted} (tests/unit_tests/
 * test_user_console_group_authorization.py); these tests pin the admission rules it relies on (deny wins over
 * allow, disabled/expired grants are ignored) and the bind/update/unbind contract of the instance-access API.
 *
 * @since 2026-12-18
 */
class InstanceGrantServiceTest {
    private static final OffsetDateTime PAST = OffsetDateTime.parse("2001-01-01T00:00:00Z");

    private static final OffsetDateTime FUTURE = OffsetDateTime.parse("2999-01-01T00:00:00Z");

    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    private InstanceGrantService service;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("grant.db").toString());
        handler.initDatabase();
        handler.connect();
        handler.initTable(InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF);
        service = new InstanceGrantService(handler);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private static InstanceGrantServiceModule.GrantOptions options(String policy, OffsetDateTime expiresAt,
            boolean enabled) {
        return new InstanceGrantServiceModule.GrantOptions(" admin ", policy, expiresAt, enabled);
    }

    @Test
    void bind_newAndExistingIds_reportsAddedAndSkipped() {
        // Given u1 already bound
        service.bind("c1", "user", List.of("u1"), InstanceGrantServiceModule.GrantOptions.defaults());

        // When binding u1 again plus u2 and a blank id
        Map<String, Object> result = service.bind("c1", "user", List.of(" u1 ", "u2", "  "),
                options(" DENY ", null, true));

        // Then
        assertThat(result).containsExactly(Map.entry("added", List.of("u2")), Map.entry("skipped", List.of("u1")));
        List<Map<String, Object>> grants = service.listGrants("c1", "user");
        assertThat(grants).hasSize(2);
        Map<String, Object> u2 = grants.stream().filter(g -> "u2".equals(g.get("subject_id"))).findFirst()
                .orElseThrow();
        assertThat(u2.get("login_policy")).isEqualTo("deny");
        assertThat(u2.get("granted_by")).isEqualTo("admin");
        assertThat(u2.get("enabled")).isEqualTo(true);
        assertThat(u2.get("expires_at")).isNull();
        assertThat(u2.keySet()).containsExactly("id", "cluster_id", "subject_type", "subject_id", "granted_by",
                "login_policy", "expires_at", "enabled", "data", "created_at", "updated_at");
        assertThat(service.listSubjectIds("c1", "user")).containsExactlyInAnyOrder("u1", "u2");
        assertThat(service.listGrants("c1", "org")).isEmpty();
    }

    @Test
    void bind_invalidLoginPolicy_throwsBeforeWriting() {
        // Given / When / Then
        assertThatThrownBy(() -> service.bind("c1", "user", List.of("u1"), options("maybe", null, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("login_policy must be one of ['allow', 'deny']");
        assertThat(service.listGrants("c1", "user")).isEmpty();
    }

    @Test
    void updateGrant_patchFields_appliesAndClearsExpiry() {
        // Given a grant with an expiry
        service.bind("c1", "org", List.of("g1"), options("allow", FUTURE, true));

        // When patching enabled, policy and grantor
        Map<String, Object> updated = service.updateGrant("c1", "org", " g1 ",
                new InstanceGrantService.GrantPatch(false, "Deny", null, false, "  ")).orElseThrow();

        // Then
        assertThat(updated.get("enabled")).isEqualTo(false);
        assertThat(updated.get("login_policy")).isEqualTo("deny");
        assertThat(updated.get("granted_by")).isNull();
        assertThat(updated.get("expires_at")).isEqualTo("2999-01-01T00:00:00Z");

        // When clearing the expiry (wins over a new expiry)
        Map<String, Object> cleared = service.updateGrant("c1", "org", "g1",
                new InstanceGrantService.GrantPatch(null, null, PAST, true, null)).orElseThrow();
        assertThat(cleared.get("expires_at")).isNull();

        // Then unknown subjects yield empty and invalid policies throw
        assertThat(service.updateGrant("c1", "org", "missing",
                new InstanceGrantService.GrantPatch(null, null, null, false, null))).isEmpty();
        assertThatThrownBy(() -> service.updateGrant("c1", "org", "g1",
                new InstanceGrantService.GrantPatch(null, "x", null, false, null)))
                .hasMessage("login_policy must be one of ['allow', 'deny']");
    }

    @Test
    void unbind_existingAndMissingIds_reportsRemovedOnly() {
        // Given
        service.bind("c1", "user", List.of("u1", "u2"), InstanceGrantServiceModule.GrantOptions.defaults());

        // When
        Map<String, Object> result = service.unbind("c1", "user", List.of("u1", "nope", " "));

        // Then
        assertThat(result).containsExactly(Map.entry("removed", List.of("u1")));
        assertThat(service.listSubjectIds("c1", "user")).containsExactly("u2");
    }

    @Test
    void listInstancesFor_mixedGrants_returnsActiveClustersPerRequestedId() {
        // Given active, disabled and expired grants
        service.bind("c1", "user", List.of("u1"), InstanceGrantServiceModule.GrantOptions.defaults());
        service.bind("c2", "user", List.of("u1"), options("deny", FUTURE, true));
        service.bind("c3", "user", List.of("u1"), options("allow", null, false));
        service.bind("c4", "user", List.of("u1", "u3"), options("allow", PAST, true));

        // When
        Map<String, List<String>> out = service.listInstancesFor("user", List.of(" u1", "u2", " "));

        // Then disabled/expired grants are skipped; deny grants still count as bindings
        assertThat(out.keySet()).containsExactly("u1", "u2");
        assertThat(out.get("u1")).containsExactlyInAnyOrder("c1", "c2");
        assertThat(out.get("u2")).isEmpty();
        assertThat(service.listInstancesFor("user", List.of(" "))).isEmpty();
    }

    @Test
    void isAdmitted_allowAndDenyCombinations_denyWins() {
        // Given a user allow grant and one deny org grant on c1, an expired deny on c2
        service.bind("c1", "user", List.of("u1"), InstanceGrantServiceModule.GrantOptions.defaults());
        service.bind("c1", "org", List.of("g-deny"), options("deny", null, true));
        service.bind("c1", "org", List.of("g-off"), options("deny", null, false));
        service.bind("c2", "org", List.of("g-deny"), options("deny", PAST, true));
        service.bind("c2", "org", List.of("g-allow"), options("allow", FUTURE, true));

        // When / Then
        assertThat(service.isAdmitted("c1", "u1", Set.of())).isTrue();
        assertThat(service.isAdmitted("c1", "u1", Set.of("g-deny"))).isFalse();
        assertThat(service.isAdmitted("c1", "u1", Set.of("g-off"))).isTrue();
        assertThat(service.isAdmitted("c1", "u2", Set.of("g-off"))).isFalse();
        assertThat(service.isAdmitted("c2", "u2", Set.of("g-deny", "g-allow"))).isTrue();
        assertThat(service.isAdmitted("c3", "u1", Set.of())).isFalse();
    }

    @Test
    void gatewayBindingService_fixedSubjectType_delegatesToGrantService() {
        // Given user and org gateway views
        GatewayBindingService users = InstanceGrantServiceModule.userGatewayService(handler);
        GatewayBindingService orgs = InstanceGrantServiceModule.orgGatewayService(handler);

        // When
        users.bind("c1", List.of("u1"), InstanceGrantServiceModule.GrantOptions.defaults());
        orgs.bind("c1", List.of("g1"), InstanceGrantServiceModule.GrantOptions.defaults());
        orgs.updateGrant("c1", "g1", new InstanceGrantService.GrantPatch(null, "deny", null, false, null));

        // Then
        assertThat(users.listMembers("c1")).containsExactly("u1");
        assertThat(orgs.listMembers("c1")).containsExactly("g1");
        assertThat(orgs.listGrants("c1")).extracting(g -> g.get("login_policy")).containsExactly("deny");
        assertThat(users.listInstancesFor(List.of("u1"))).containsEntry("u1", List.of("c1"));
        assertThat(orgs.unbind("c1", List.of("g1"))).containsEntry("removed", List.of("g1"));
        assertThat(orgs.listMembers("c1")).isEmpty();
    }

    @Test
    void autoBindFromMatchExpr_equalityBinds_writesGrantsOnce() {
        // Given a match expression with user and group equality binds and a negated group
        InstanceGrantServiceModule module = new InstanceGrantServiceModule(handler);

        // When applied twice
        module.autoBindFromMatchExpr("c1", "group_id == 'g1' or user_id == 'u1' or group_id not in ('g2')");
        module.autoBindFromMatchExpr("c1", "group_id == 'g1'");

        // Then one grant per positive bind
        assertThat(service.listSubjectIds("c1", "org")).containsExactly("g1");
        assertThat(service.listSubjectIds("c1", "user")).containsExactly("u1");
    }

    @Test
    void ensureInstanceGrant_blankSubject_isIgnored() {
        // Given
        InstanceGrantServiceModule module = new InstanceGrantServiceModule(handler);

        // When
        module.ensureInstanceGrant(handler, "c1", "user", "   ");

        // Then
        assertThat(service.listGrants("c1", "user")).isEmpty();
    }

    @Test
    void isAdmitted_expiryAgainstInjectedClock_followsClockNotWallTime() {
        // Given a grant expiring at 2026-06-01T12:00:00Z and services whose clocks sit either side of it
        Clock before = Clock.fixed(Instant.parse("2026-06-01T11:59:59Z"), ZoneOffset.UTC);
        Clock at = Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneOffset.UTC);
        OffsetDateTime expiry = OffsetDateTime.parse("2026-06-01T12:00:00Z");
        new InstanceGrantService(handler, before).bind("c1", "user", List.of("u1"), options("allow", expiry, true));

        // When / Then: admitted before the expiry, rejected at it (expiry <= now)
        assertThat(new InstanceGrantService(handler, before).isAdmitted("c1", "u1", Set.of())).isTrue();
        assertThat(new InstanceGrantService(handler, at).isAdmitted("c1", "u1", Set.of())).isFalse();
        assertThat(new InstanceGrantService(handler, before).listInstancesFor("user", List.of("u1")))
                .containsEntry("u1", List.of("c1"));
        assertThat(new InstanceGrantService(handler, at).listInstancesFor("user", List.of("u1")))
                .containsEntry("u1", List.of());
    }

    @Test
    void bindAndUpdate_timestamps_comeFromInjectedClock() {
        // Given services on fixed clocks
        Clock created = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
        Clock updated = Clock.fixed(Instant.parse("2026-02-03T04:05:06Z"), ZoneOffset.UTC);
        new InstanceGrantService(handler, created).bind("c1", "user", List.of("u1"),
                InstanceGrantServiceModule.GrantOptions.defaults());

        // When updating later
        Map<String, Object> out = new InstanceGrantService(handler, updated).updateGrant("c1", "user", "u1",
                new InstanceGrantService.GrantPatch(false, null, null, false, null)).orElseThrow();

        // Then created_at / updated_at carry the clock times
        assertThat(out.get("created_at")).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(out.get("updated_at")).isEqualTo("2026-02-03T04:05:06Z");
    }
}
