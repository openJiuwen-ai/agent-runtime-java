/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

/**
 * Port of identity_center/core/federation/connections.py.
 *
 * <p>Maps one external claim value to a local role.
 *
 * @param claimName claim name, e.g. {@code groups}
 * @param claimValue claim value that grants the role
 * @param localRole local role
 */
public record FederationRoleMapping(String claimName, String claimValue, String localRole) {
}
