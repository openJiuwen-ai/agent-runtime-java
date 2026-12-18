/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Port of service/tests/unit_tests/test_federation_core.py (transport-neutral federation
 * contracts). The two Python cases rejecting synchronous provider/store methods have no Java
 * counterpart because the type system enforces the contract.
 *
 * @since 2026-12-18
 */
class FederationCoordinatorTest {
    private static FederationConnection connection() {
        return new FederationConnection("enterprise-a", "https://idp.enterprise-a.example", "virtual-org-a",
            "Enterprise A");
    }

    private static ExternalIdentity identity(String issuer) {
        return new ExternalIdentity("enterprise-a", issuer == null ? "https://idp.enterprise-a.example" : issuer,
            "employee-10086", "Enterprise Alice");
    }

    private static final class Provider extends FederationProvider {
        private final ExternalIdentity identity;

        Provider(ExternalIdentity identity) {
            this.identity = identity == null ? identity(null) : identity;
        }

        @Override
        public String beginLogin(FederationConnection conn, String authorizationRequestId) {
            return "https://idp.example/login?request=" + authorizationRequestId;
        }

        @Override
        public FederationAuthenticationResult consumeCallback(FederationConnection conn, Map<String, String> params) {
            return new FederationAuthenticationResult(params.get("authorization_request_id"), identity);
        }
    }

    private static final class Store extends FederatedIdentityStore {
        private final LocalPrincipal principal;

        private int resolveCount;

        private boolean closed;

        Store(LocalPrincipal principal) {
            this.principal = principal;
        }

        @Override
        public LocalPrincipal resolveOrCreate(FederationConnection conn, ExternalIdentity ident) {
            validateBinding(conn, ident);
            resolveCount++;
            return principal != null ? principal : new LocalPrincipal("local-user-1", conn.organizationId(),
                ident.displayName(), null, List.of(conn.defaultRole()));
        }

        @Override
        public Optional<LocalPrincipal> find(String connectionId, String issuer, String externalSubject) {
            return Optional.empty();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static FederationCoordinator coordinator(FederationProvider provider, Store store) {
        return new FederationCoordinator(provider, store, Map.of("enterprise-a", connection()));
    }

    @Test
    void coordinator_loginCallbackResolve_runsInSeparateSteps() {
        // Given
        Store store = new Store(null);
        FederationCoordinator coordinator = coordinator(new Provider(null), store);

        // When
        String loginUrl = coordinator.beginLogin("enterprise-a", "request-1");
        FederationAuthenticationResult authentication = coordinator.consumeCallback("enterprise-a",
            Map.of("authorization_request_id", "request-1"));

        // Then
        assertThat(loginUrl).endsWith("request=request-1");
        assertThat(authentication.authorizationRequestId()).isEqualTo("request-1");
        assertThat(store.resolveCount).isZero();
        LocalPrincipal principal = coordinator.resolveOrCreate("enterprise-a", authentication.identity());
        assertThat(principal.userId()).isEqualTo("local-user-1");
        assertThat(principal.organizationId()).isEqualTo("virtual-org-a");
        assertThat(principal.authSource()).isEqualTo("federated");
        assertThat(store.resolveCount).isEqualTo(1);
    }

    @Test
    void beginLogin_unknownConnection_rejectedBeforeProvider() {
        FederationCoordinator coordinator = coordinator(new Provider(null), new Store(null));
        assertThatThrownBy(() -> coordinator.beginLogin("missing", "request-1"))
            .isInstanceOf(UnknownFederationConnection.class).hasMessageContaining("unknown");
    }

    @Test
    void consumeCallback_untrustedIssuer_rejectedBeforeStore() {
        // Given
        Store store = new Store(null);
        FederationCoordinator coordinator = coordinator(new Provider(identity("https://attacker.example")), store);

        // When / Then
        assertThatThrownBy(() -> coordinator.consumeCallback("enterprise-a",
            Map.of("authorization_request_id", "request-1")))
            .isInstanceOf(FederationBindingError.class).hasMessageContaining("issuer");
        assertThat(store.resolveCount).isZero();
    }

    @Test
    void resolveOrCreate_principalFromOtherOrganization_rejected() {
        // Given
        Store store = new Store(new LocalPrincipal("local-user-1", "another-organization", "Enterprise Alice", null,
            List.of("member")));
        FederationCoordinator coordinator = coordinator(new Provider(null), store);

        // When / Then
        assertThatThrownBy(() -> coordinator.resolveOrCreate("enterprise-a", identity(null)))
            .isInstanceOf(FederationBindingError.class).hasMessageContaining("organization_id");
    }

    @Test
    void beginLogin_blankAuthorizationRequestId_rejected() {
        FederationCoordinator coordinator = coordinator(new Provider(null), new Store(null));
        assertThatThrownBy(() -> coordinator.beginLogin("enterprise-a", "  "))
            .isInstanceOf(FederationError.class).hasMessageContaining("must not be empty");
    }

    @Test
    void close_coordinator_closesStore() {
        // Given
        Store store = new Store(null);

        // When
        coordinator(new Provider(null), store).close();

        // Then
        assertThat(store.closed).isTrue();
    }

    @Test
    void constructor_mappingKeyMismatch_rejected() {
        assertThatThrownBy(() -> new FederationCoordinator(new Provider(null), new Store(null),
            Map.of("alias", connection())))
            .isInstanceOf(FederationError.class).hasMessageContaining("mapping key");
    }

    @Test
    void domainRecords_emptyRequiredField_rejected() {
        assertThatThrownBy(() -> new FederationConnection("", "i", "o", "n"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("connection_id");
        assertThat(connection().defaultRole()).isEqualTo("member");
        assertThat(new FederationError("x")).isInstanceOf(IllegalArgumentException.class);
    }
}
