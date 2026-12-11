/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.util.Locale;
import java.util.Map;

/**
 * Tests for the locale-independence of the metadata header filter (issue #155):
 * header names are ASCII protocol identifiers, so the Turkish locale (where
 * {@code I} lowercases to dotless {@code ı}) must not defeat the credential
 * header blacklist.
 *
 * @since 0.1.6
 */
class QueryIngressSupportLocaleTest {
    @Test
    void turkishLocaleStillFiltersCredentialHeaders() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            HttpHeaders headers = new HttpHeaders();
            headers.add("AUTHORIZATION", "Bearer SECRET-TOKEN");
            headers.add("X-API-KEY", "SECRET-KEY");

            Map<String, Object> metadata = QueryIngressSupport.buildMetadata(headers, Map.of(), "/v1/query", Map.of());

            @SuppressWarnings("unchecked")
            Map<String, String> headerMap = (Map<String, String>) metadata.get("headers");
            assertThat(headerMap).isEmpty();
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void turkishLocaleKeepsNonCredentialHeaders() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            HttpHeaders headers = new HttpHeaders();
            headers.add("X-REQUEST-ID", "req-1");

            Map<String, Object> metadata = QueryIngressSupport.buildMetadata(headers, Map.of(), "/v1/query", Map.of());

            @SuppressWarnings("unchecked")
            Map<String, String> headerMap = (Map<String, String>) metadata.get("headers");
            assertThat(headerMap).containsEntry("x-request-id", "req-1");
        } finally {
            Locale.setDefault(original);
        }
    }
}
