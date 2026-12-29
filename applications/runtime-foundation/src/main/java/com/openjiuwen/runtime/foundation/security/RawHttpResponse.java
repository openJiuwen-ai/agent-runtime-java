/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Map;

/**
 * Response of {@link PinnedAsyncTransport#exchange} (Java-only helper).
 *
 * @param status HTTP status code
 * @param headers response headers with lower-case names
 * @param body response body
 * @since 2026-12-18
 */
record RawHttpResponse(int status, Map<String, String> headers, byte[] body) {
}
