/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

/**
 * Port of identity_center/schemas/federation_schemas.py {@code FederationBrowserConfiguration}.
 *
 * @param connectionId connection id
 * @param flow login flow
 * @param authority OIDC authority URL
 * @param clientId OIDC client id
 * @param scope requested scopes
 * @param automaticSilentRenew whether the browser renews tokens silently
 * @since 2026-12-18
 */
public record FederationBrowserConfiguration(
        String connectionId,
        String flow,
        String authority,
        String clientId,
        String scope,
        boolean automaticSilentRenew) {
}
