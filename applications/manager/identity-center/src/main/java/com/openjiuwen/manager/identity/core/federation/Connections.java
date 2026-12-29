/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcTokenVerifier;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.service.FederationConnection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Port of identity_center/core/federation/connections.py.
 *
 * <p>Explicit connection assembly for reusable federation providers: file connections take precedence, the legacy
 * single-connection environment settings remain supported, and the development demo connection is appended when
 * enabled. Both functions receive the settings explicitly (as in Python), so they are static.
 */
public final class Connections {

    /** Reserved connection id of the development demo provider. */
    public static final String DEMO_CONNECTION_ID = "enterprise-demo";

    private Connections() {
    }

    /**
     * Loads the OIDC connections from {@code IDENTITY_FEDERATION_CONFIG_FILE} or the environment settings.
     *
     * @param settings Identity Center settings
     * @return the OIDC connections, empty when OIDC is not configured
     * @throws IllegalArgumentException when the file is invalid or connection ids are duplicated or reserved
     * @throws UncheckedIOException when the file cannot be read
     */
    public static List<OidcConnectionConfig> loadOidcConnections(Settings settings) {
        String file = settings.federationConfigFile();
        if (file != null && !file.isEmpty()) {
            ConnectionFile config;
            try {
                config = ConnectionFile.modelValidateJson(Files.readString(Path.of(file), StandardCharsets.UTF_8));
            } catch (IOException exc) {
                throw new UncheckedIOException("cannot read federation config file", exc);
            }
            List<String> ids = new ArrayList<>();
            for (OidcConnectionConfig connection : config.connections()) {
                ids.add(connection.connectionId());
            }
            if (ids.size() != new HashSet<>(ids).size() || ids.contains(DEMO_CONNECTION_ID)) {
                throw new IllegalArgumentException("federation connection IDs must be unique and non-reserved");
            }
            return config.connections();
        }
        return settings.federationOidcEnabled() ? List.of(OidcConnectionConfig.fromSettings(settings)) : List.of();
    }

    /**
     * Builds every trusted federation registration ({@code _configured_federations}).
     *
     * @param settings Identity Center settings
     * @param handler Identity Center database handler (server-code providers keep login state there)
     * @return the registrations, OIDC connections first and the demo connection last
     * @throws IllegalArgumentException when the configuration is invalid
     */
    public static List<ConfiguredFederation> configuredFederations(Settings settings, SQLAlchemyHandler handler) {
        List<ConfiguredFederation> registrations = new ArrayList<>();
        for (OidcConnectionConfig options : loadOidcConnections(settings)) {
            OidcFederationProvider provider = OidcConnectionConfig.FLOW_SERVER_CODE.equals(options.flow())
                    ? new OidcFederationProvider(handler, options) : null;
            OidcTokenVerifier verifier = provider != null ? provider : new OidcTokenVerifier(options);
            registrations.add(new ConfiguredFederation(
                    new FederationConnection(
                            options.connectionId(),
                            options.issuer(),
                            options.organizationId(),
                            options.name(),
                            "member"),
                    "oidc",
                    provider,
                    verifier,
                    options,
                    options.flow(),
                    List.of()));
        }
        if (!settings.federationDemoEnabled()) {
            return List.copyOf(registrations);
        }
        FederationConnection connection = new FederationConnection(
                DEMO_CONNECTION_ID,
                "https://idp.enterprise-demo.example",
                "federated-enterprise-demo",
                "Enterprise Demo SSO",
                "member");
        String adminGroup = settings.federationDemoAdminGroup() == null
                ? "" : IdentityCenterFederatedIdentityStore.pyStrip(settings.federationDemoAdminGroup());
        List<FederationRoleMapping> roleMappings = adminGroup.isEmpty()
                ? List.of() : List.of(new FederationRoleMapping("groups", adminGroup, "admin"));
        registrations.add(new ConfiguredFederation(
                connection,
                "demo",
                new DemoFederationProvider(settings.federationPublicPathPrefix()),
                null,
                null,
                ConfiguredFederation.DEFAULT_FLOW,
                roleMappings));
        Set<String> ids = new HashSet<>();
        for (ConfiguredFederation item : registrations) {
            ids.add(item.connection().connectionId());
        }
        if (ids.size() != registrations.size()) {
            throw new IllegalArgumentException("federation connection IDs must be unique");
        }
        return List.copyOf(registrations);
    }
}
