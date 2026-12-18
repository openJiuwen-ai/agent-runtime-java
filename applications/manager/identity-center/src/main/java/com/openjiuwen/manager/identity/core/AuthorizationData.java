/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core;

/**
 * Port of identity_center/core/authorization.py ({@code _AuthorizationData}).
 *
 * @param userId subject the decision belongs to ({@code StrictStr})
 * @param isPlatformAdmin current platform-admin eligibility ({@code StrictBool})
 * @since 2026-12-18
 */
record AuthorizationData(String userId, boolean isPlatformAdmin) {
}
