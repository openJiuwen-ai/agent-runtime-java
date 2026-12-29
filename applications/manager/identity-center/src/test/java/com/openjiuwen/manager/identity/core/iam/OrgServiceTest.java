/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.iam;

import static com.openjiuwen.manager.identity.core.iam.IamTestDb.m;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Tests of {@link OrgService} (port of identity_center/core/iam/services.py {@code OrgService}).
 *
 * <p>The Python suite only covers {@code OrgService.delete} on an org bound to a federation connection
 * ({@code test_federation_store.py::test_iam_preserves_connection_org_and_cleans_deleted_virtual_user}); the other
 * cases pin the Python behaviour of the service line by line on a temporary SQLite identity database.
 *
 * @since 2026-12-18
 */
class OrgServiceTest {
    @TempDir
    Path tmp;

    private DbHandler handler;

    private OrgService orgs;

    private UserService users;

    @BeforeEach
    void setUp() {
        handler = IamTestDb.open(tmp);
        orgs = new OrgService(handler, IamTestDb.CLOCK);
        users = new UserService(handler, IamTestDb.CLOCK);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private OrgService orgsAt(String instant) {
        return new OrgService(handler, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @SuppressWarnings("unchecked")
    private static List<String> groupIds(Map<String, Object> page) {
        return ((List<Map<String, Object>>) page.get("items")).stream()
                .map(o -> (String) o.get("group_id")).toList();
    }

    @Test
    void create_explicitId_storesStrippedNameAndReturnsProjection() {
        // Given: an empty directory
        // When: an org is created with padded id and name
        Map<String, Object> org = orgs.create("  eng  ", "  Engineering  ");

        // Then: the projection has exactly the Python keys, stripped values and ISO timestamps
        assertThat(org).containsOnlyKeys("group_id", "display_name", "status", "created_at", "updated_at");
        assertThat(org).containsEntry("group_id", "eng").containsEntry("display_name", "Engineering")
                .containsEntry("status", "active").containsEntry("created_at", IamTestDb.NOW_ISO)
                .containsEntry("updated_at", IamTestDb.NOW_ISO);
        assertThat(orgs.get("eng")).contains(org);
    }

    @Test
    void create_blankId_generatesUuid4() {
        // Given / When: an org without a group id
        Map<String, Object> org = orgs.create("   ", "Generated");

        // Then: a UUID4 string is used
        assertThat((String) org.get("group_id"))
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    @Test
    void create_duplicateOrInvalidId_raisesValueError() {
        // Given: an existing org
        orgs.create("eng", "Engineering");

        // When / Then: duplicates and invalid ids raise the Python messages
        assertThatThrownBy(() -> orgs.create("eng", "Again"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("org already exists: eng");
        assertThatThrownBy(() -> orgs.create("bad id", "X"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("group_id may only contain letters, digits, underscore and hyphen");
        assertThatThrownBy(() -> orgs.create("a".repeat(65), "X"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("group_id must be at most 64 characters");
    }

    @Test
    void list_noSearch_pagesWithClampAndDefaultCreatedAtAscending() {
        // Given: three orgs created at increasing times
        orgsAt("2026-01-01T00:00:03Z").create("c", "Gamma");
        orgsAt("2026-01-01T00:00:01Z").create("a", "Alpha");
        orgsAt("2026-01-01T00:00:02Z").create("b", "Beta");

        // When: listing with an out-of-range page and page size
        Map<String, Object> all = orgs.list(0, 1000);
        Map<String, Object> second = orgs.list(2, 2);

        // Then: page/page_size are clamped, default order is created_at ascending
        assertThat(all).containsEntry("page", 1).containsEntry("page_size", 200).containsEntry("total", 3L);
        assertThat(groupIds(all)).containsExactly("a", "b", "c");
        assertThat(groupIds(second)).containsExactly("c");
        assertThat(second).containsEntry("page", 2).containsEntry("page_size", 2);
    }

    @Test
    void list_sortAndStatus_applyValidSortElseDefault() {
        // Given: three orgs, one disabled
        orgsAt("2026-01-01T00:00:01Z").create("b", "Beta");
        orgsAt("2026-01-01T00:00:02Z").create("a", "Alpha");
        orgsAt("2026-01-01T00:00:03Z").create("c", "Gamma");
        orgs.update("c", null, "disabled");

        // When / Then: a valid sort is applied, an unknown field or order falls back to created_at
        assertThat(groupIds(orgs.list(1, 50, null, null, "group_id", "DESC"))).containsExactly("c", "b", "a");
        assertThat(groupIds(orgs.list(1, 50, null, null, "unknown", "desc"))).containsExactly("b", "a", "c");
        assertThat(groupIds(orgs.list(1, 50, null, null, "group_id", "sideways"))).containsExactly("b", "a", "c");
        Map<String, Object> active = orgs.list(1, 50, null, " active ", null, null);
        assertThat(groupIds(active)).containsExactly("b", "a");
        assertThat(active).containsEntry("total", 2L);
    }

    @Test
    void list_search_matchesIdOrNameCaseInsensitivelyAndPagesInMemory() {
        // Given: orgs with different ids and names
        orgsAt("2026-01-01T00:00:01Z").create("eng-core", "Core");
        orgsAt("2026-01-01T00:00:02Z").create("ops", "Engineering Ops");
        orgsAt("2026-01-01T00:00:03Z").create("sales", "Sales");

        // When: searching "ENG" with page size 1
        Map<String, Object> first = orgs.list(1, 1, "  ENG ", null, null, null);
        Map<String, Object> beyond = orgs.list(5, 1, "eng", null, null, null);

        // Then: total counts all matches; the page is sliced after filtering
        assertThat(groupIds(first)).containsExactly("eng-core");
        assertThat(first).containsEntry("total", 2L).containsEntry("page", 1).containsEntry("page_size", 1);
        assertThat(groupIds(beyond)).isEmpty();
        assertThat(beyond).containsEntry("total", 2L);
    }

    @Test
    void update_existingOrg_stripsFieldsAndRefreshesUpdatedAt() {
        // Given: an org created earlier
        orgsAt("2026-01-01T00:00:00Z").create("eng", "Engineering");

        // When: only the display name is updated
        Map<String, Object> updated = orgs.update("eng", "  Eng  ", null).orElseThrow();

        // Then: status is kept, updated_at advances, created_at stays
        assertThat(updated).containsEntry("display_name", "Eng").containsEntry("status", "active")
                .containsEntry("created_at", "2026-01-01T00:00:00Z").containsEntry("updated_at", IamTestDb.NOW_ISO);
        assertThat(orgs.update("missing", "x", null)).isEmpty();
        assertThat(orgs.get("missing")).isEmpty();
    }

    @Test
    void delete_reservedMissingAndBound_followPythonRules() {
        // Given: an org bound to a federation connection
        orgs.create("federated-enterprise-demo", "Enterprise");
        IamTestDb.insertConnection(handler, "demo", "federated-enterprise-demo");

        // When / Then: reserved org raises, missing org returns false, bound org raises
        assertThatThrownBy(() -> orgs.delete(IdentityModels.NO_ORG_GROUP_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cannot delete the reserved '无组织' org");
        assertThat(orgs.delete("missing")).isFalse();
        assertThatThrownBy(() -> orgs.delete("federated-enterprise-demo"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("federation connection")
                .hasMessage("cannot delete an org bound to a federation connection");
        assertThat(handler.countRecords(IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName(), Map.of())).isEqualTo(1);
    }

    @Test
    void delete_unboundOrg_removesOrgAndItsMemberships() {
        // Given: an org with one member and another org with the same member
        orgs.create("eng", "Engineering");
        orgs.create("ops", "Operations");
        users.create(null, "Alice", false, "alice", "pw");
        orgs.addMembers("eng", List.of("alice"));
        orgs.addMembers("ops", List.of("alice"));

        // When: the first org is deleted
        boolean deleted = orgs.delete("eng");

        // Then: only its membership rows are gone
        assertThat(deleted).isTrue();
        assertThat(orgs.get("eng")).isEmpty();
        assertThat(users.listOrgIds("alice")).containsExactly("ops");
    }

    @Test
    void addMembers_validatesAndIsIdempotent() {
        // Given: an org and two users
        orgs.create("eng", "Engineering");
        users.create(null, "Alice", false, "alice", "pw");
        users.create(null, "Bob", false, "bob", "pw");

        // When: adding with blanks and a duplicate, then adding again
        List<String> added = orgs.addMembers("eng", Arrays.asList(" alice ", "", null, "bob", "alice"));
        List<String> again = orgs.addMembers("eng", List.of("alice"));

        // Then: only new memberships are reported
        assertThat(added).containsExactly("alice", "bob");
        assertThat(again).isEmpty();
        assertThatThrownBy(() -> orgs.addMembers(IdentityModels.NO_ORG_GROUP_ID, List.of("alice")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("cannot add members to the no-org group");
        assertThatThrownBy(() -> orgs.addMembers("missing", List.of("alice")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("org not found: missing");
        assertThatThrownBy(() -> orgs.addMembers("eng", List.of("ghost")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("user not found: ghost");
    }

    @Test
    void listMembers_orgAndNoOrg_returnUserProjections() {
        // Given: alice in eng, bob without any org
        orgs.create("eng", "Engineering");
        users.create(null, "Alice", false, "alice", "pw");
        users.create(null, "Bob", false, "bob", "pw");
        orgs.addMembers("eng", List.of("alice"));

        // When
        List<Map<String, Object>> members = orgs.listMembers("eng");
        List<Map<String, Object>> noOrg = orgs.listMembers(IdentityModels.NO_ORG_GROUP_ID);

        // Then: the user projection (no username/group_ids) is returned
        assertThat(members).hasSize(1);
        assertThat(members.get(0)).containsOnlyKeys("user_id", "display_name", "is_admin", "status", "created_at",
                "updated_at").containsEntry("user_id", "alice").containsEntry("is_admin", false);
        assertThat(noOrg).extracting(u -> u.get("user_id")).containsExactly("bob");
        assertThat(orgs.listMembers("missing")).isEmpty();
    }

    @Test
    void removeMember_noOrgRaisesOtherwiseAlwaysTrue() {
        // Given: alice in eng
        orgs.create("eng", "Engineering");
        users.create(null, "Alice", false, "alice", "pw");
        orgs.addMembers("eng", List.of("alice"));

        // When / Then
        assertThatThrownBy(() -> orgs.removeMember(IdentityModels.NO_ORG_GROUP_ID, "alice"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cannot remove members from the no-org group");
        assertThat(orgs.removeMember("eng", "alice")).isTrue();
        assertThat(orgs.removeMember("eng", "nobody")).isTrue();
        assertThat(handler.countRecords(IdentityModels.IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF.tableName(),
                m("group_id", "eng"))).isZero();
    }
}
