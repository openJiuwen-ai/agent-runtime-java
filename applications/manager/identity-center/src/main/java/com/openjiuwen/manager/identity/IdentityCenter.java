/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

/**
 * Port of identity_center/__init__.py.
 *
 * <p>JiuwenClaw identity / authentication service (deployed on its own). Responsibilities: issue JWTs through the
 * OAuth2 password flow and act as the authoritative data source for identities, credentials, organisations and
 * memberships. claw_manager and the enterprise web only act as resource servers: they verify the JWT and read its
 * claims. The authentication backend is meant for customisation (the default is the local password store; vendors
 * can plug in their own store, LDAP or OIDC).
 *
 * @since 2026-12-18
 */
public final class IdentityCenter {
    /** Service version ({@code __version__}). */
    public static final String VERSION = "0.1.0";

    private IdentityCenter() {
    }
}
