/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core;

import java.math.BigDecimal;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Port of identity_center/core/authorization.py ({@code _AuthorizationResponse}).
 *
 * <p>Envelope of {@code GET /api/v1/authz/me}: {@code code} must be the number 200 ({@code Literal[200]} also
 * accepts {@code 200.0}, never the string {@code "200"} or a boolean) and {@code data} must carry a string
 * {@code user_id} and a boolean {@code is_platform_admin} (strict types, extra keys ignored).
 *
 * @param code response code (always 200)
 * @param data decision
 * @since 2026-12-18
 */
record AuthorizationResponse(int code, AuthorizationData data) {
    private static final int OK = 200;
    private static final BigDecimal OK_NUMBER = BigDecimal.valueOf(OK);

    /**
     * Validates a parsed response body (pydantic {@code model_validate}).
     *
     * @param body JSON body
     * @return validated response
     * @throws IllegalArgumentException when the body does not match the model (pydantic {@code ValidationError})
     */
    static AuthorizationResponse modelValidate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("authorization response must be an object");
        }
        JsonNode code = body.get("code");
        if (code == null || !code.isNumber() || code.decimalValue().compareTo(OK_NUMBER) != 0) {
            throw new IllegalArgumentException("code: Input should be 200");
        }
        JsonNode data = body.get("data");
        if (data == null || !data.isObject()) {
            throw new IllegalArgumentException("data: Input should be a valid dictionary");
        }
        JsonNode userId = data.get("user_id");
        if (userId == null || !userId.isTextual()) {
            throw new IllegalArgumentException("data.user_id: Input should be a valid string");
        }
        JsonNode admin = data.get("is_platform_admin");
        if (admin == null || !admin.isBoolean()) {
            throw new IllegalArgumentException("data.is_platform_admin: Input should be a valid boolean");
        }
        return new AuthorizationResponse(OK, new AuthorizationData(userId.textValue(), admin.booleanValue()));
    }
}
