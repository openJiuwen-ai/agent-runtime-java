/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.harness.tools.web.WebHttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the SSRF guard of the web tools and the free-search provider order.
 *
 * <p>Only literal addresses are used so that the tests never depend on a DNS resolver or on the network.
 */
class WebToolProviderTest {

    @TempDir
    Path root;

    @Test
    void publicLiteralAddressesAreAccepted() throws IOException {
        assertEquals("https", WebToolProvider.validatePublicUri("https://8.8.8.8/x").getScheme());
        assertEquals("http", WebToolProvider.validatePublicUri("http://1.1.1.1:8080/").getScheme());
    }

    @Test
    void loopbackPrivateAndLinkLocalAddressesAreRejected() {
        for (String url : List.of("http://127.0.0.1/", "http://localhost/", "http://10.0.0.1/", "http://172.16.0.1/",
                "http://192.168.1.1/", "http://169.254.169.254/latest/meta-data/", "http://0.0.0.0/",
                "http://[::1]/", "http://[fc00::1]/", "http://[fe80::1]/")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> WebToolProvider.validatePublicUri(url), url);
            assertEquals("private or local network destinations are not allowed", error.getMessage(), url);
        }
    }

    @Test
    void nonHttpSchemesAndUserInfoAreRejected() {
        for (String url : List.of("ftp://8.8.8.8/", "file:///etc/passwd", "http://user:pass@8.8.8.8/", "not a url")) {
            assertThrows(IllegalArgumentException.class, () -> WebToolProvider.validatePublicUri(url), url);
        }
    }

    @Test
    void freeSearchTriesDuckDuckGoThenJinaAndReturnsTheFirstUsableResult() {
        List<String> fetched = new java.util.ArrayList<>();
        Map<String, Object> result = FreeSearchFallback.search("query", 5, Map.of(), (method, url) -> {
            fetched.add(url);
            return url.contains("r.jina.ai") ? new WebHttpResponse(200, "[T](https://example.com/a)")
                    : new WebHttpResponse(200, "no results found");
        });
        assertEquals(true, result.get("success"));
        assertEquals("duckduckgo-jina", result.get("engine"));
        assertEquals(2, fetched.size());
        assertTrue(fetched.get(0).startsWith("https://html.duckduckgo.com/html/?q=query"));
        assertTrue(fetched.get(1).startsWith("https://r.jina.ai/http://duckduckgo.com/html/?q=query"));
    }

    @Test
    void freeSearchReportsRateLimitBeforeOtherFailures() {
        Map<String, Object> result = FreeSearchFallback.search("query", 5, Map.of(), (method, url) ->
                url.contains("r.jina.ai") ? new WebHttpResponse(500, "")
                        : new WebHttpResponse(429, ""));
        assertEquals(false, result.get("success"));
        assertEquals("SEARCH_RATE_LIMITED", error(result).get("code"));
    }

    @Test
    void freeSearchIsDisabledWhenEveryEngineIsOff() {
        Map<String, Object> result = FreeSearchFallback.search("query", 5,
                Map.of("FREE_SEARCH_DDG_ENABLED", "false"), (method, url) -> new WebHttpResponse(200, ""));
        assertEquals("SEARCH_DISABLED", error(result).get("code"));
        assertEquals("INVALID_ARGUMENT", error(FreeSearchFallback.search(" ", 5, Map.of(),
                (method, url) -> new WebHttpResponse(200, ""))).get("code"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> result) {
        assertEquals(false, result.get("success"));
        return (Map<String, Object>) result.get("error");
    }
}
