/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/auth/federation/provider.py (FederationAuthenticationResult): a validated
 * external identity and the local authorization request it serves.
 *
 * @param authorizationRequestId local authorization request id
 * @param identity validated identity
 * @since 2026-12-18
 */
public record FederationAuthenticationResult(String authorizationRequestId, ExternalIdentity identity) {
}
