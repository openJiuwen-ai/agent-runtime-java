/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.List;

/**
 * Port of manager_server/schemas/instance_access_schemas.py (module-level {@code LoginPolicy} alias).
 *
 * <p>Request bodies of the instance access module (instance_grant bind / update). {@code LoginPolicy} is a
 * Python {@code Literal["allow", "deny"]}; it stays a plain string on the wire and is validated with
 * {@link #LOGIN_POLICY_REGEX}.
 *
 * @since 2026-12-18
 */
public final class InstanceAccessSchemas {
    /** Login policy: allow. */
    public static final String LOGIN_POLICY_ALLOW = "allow";

    /** Login policy: deny. */
    public static final String LOGIN_POLICY_DENY = "deny";

    /** All {@code LoginPolicy} values. */
    public static final List<String> LOGIN_POLICIES = List.of(LOGIN_POLICY_ALLOW, LOGIN_POLICY_DENY);

    /** Bean Validation regex of {@code LoginPolicy}. */
    public static final String LOGIN_POLICY_REGEX = "allow|deny";

    private InstanceAccessSchemas() {
    }
}
