/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.validation.Valid;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.schemas.OrgListQuery;
import com.openjiuwen.manager.identity.schemas.RefreshBody;
import com.openjiuwen.manager.identity.schemas.SetMembershipBody;
import com.openjiuwen.manager.identity.schemas.UserCreateBody;
import com.openjiuwen.manager.identity.schemas.UsersBatchCreateBody;

/**
 * Tests for {@link ExceptionHandlers} (port of the FastAPI default exception handlers of identity_center/app.py).
 * The expected bodies were produced by FastAPI 0.168 / pydantic 2.14 for the same Python models and inputs, and
 * are compared as exact JSON text (field order included).
 *
 * @since 2026-12-18
 */
class ExceptionHandlersTest {
    private static final String STR_TYPE = "\"msg\":\"Input should be a valid string\"";
    private static final String MODEL_ATTRS =
            "\"msg\":\"Input should be a valid dictionary or object to extract fields from\"";

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().identityJacksonCustomizer().customize(builder);
        ObjectMapper json = builder.build();
        mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new ExceptionHandlers())
                .addFilters(new CorsMiddleware(), new RawBodyFilter())
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new StringHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    @Test
    void requestBody_missingField_reportsWholeBodyAsInput() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/r", "{}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"missing\",\"loc\":[\"body\",\"refresh_token\"],"
                + "\"msg\":\"Field required\",\"input\":{}}]}");
    }

    @Test
    void requestBody_explicitNullForRequiredString_isStringType() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/r", "{\"refresh_token\":null}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"string_type\",\"loc\":[\"body\",\"refresh_token\"],"
                + STR_TYPE + ",\"input\":null}]}");
    }

    @Test
    void requestBody_numberForString_isStringType() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/r", "{\"refresh_token\":5}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"string_type\",\"loc\":[\"body\",\"refresh_token\"],"
                + STR_TYPE + ",\"input\":5}]}");
    }

    @Test
    void requestBody_absent_isMissingBody() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(post("/r").contentType(MediaType.APPLICATION_JSON));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"missing\",\"loc\":[\"body\"],"
                + "\"msg\":\"Field required\",\"input\":null}]}");
    }

    @Test
    void requestBody_jsonArray_isModelAttributesTypeWithInput() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/r", "[1]"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"model_attributes_type\",\"loc\":[\"body\"],"
                + MODEL_ATTRS + ",\"input\":[1]}]}");
    }

    @Test
    void requestBody_plainText_isModelAttributesTypeWithText() throws Exception {
        // Given: FastAPI only decodes JSON content types
        MockHttpServletRequestBuilder request = post("/r").contentType(MediaType.TEXT_PLAIN).content("x=1");

        // When
        MockHttpServletResponse response = perform(request);

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"model_attributes_type\",\"loc\":[\"body\"],"
                + MODEL_ATTRS + ",\"input\":\"x=1\"}]}");
    }

    @Test
    void requestBody_emptyPlainText_isMissingBody() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(post("/r").contentType(MediaType.TEXT_PLAIN).content(""));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"missing\",\"loc\":[\"body\"],"
                + "\"msg\":\"Field required\",\"input\":null}]}");
    }

    @Test
    void requestBody_invalidJson_isJsonInvalid() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/r", "{bad"));

        // Then: type, message, input and location prefix as FastAPI (offset and ctx come from Jackson)
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).isEqualTo(422);
        assertThat(body).startsWith("{\"detail\":[{\"type\":\"json_invalid\",\"loc\":[\"body\",")
                .contains("\"msg\":\"JSON decode error\",\"input\":{},\"ctx\":{\"error\":");
    }

    @Test
    void requestBody_severalViolations_oneErrorPerFieldInDeclarationOrder() throws Exception {
        // Given: user_id too long and not matching, empty display_name, username with a space
        String userId = "!".repeat(70);
        String request = "{\"user_id\":\"" + userId + "\",\"display_name\":\"\",\"username\":\"a b\","
                + "\"password\":\"x\"}";

        // When
        MockHttpServletResponse response = perform(json("/u", request));

        // Then: pydantic stops at the length error of user_id (no pattern error for it)
        assertBody(response, 422, "{\"detail\":["
                + "{\"type\":\"string_too_long\",\"loc\":[\"body\",\"user_id\"],"
                + "\"msg\":\"String should have at most 64 characters\",\"input\":\"" + userId + "\","
                + "\"ctx\":{\"max_length\":64}},"
                + "{\"type\":\"string_too_short\",\"loc\":[\"body\",\"display_name\"],"
                + "\"msg\":\"String should have at least 1 character\",\"input\":\"\",\"ctx\":{\"min_length\":1}},"
                + "{\"type\":\"string_pattern_mismatch\",\"loc\":[\"body\",\"username\"],"
                + "\"msg\":\"String should match pattern '^[A-Za-z0-9_-]+$'\",\"input\":\"a b\","
                + "\"ctx\":{\"pattern\":\"^[A-Za-z0-9_-]+$\"}}]}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"yes\"|true",
        "\"OFF\"|false",
        "1|true",
        "0.0|false",
    })
    void requestBody_laxBoolean_isAcceptedLikePydantic(String value, String expected) throws Exception {
        // Given
        String request = "{\"display_name\":\"x\",\"username\":\"ab\",\"password\":\"x\",\"extra\":1,"
                + "\"is_admin\":" + value + "}";

        // When
        MockHttpServletResponse response = perform(json("/u", request));

        // Then: unknown fields are ignored
        assertBody(response, 200, "{\"is_admin\":" + expected + "}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "2|bool_parsing|Input should be a valid boolean, unable to interpret input",
        "\"maybe\"|bool_parsing|Input should be a valid boolean, unable to interpret input",
        "0.5|bool_type|Input should be a valid boolean",
        "null|bool_type|Input should be a valid boolean",
        "[]|bool_type|Input should be a valid boolean",
    })
    void requestBody_invalidBoolean_isRejectedLikePydantic(String value, String type, String msg)
            throws Exception {
        // Given
        String request = "{\"display_name\":\"x\",\"username\":\"ab\",\"password\":\"x\",\"is_admin\":" + value
                + "}";

        // When
        MockHttpServletResponse response = perform(json("/u", request));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"" + type + "\",\"loc\":[\"body\",\"is_admin\"],"
                + "\"msg\":\"" + msg + "\",\"input\":" + value + "}]}");
    }

    @Test
    void requestBody_defaultedListAbsent_usesEmptyList() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/m", "{}"));

        // Then
        assertBody(response, 200, "{\"group_ids\":[]}");
    }

    @Test
    void requestBody_defaultedListNull_isListType() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/m", "{\"group_ids\":null}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"list_type\",\"loc\":[\"body\",\"group_ids\"],"
                + "\"msg\":\"Input should be a valid list\",\"input\":null}]}");
    }

    @Test
    void requestBody_nullListItem_isStringTypeAtIndex() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/m", "{\"group_ids\":[\"a\",null]}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"string_type\",\"loc\":[\"body\",\"group_ids\",1],"
                + STR_TYPE + ",\"input\":null}]}");
    }

    @Test
    void requestBody_emptyBatch_isTooShortList() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/b", "{\"users\":[]}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"too_short\",\"loc\":[\"body\",\"users\"],"
                + "\"msg\":\"List should have at least 1 item after validation, not 0\",\"input\":[],"
                + "\"ctx\":{\"field_type\":\"List\",\"min_length\":1,\"actual_length\":0}}]}");
    }

    @Test
    void requestBody_stringForList_isListType() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(json("/b", "{\"users\":\"x\"}"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"list_type\",\"loc\":[\"body\",\"users\"],"
                + "\"msg\":\"Input should be a valid list\",\"input\":\"x\"}]}");
    }

    @Test
    void requestBody_nestedItems_reportIndexedLocationsAndEnclosingObject() throws Exception {
        // Given
        String request = "{\"users\":[{\"username\":\"\",\"password\":\"p\"},{\"username\":\"a\"}]}";

        // When
        MockHttpServletResponse response = perform(json("/b", request));

        // Then
        assertBody(response, 422, "{\"detail\":["
                + "{\"type\":\"string_too_short\",\"loc\":[\"body\",\"users\",0,\"username\"],"
                + "\"msg\":\"String should have at least 1 character\",\"input\":\"\",\"ctx\":{\"min_length\":1}},"
                + "{\"type\":\"missing\",\"loc\":[\"body\",\"users\",1,\"password\"],\"msg\":\"Field required\","
                + "\"input\":{\"username\":\"a\"}}]}");
    }

    @Test
    void queryModel_constraintViolations_reportQueryTextInOrder() throws Exception {
        // Given
        String search = "s".repeat(300);

        // When
        MockHttpServletResponse response = perform(get("/q").param("page", "0").param("sort_order", "x")
                .param("search", search));

        // Then
        assertBody(response, 422, "{\"detail\":["
                + "{\"type\":\"greater_than_equal\",\"loc\":[\"query\",\"page\"],"
                + "\"msg\":\"Input should be greater than or equal to 1\",\"input\":\"0\",\"ctx\":{\"ge\":1}},"
                + "{\"type\":\"string_too_long\",\"loc\":[\"query\",\"search\"],"
                + "\"msg\":\"String should have at most 256 characters\",\"input\":\"" + search + "\","
                + "\"ctx\":{\"max_length\":256}},"
                + "{\"type\":\"string_pattern_mismatch\",\"loc\":[\"query\",\"sort_order\"],"
                + "\"msg\":\"String should match pattern '^(asc|desc)$'\",\"input\":\"x\","
                + "\"ctx\":{\"pattern\":\"^(asc|desc)$\"}}]}");
    }

    @Test
    void queryModel_notAnInteger_isIntParsing() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/q").param("page_size", "abc"));

        // Then
        assertBody(response, 422, "{\"detail\":[{\"type\":\"int_parsing\",\"loc\":[\"query\",\"page_size\"],"
                + "\"msg\":\"Input should be a valid integer, unable to parse string as an integer\","
                + "\"input\":\"abc\"}]}");
    }

    @Test
    void queryModel_valid_appliesDefaults() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/q").param("page", "2").param("page_size", "10"));

        // Then
        assertBody(response, 200, "{\"page\":2,\"page_size\":10,\"search\":null,\"status\":null,"
                + "\"sort_by\":null,\"sort_order\":null}");
    }

    @Test
    void httpException_structuredDetail_keepsDetailAndHeaders() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/http"));

        // Then
        assertBody(response, 409, "{\"detail\":{\"code\":\"conflict\",\"n\":1}}");
        assertThat(response.getHeader("X-A")).isEqualTo("b");
    }

    @Test
    void httpException_noContentStatus_hasNoBody() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/no-content"));

        // Then
        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    void responseStatusException_reason_isDetail() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/rse"));

        // Then
        assertBody(response, 400, "{\"detail\":\"bad thing\"}");
    }

    @Test
    void unknownPath_isJsonNotFound() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/nope"));

        // Then
        assertBody(response, 404, "{\"detail\":\"Not Found\"}");
    }

    @Test
    void wrongMethod_isMethodNotAllowedWithAllow() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(put("/r"));

        // Then
        assertBody(response, 405, "{\"detail\":\"Method Not Allowed\"}");
        assertThat(response.getHeader("Allow")).isEqualTo("POST");
    }

    @Test
    void unhandledException_isPlainText500WithoutCorsHeaders() throws Exception {
        // Given: a cross-origin request to a failing handler
        MockHttpServletRequestBuilder request = get("/boom").header("Origin", "http://a.test");

        // When
        MockHttpServletResponse response = perform(request);

        // Then: Starlette's ServerErrorMiddleware answers outside the CORS middleware
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentType()).startsWith("text/plain").containsIgnoringCase("charset=utf-8");
        assertThat(response.getContentAsString()).isEqualTo("Internal Server Error");
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    void handledError_crossOrigin_keepsCorsHeaders() throws Exception {
        // Given / When
        MockHttpServletResponse response = perform(get("/http").header("Origin", "http://a.test"));

        // Then
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://a.test");
        assertThat(response.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder json(String path, String body) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static void assertBody(MockHttpServletResponse response, int status, String body) throws Exception {
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(body);
        assertThat(response.getStatus()).isEqualTo(status);
    }

    /** Handlers with the request models of the identity routers. */
    @RestController
    static class ProbeController {
        @PostMapping("/r")
        Map<String, Object> refresh(@Valid @RequestBody RefreshBody body) {
            return Map.of("ok", body.refreshToken());
        }

        @PostMapping("/u")
        Map<String, Object> user(@Valid @RequestBody UserCreateBody body) {
            return Map.of("is_admin", body.isAdmin());
        }

        @PostMapping("/m")
        Map<String, Object> membership(@Valid @RequestBody SetMembershipBody body) {
            return Map.of("group_ids", body.groupIds());
        }

        @PostMapping("/b")
        Map<String, Object> batch(@Valid @RequestBody UsersBatchCreateBody body) {
            return Map.of("n", body.users().size());
        }

        @GetMapping("/q")
        Map<String, Object> query(@Valid @ModelAttribute OrgListQuery params) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("page", params.page());
            out.put("page_size", params.pageSize());
            out.put("search", params.search());
            out.put("status", params.status());
            out.put("sort_by", params.sortBy());
            out.put("sort_order", params.sortOrder());
            return out;
        }

        @GetMapping("/http")
        Map<String, Object> http() {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("code", "conflict");
            detail.put("n", 1);
            throw new HTTPException(409, detail, Map.of("X-A", "b"));
        }

        @GetMapping("/no-content")
        Map<String, Object> noContent() {
            throw new HTTPException(204);
        }

        @GetMapping("/rse")
        Map<String, Object> rse() {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "bad thing");
        }

        @GetMapping("/boom")
        Map<String, Object> boom() {
            throw new IllegalStateException("boom");
        }
    }
}
