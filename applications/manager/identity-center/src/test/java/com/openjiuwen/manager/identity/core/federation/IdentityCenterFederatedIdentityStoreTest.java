/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.identity.core.auth.IdentityAuthService;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService.CallbackOutcome;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService.TokenIssuers;
import com.openjiuwen.manager.identity.core.iam.OrgService;
import com.openjiuwen.manager.identity.core.iam.UserService;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.manager.identity.security.FederationCode;
import com.openjiuwen.manager.identity.security.JwtKeys;
import com.openjiuwen.manager.identity.security.Tokens;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationBindingError;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.LocalPrincipal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/tests/unit_tests/test_federation_store.py.
 *
 * <p>Transactional federated-identity provisioning on a temporary SQLite database, driven through the demo
 * connection exactly as the Python tests do.
 */
class IdentityCenterFederatedIdentityStoreTest {

    private static final String DEMO = "enterprise-demo";
    private static final String DEMO_ISSUER = "https://idp.enterprise-demo.example";
    private static final String USER_TABLE = IdentityModels.IDENTITY_USER_TABLE_DEF.tableName();
    private static final String ORG_TABLE = IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName();
    private static final String MEMBERSHIP_TABLE = IdentityModels.IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF.tableName();
    private static final String IDENTITY_TABLE = IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.tableName();
    private static final String ROLE_MAPPING_TABLE = IdentityModels.FEDERATION_ROLE_MAPPING_TABLE_DEF.tableName();
    private static final String LOGIN_CODE_TABLE = IdentityModels.FEDERATION_LOGIN_CODE_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private final Clock clock = Clock.systemUTC();
    private SQLiteHandler handler;
    private Settings settings;
    private IdentityFederationService service;
    private TokenIssuers issuers;

    @BeforeEach
    void setUp() {
        String dbPath = tmp.resolve("identity.db").toString();
        handler = new SQLiteHandler(dbPath);
        handler.initDatabase();
        handler.connect();
        new TableInit().initAllTables(handler);
        JwtKeys jwtKeys = new JwtKeys(clock);
        jwtKeys.loadSigningKey(handler);
        settings = settings(dbPath);
        service = IdentityFederationService.create(handler, settings, clock);
        issuers = new TokenIssuers(
                new IdentityAuthService(handler, settings, new Tokens(settings, jwtKeys, clock), clock),
                new FederationCode(jwtKeys));
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.close();
        }
        handler.disconnect();
    }

    private static Settings settings(String dbPath) {
        Map<String, String> values = new HashMap<>();
        values.put("IDENTITY_DB_TYPE", "sqlite");
        values.put("IDENTITY_SQLITE_PATH", dbPath);
        values.put("IDENTITY_FEDERATION_DEMO_ENABLED", "true");
        values.put("IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", "");
        values.put("IDENTITY_SEED_ADMIN", "false");
        values.put("IDENTITY_SEED_USER1", "false");
        return Settings.of(values);
    }

    private static String queryValue(String url, String name) {
        List<String> values = UriComponentsBuilder.fromUriString(url).build().getQueryParams().get(name);
        assertThat(values).isNotEmpty();
        return values.get(0);
    }

    private record Login(String code, LocalPrincipal principal) {
    }

    private Login federatedLogin(String employeeId, String displayName, String groups,
            Map<String, String> extraParameters) {
        String upstream = service.beginLogin(DEMO, "/auth", null, "user");
        String requestId = queryValue(upstream, "authorization_request_id");
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("authorization_request_id", requestId);
        parameters.put("employee_id", employeeId);
        parameters.put("display_name", displayName);
        parameters.put("email", employeeId + "@example.test");
        parameters.put("groups", groups);
        parameters.putAll(extraParameters);
        CallbackOutcome outcome = service.completeCallback(DEMO, parameters, null, null, issuers);
        return new Login(queryValue(outcome.redirectUrl(), "federation_code"), outcome.principal());
    }

    private Login federatedLogin(String employeeId, String displayName) {
        return federatedLogin(employeeId, displayName, "employees", Map.of());
    }

    private long count(String table) {
        return handler.countRecords(table, Map.of());
    }

    @Test
    void roleMappingIndex_name_isMysqlCompatible() {
        // Given / When
        IndexDefinition uniqueIndex = IdentityModels.FEDERATION_ROLE_MAPPING_TABLE_DEF.indexes().get(0);

        // Then
        assertThat(uniqueIndex.name()).isEqualTo("uq_federation_role_mapping_rule");
        assertThat(uniqueIndex.name().length()).isLessThanOrEqualTo(64);
    }

    @Test
    void federatedIdentityIndex_keyLength_isMysqlCompatible() {
        // Given
        IndexDefinition uniqueIndex = IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.indexes().get(0);

        // When
        Map<String, Optional<Integer>> columnLengths = new HashMap<>();
        for (ColumnDefinition column : IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.columns()) {
            columnLengths.put(column.getName(), column.getLength());
        }

        // Then
        assertThat(uniqueIndex.columns()).containsExactly("identity_key");
        assertThat(uniqueIndex.unique()).isTrue();
        assertThat(uniqueIndex.name()).isEqualTo("uq_federated_identity_subject");
        assertThat(uniqueIndex.name().length()).isLessThanOrEqualTo(64);
        int maxKeyBytes = 0;
        for (String columnName : uniqueIndex.columns()) {
            Optional<Integer> columnLength = columnLengths.get(columnName);
            assertThat(columnLength).isPresent();
            maxKeyBytes += columnLength.get() * 4;
        }
        assertThat(maxKeyBytes).isLessThanOrEqualTo(3072);
    }

    @Test
    void resolveOrCreate_repeatedLogin_isIdempotentAndCodeIsOneTime() {
        // Given
        Login first = federatedLogin("employee-10086", "Enterprise Alice");

        // When
        AuthResult tokens = service.exchangeCode(first.code(), "user", null, issuers);
        AuthResult replay = service.exchangeCode(first.code(), "user", null, issuers);
        Login repeated = federatedLogin("employee-10086", "Enterprise Alice Updated");

        // Then
        assertThat(tokens.isError()).isFalse();
        assertThat(tokens.bundle().get("token_type")).isEqualTo("bearer");
        assertThat(replay.error()).isEqualTo("invalid_federation_code");
        assertThat(repeated.principal().userId()).isEqualTo(first.principal().userId());
        assertThat(repeated.principal().organizationId()).isEqualTo("federated-enterprise-demo");
        assertThat(repeated.principal().displayName()).isEqualTo("Enterprise Alice Updated");
        assertThat(repeated.principal().roles()).containsExactly("member");
        assertThat(count(USER_TABLE)).isEqualTo(1);
        assertThat(count(IDENTITY_TABLE)).isEqualTo(1);
        assertThat(count(MEMBERSHIP_TABLE)).isEqualTo(1);
        assertThat(count(ORG_TABLE)).isEqualTo(1);
        assertThat(count(ROLE_MAPPING_TABLE)).isEqualTo(1);
        assertThat(count(LOGIN_CODE_TABLE)).isEqualTo(1);
    }

    @Test
    void resolveOrCreate_subjectsDifferingInCase_createSeparateUsers() {
        // Given / When
        Login uppercase = federatedLogin("Employee-Case", "Uppercase Employee");
        Login lowercase = federatedLogin("employee-case", "Lowercase Employee");

        // Then
        assertThat(uppercase.principal().userId()).isNotEqualTo(lowercase.principal().userId());
        assertThat(count(IDENTITY_TABLE)).isEqualTo(2);
    }

    @Test
    void resolveOrCreate_verifiedAdminGroup_grantsAdminRoleAndNextLoginRevokesIt() {
        // Given / When
        Login administrator = federatedLogin("employee-admin", "Enterprise Administrator",
                "employees, enterprise-admins", Map.of());

        // Then
        assertThat(administrator.principal().roles()).containsExactly("admin", "member");
        Map<String, Object> user = handler.get(USER_TABLE, Map.of("user_id", administrator.principal().userId()))
                .orElseThrow();
        assertThat(isTruthy(user.get("is_admin"))).isFalse();

        // When
        Login ordinaryUser = federatedLogin("employee-admin", "Enterprise Administrator", "employees",
                Map.of("is_admin", "true", "role", "admin"));

        // Then
        assertThat(ordinaryUser.principal().userId()).isEqualTo(administrator.principal().userId());
        assertThat(ordinaryUser.principal().roles()).containsExactly("member");
        user = handler.get(USER_TABLE, Map.of("user_id", ordinaryUser.principal().userId())).orElseThrow();
        assertThat(isTruthy(user.get("is_admin"))).isFalse();
    }

    @Test
    void create_restartedService_keepsReconciledRoleMappingRow() {
        // Given
        List<Map<String, Object>> before = handler.listRecords(ROLE_MAPPING_TABLE, Map.of(), 10, 0);
        assertThat(before).hasSize(1);
        Object originalId = before.get(0).get("id");
        Object originalCreatedAt = before.get(0).get("created_at");

        // When
        service.close();
        service = IdentityFederationService.create(handler, settings, clock);
        List<Map<String, Object>> after = handler.listRecords(ROLE_MAPPING_TABLE, Map.of(), 10, 0);

        // Then
        assertThat(after).hasSize(1);
        assertThat(after.get(0).get("id")).isEqualTo(originalId);
        assertThat(after.get(0).get("created_at")).isEqualTo(originalCreatedAt);
    }

    @Test
    void resolveOrCreate_userIdCollision_rollsBackOrgIdentityAndMembership() {
        // Given
        OffsetDateTime now = Utils.utcNow();
        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("user_id", "fuser_collision");
        existing.put("display_name", "Existing User");
        existing.put("is_admin", false);
        existing.put("status", "active");
        existing.put("created_at", now);
        existing.put("updated_at", now);
        handler.create(USER_TABLE, existing);
        IdentityCenterFederatedIdentityStore store =
                new IdentityCenterFederatedIdentityStore(handler, clock, () -> "collision");
        FederationConnection connection = service.connections().get(0);
        ExternalIdentity identity =
                new ExternalIdentity(DEMO, DEMO_ISSUER, "employee-collision", "Should Roll Back");

        // When / Then
        assertThatThrownBy(() -> store.resolveOrCreate(connection, identity))
                .isInstanceOf(DataAccessException.class);
        assertThat(count(USER_TABLE)).isEqualTo(1);
        assertThat(count(ORG_TABLE)).isZero();
        assertThat(count(IDENTITY_TABLE)).isZero();
        assertThat(count(MEMBERSHIP_TABLE)).isZero();
    }

    @Test
    void delete_federatedUserAndConnectionOrg_preservesOrgAndRecreatesUser() {
        // Given
        Login login = federatedLogin("employee-delete", "Enterprise Delete Test");

        // When / Then
        assertThatThrownBy(() -> new OrgService(handler, clock).delete("federated-enterprise-demo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("federation connection");
        assertThat(new UserService(handler, clock).delete(login.principal().userId())).isTrue();
        assertThat(count(USER_TABLE)).isZero();
        assertThat(count(IDENTITY_TABLE)).isZero();
        assertThat(count(MEMBERSHIP_TABLE)).isZero();
        assertThat(count(ORG_TABLE)).isEqualTo(1);

        Login recreated = federatedLogin("employee-delete", "Enterprise Recreated User");
        assertThat(recreated.principal().userId()).isNotEqualTo(login.principal().userId());
    }

    @Test
    void find_knownAndUnknownSubject_returnsPrincipalOrEmpty() {
        // Given
        Login login = federatedLogin("employee-find", "Enterprise Finder", "enterprise-admins", Map.of());
        IdentityCenterFederatedIdentityStore store = new IdentityCenterFederatedIdentityStore(handler, clock);

        // When
        Optional<LocalPrincipal> found = store.find(DEMO, DEMO_ISSUER, "employee-find");
        Optional<LocalPrincipal> missing = store.find(DEMO, DEMO_ISSUER, "EMPLOYEE-FIND");

        // Then
        assertThat(found).isPresent();
        assertThat(found.get().userId()).isEqualTo(login.principal().userId());
        assertThat(found.get().email()).isEqualTo("employee-find@example.test");
        assertThat(found.get().roles()).containsExactly("admin", "member");
        assertThat(found.get().authSource()).isEqualTo("federated:enterprise-demo");
        assertThat(missing).isEmpty();
    }

    @Test
    void resolveOrCreate_foreignIssuer_raisesBindingError() {
        // Given
        IdentityCenterFederatedIdentityStore store = new IdentityCenterFederatedIdentityStore(handler, clock);
        FederationConnection connection = service.connections().get(0);
        ExternalIdentity identity = new ExternalIdentity(DEMO, "https://other.example", "subject", "Other");

        // When / Then
        assertThatThrownBy(() -> store.resolveOrCreate(connection, identity))
                .isInstanceOf(FederationBindingError.class)
                .hasMessage("external identity issuer does not match trusted issuer");
    }

    @Test
    void externalIdentityKey_lengthPrefixedSha256_matchesPythonDigest() {
        // Given / When
        String key = IdentityCenterFederatedIdentityStore.externalIdentityKey(
                DEMO, DEMO_ISSUER, "employee-10086");

        // Then: value computed with the Python _external_identity_key for the same inputs.
        assertThat(key).isEqualTo("786be37cdcd2d89f2cf379ca7ea1642589d72fb1e08f2a9aaa076a9042d7daf8");
        assertThat(IdentityCenterFederatedIdentityStore.externalIdentityKey("ab", "", "c"))
                .isNotEqualTo(IdentityCenterFederatedIdentityStore.externalIdentityKey("a", "b", "c"));
    }

    private static boolean isTruthy(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return value != null;
    }
}
