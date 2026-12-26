/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.iam;

import static com.openjiuwen.manager.identity.core.iam.IamTestDb.m;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.identity.core.auth.Password;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of {@link UserService} (port of identity_center/core/iam/services.py {@code UserService}).
 *
 * <p>Ports {@code test_federation_store.py::test_iam_preserves_connection_org_and_cleans_deleted_virtual_user}
 * with the federated login replaced by the rows it writes (the virtual user, its federated identity, login code
 * and membership in the connection org); the other cases pin the Python behaviour of the service.
 *
 * @since 2026-12-18
 */
class UserServiceTest {
    private static final String AUTH_IDENTITY = IdentityModels.AUTH_IDENTITY_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private DbHandler handler;

    private UserService users;

    private OrgService orgs;

    @BeforeEach
    void setUp() {
        handler = IamTestDb.open(tmp);
        users = new UserService(handler, IamTestDb.CLOCK);
        orgs = new OrgService(handler, IamTestDb.CLOCK);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    @SuppressWarnings("unchecked")
    private static List<String> userIds(Map<String, Object> page) {
        return ((List<Map<String, Object>>) page.get("items")).stream()
                .map(o -> (String) o.get("user_id")).toList();
    }

    private String credentialOf(String userId) {
        return (String) handler.listRecords(AUTH_IDENTITY, m("user_id", userId)).get(0).get("credential");
    }

    @Test
    void create_withoutUserId_usesUsernameForcesNonAdminAndHashesPassword() {
        // Given: an empty directory
        // When: a user is created as "admin" without an explicit user id
        Map<String, Object> created = users.create(null, "  Alice  ", true, " alice ", "s3cret");

        // Then: user_id = username, is_admin is false, local identity metadata, no credentials exposed
        assertThat(created).containsOnlyKeys("user_id", "display_name", "is_admin", "status", "created_at",
                "updated_at", "username", "identity_provider", "group_ids");
        assertThat(created).containsEntry("user_id", "alice").containsEntry("display_name", "Alice")
                .containsEntry("is_admin", false).containsEntry("status", "active")
                .containsEntry("username", "alice").containsEntry("identity_provider", "local")
                .containsEntry("created_at", IamTestDb.NOW_ISO).containsEntry("group_ids", List.of());
        String credential = credentialOf("alice");
        assertThat(credential).isNotEqualTo("s3cret");
        assertThat(Password.verifyPassword("s3cret", credential)).isTrue();
    }

    @Test
    void create_explicitUserIdAndConflicts_raiseValueErrors() {
        // Given: an existing user u1 with username alice
        users.create("u1", "Alice", false, "alice", "pw");

        // When / Then
        assertThat(users.get("u1").orElseThrow()).containsEntry("username", "alice");
        assertThatThrownBy(() -> users.create("u1", "X", false, "other", "pw"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("user already exists: u1");
        assertThatThrownBy(() -> users.create("u2", "X", false, "alice", "pw"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("username already taken: alice");
        assertThatThrownBy(() -> users.create(null, "X", false, "bad name", "pw"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("username may only contain letters, digits, underscore and hyphen");
        assertThatThrownBy(() -> users.create("bad id", "X", false, "fine", "pw"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("user_id may only contain letters, digits, underscore and hyphen");
        assertThatThrownBy(() -> users.create(null, "X", false, "  ", "pw"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("username is required");
    }

    @Test
    void get_federatedUserWithoutLocalIdentity_reportsFederatedProvider() {
        // Given: a virtual user without a local identity
        IamTestDb.insertUser(handler, "fed-1", "Federated", OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0,
                ZoneOffset.UTC));

        // When
        Map<String, Object> user = users.get("fed-1").orElseThrow();

        // Then: username is null (key present), provider is federated
        assertThat(user).containsEntry("username", null).containsEntry("identity_provider", "federated")
                .containsEntry("created_at", "2026-01-01T00:00:00Z");
        assertThat(users.get("missing")).isEmpty();
    }

    @Test
    void getByLocalUsername_resolvesOnlyLocalIdentities() {
        // Given: alice (user id u1) and a federated user
        users.create("u1", "Alice", false, "alice", "pw");

        // When / Then
        assertThat(users.getByLocalUsername(" alice ").orElseThrow()).containsEntry("user_id", "u1");
        assertThat(users.getByLocalUsername("nobody")).isEmpty();
        assertThatThrownBy(() -> users.getByLocalUsername("bad/name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("username may only contain letters, digits, underscore and hyphen");
    }

    @Test
    void update_fieldsAndPassword_ignoresIsAdminAndKeepsUnsetFields() {
        // Given: alice
        users.create(null, "Alice", false, "alice", "old");
        String oldCredential = credentialOf("alice");

        // When: update with is_admin=true and an empty password
        Map<String, Object> first = users.update("alice", "  Al  ", true, null, "").orElseThrow();

        // Then: is_admin is not writable and the password is untouched
        assertThat(first).containsEntry("display_name", "Al").containsEntry("is_admin", false)
                .containsEntry("status", "active");
        assertThat(credentialOf("alice")).isEqualTo(oldCredential);

        // When: status and password change
        Map<String, Object> second = users.update("alice", null, null, " disabled ", "new").orElseThrow();

        // Then
        assertThat(second).containsEntry("display_name", "Al").containsEntry("status", "disabled");
        assertThat(Password.verifyPassword("new", credentialOf("alice"))).isTrue();
        assertThat(handler.countRecords(AUTH_IDENTITY, m("user_id", "alice"))).isEqualTo(1);
        assertThat(users.update("missing", "x", null, null, "pw")).isEmpty();
    }

    @Test
    void update_passwordForFederatedUser_createsLocalIdentityNamedAfterUserId() {
        // Given: a user without a local identity
        IamTestDb.insertUser(handler, "fed-1", "Federated", OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0,
                ZoneOffset.UTC));

        // When: a password is set
        Map<String, Object> user = users.update("fed-1", null, null, null, "pw").orElseThrow();

        // Then: a local identity with external_subject = user_id exists
        assertThat(user).containsEntry("username", "fed-1").containsEntry("identity_provider", "local");
        Map<String, Object> identity = handler.listRecords(AUTH_IDENTITY, m("user_id", "fed-1")).get(0);
        assertThat(identity).containsEntry("provider", "local").containsEntry("external_subject", "fed-1");
    }

    @Test
    void delete_virtualUser_cleansDependentRowsAndKeepsConnectionOrg() {
        // Given: the connection org (bound to a federation connection) and a federated virtual user in it
        orgs.create("federated-enterprise-demo", "Enterprise");
        IamTestDb.insertConnection(handler, "demo", "federated-enterprise-demo");
        IamTestDb.insertUser(handler, "fed-user", "Enterprise Delete Test", OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0,
                ZoneOffset.UTC));
        orgs.addMembers("federated-enterprise-demo", List.of("fed-user"));
        OffsetDateTime now = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        Map<String, Object> fed = new LinkedHashMap<>();
        fed.put("connection_id", "demo");
        fed.put("issuer", "https://issuer.test");
        fed.put("external_subject", "employee-delete");
        fed.put("identity_key", "k".repeat(64));
        fed.put("user_id", "fed-user");
        fed.put("attributes", Map.of("employee_id", "employee-delete"));
        fed.put("first_login_at", now);
        fed.put("last_login_at", now);
        fed.put("created_at", now);
        fed.put("updated_at", now);
        handler.create(IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.tableName(), fed);
        Map<String, Object> code = new LinkedHashMap<>();
        code.put("code_hash", "h".repeat(64));
        code.put("user_id", "fed-user");
        code.put("expires_at", now);
        code.put("created_at", now);
        code.put("updated_at", now);
        handler.create(IdentityModels.FEDERATION_LOGIN_CODE_TABLE_DEF.tableName(), code);

        // When: the org delete is attempted and the user is deleted
        assertThatThrownBy(() -> orgs.delete("federated-enterprise-demo"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("federation connection");
        boolean deleted = users.delete("fed-user");

        // Then: the user and every dependent row are gone, the connection org stays
        assertThat(deleted).isTrue();
        assertThat(handler.countRecords(IdentityModels.IDENTITY_USER_TABLE_DEF.tableName(), Map.of())).isZero();
        assertThat(handler.countRecords(IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.tableName(), Map.of())).isZero();
        assertThat(handler.countRecords(IdentityModels.FEDERATION_LOGIN_CODE_TABLE_DEF.tableName(), Map.of()))
                .isZero();
        assertThat(handler.countRecords(IdentityModels.IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF.tableName(),
                Map.of())).isZero();
        assertThat(handler.countRecords(IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName(), Map.of())).isEqualTo(1);
        assertThat(users.delete("fed-user")).isFalse();
    }

    @Test
    void delete_localUser_removesIdentityAndSessions() {
        // Given: alice with a refresh session
        users.create(null, "Alice", false, "alice", "pw");
        OffsetDateTime now = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("refresh_token", "rt-1");
        session.put("user_id", "alice");
        session.put("expires_at", now);
        session.put("created_at", now);
        session.put("updated_at", now);
        handler.create(IdentityModels.AUTH_SESSION_TABLE_DEF.tableName(), session);

        // When
        assertThat(users.delete("alice")).isTrue();

        // Then
        assertThat(handler.countRecords(AUTH_IDENTITY, Map.of())).isZero();
        assertThat(handler.countRecords(IdentityModels.AUTH_SESSION_TABLE_DEF.tableName(), Map.of())).isZero();
    }

    @Test
    void setOrgs_replacesBindingsAndReturnsSortedTarget() {
        // Given: alice in "b" and "c"
        users.create(null, "Alice", false, "alice", "pw");
        orgs.create("a", "A");
        orgs.create("b", "B");
        orgs.create("c", "C");
        users.setOrgs("alice", List.of("c", "b"));

        // When: the target set becomes {a, b} (with blanks and duplicates)
        List<String> result = users.setOrgs("alice", Arrays.asList(" b ", "a", "", null, "a"));

        // Then
        assertThat(result).containsExactly("a", "b");
        assertThat(users.listOrgIds("alice")).containsExactlyInAnyOrder("a", "b");
        assertThat(users.get("alice").orElseThrow().get("group_ids")).asList().containsExactlyInAnyOrder("a", "b");
        assertThatThrownBy(() -> users.setOrgs("ghost", List.of("a")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("user not found: ghost");
        assertThatThrownBy(() -> users.setOrgs("alice", List.of("a", "zzz")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("org not found: zzz");
        assertThat(users.listOrgIds("alice")).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void list_filtersSearchAndSort_matchPython() {
        // Given: two local users and a disabled one
        users.create(null, "Zed", false, "alice", "pw");
        users.create(null, "Bob Builder", false, "bob", "pw");
        users.create(null, "Carol", false, "carol", "pw");
        users.update("carol", null, null, "disabled", null);

        // When / Then: status, is_admin, search and sort behave as in Python
        assertThat(userIds(users.list(1, 50, new UserService.ListOptions(null, "active", null, null, null))))
                .containsExactly("alice", "bob");
        assertThat(userIds(users.list(1, 50, new UserService.ListOptions(null, null, true, null, null)))).isEmpty();
        assertThat(userIds(users.list(1, 50, new UserService.ListOptions(null, null, false, "user_id", "desc"))))
                .containsExactly("carol", "bob", "alice");
        Map<String, Object> search = users.list(1, 50, new UserService.ListOptions("BUILD", null, null, null, null));
        assertThat(userIds(search)).containsExactly("bob");
        assertThat(search).containsEntry("total", 1L);
        Map<String, Object> page = users.list(-3, 0);
        assertThat(page).containsEntry("page", 1).containsEntry("page_size", 1).containsEntry("total", 3L);
    }
}
