/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.ExceptionHandlers;
import com.openjiuwen.manager.identity.JacksonConfig;
import com.openjiuwen.manager.identity.core.auth.AuthTestFixture;
import com.openjiuwen.manager.identity.models.IdentityModels;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * HTTP tests for {@link AuthRouters} (port of identity_center/routers/auth_routers.py). Ports the auth-endpoint
 * checks of tests/system_tests/test_directory_authorization_http.py and test_federation_http_flow.py (login per
 * surface, refresh bound to the login surface, rotation, /me, /me/orgs, /user-session, /public_key) and pins the
 * FastAPI error bodies. Uses a standalone MockMvc with the app's Jackson configuration and exception advice over
 * a temporary SQLite identity database.
 *
 * @since 2026-12-18
 */
class AuthRoutersTest {
    private static final String PASSWORD = "directory-test-password";
    private static final String SURFACE_HEADER = "X-Jiuwen-Web-Surface";
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    @TempDir
    Path tmp;

    private AuthTestFixture fx;
    private MockMvc mvc;
    private ObjectMapper json;

    @BeforeEach
    void setUp() {
        fx = AuthTestFixture.open(tmp);
        fx.createLocalUser("admin", PASSWORD, "active", true);
        fx.createLocalUser("user1", PASSWORD, "active", false);
        fx.createLocalUser("off", PASSWORD, "disabled", false);
        fx.createOrg(IdentityModels.NO_ORG_GROUP_ID, "\u65e0\u7ec4\u7ec7", "active");
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().identityJacksonCustomizer().customize(builder);
        json = builder.build();
        Deps deps = new Deps(fx.tokens(), fx.authService(), null);
        AuthRouters routers = new AuthRouters(fx.authService(), deps, fx.jwtKeys());
        mvc = MockMvcBuilders.standaloneSetup(routers)
                .setControllerAdvice(new ExceptionHandlers())
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new StringHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    @AfterEach
    void tearDown() {
        fx.close();
    }

    private ResultActions perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request);
    }

    private Map<String, Object> body(MvcResult result) throws Exception {
        return json.readValue(result.getResponse().getContentAsString(), MAP);
    }

    private Map<String, Object> login(String user, String surface) throws Exception {
        MvcResult result = perform(post("/v1/auth/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", user).param("password", PASSWORD)
                .header(SURFACE_HEADER, surface))
                .andExpect(status().isOk()).andReturn();
        return body(result);
    }

    private static String bearer(Map<String, Object> bundle) {
        return "Bearer " + bundle.get("access_token");
    }

    private String refreshJson(Map<String, Object> bundle) throws Exception {
        return json.writeValueAsString(Map.of("refresh_token", bundle.get("refresh_token")));
    }

    @Test
    void token_formLoginPerSurface_returnsOAuth2TokenResponse() throws Exception {
        // Given: seeded users
        // When: user1 logs in through the manager and the user web entry points
        Map<String, Object> manager = login("user1", "manager");
        Map<String, Object> user = login("user1", "user");

        // Then: the TokenResponse fields only, and the access token is bound to the ingress surface
        assertThat(manager).containsOnlyKeys("access_token", "token_type", "expires_in", "refresh_token");
        assertThat(manager).containsEntry("token_type", "bearer").containsEntry("expires_in", 1800);
        assertThat(fx.tokens().decodeAccessToken((String) manager.get("access_token")))
                .containsEntry("surface", "manager");
        assertThat(fx.tokens().decodeAccessToken((String) user.get("access_token")))
                .containsEntry("surface", "user");
    }

    @Test
    void token_noSurfaceAnywhere_defaultsToManager() throws Exception {
        // Given / When: a login without header and without query surface
        MvcResult result = perform(post("/v1/auth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "admin").param("password", PASSWORD))
                .andExpect(status().isOk()).andReturn();

        // Then
        assertThat(fx.tokens().decodeAccessToken((String) body(result).get("access_token")))
                .containsEntry("surface", "manager");
    }

    @Test
    void token_querySurfaceUser_honoured() throws Exception {
        // Given / When: ?surface=user without the ingress header
        MvcResult result = perform(post("/v1/auth/token?surface=user")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "admin").param("password", PASSWORD))
                .andExpect(status().isOk()).andReturn();

        // Then
        assertThat(fx.tokens().decodeAccessToken((String) body(result).get("access_token")))
                .containsEntry("surface", "user");
    }

    @Test
    void token_badCredentials_401WithBearerChallenge() throws Exception {
        // Given / When / Then
        perform(post("/v1/auth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "user1").param("password", "wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().json("{\"detail\":\"auth_bad_credentials\"}", true));
    }

    @Test
    void token_disabledUser_403WithBearerChallenge() throws Exception {
        // Given / When / Then
        perform(post("/v1/auth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "off").param("password", PASSWORD))
                .andExpect(status().isForbidden())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().json("{\"detail\":\"auth_disabled\"}", true));
    }

    @Test
    void token_missingFields_422FastApiBody() throws Exception {
        // Given / When: an empty username and no password
        MvcResult result = perform(post("/v1/auth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", ""))
                .andExpect(status().is(422)).andReturn();

        // Then: FastAPI request-validation body (empty form values count as missing)
        assertThat(body(result).get("detail")).isEqualTo(List.of(
                Map.of("type", "missing", "loc", List.of("body", "username"), "msg", "Field required"),
                Map.of("type", "missing", "loc", List.of("body", "password"), "msg", "Field required"))
                .stream().map(AuthRoutersTest::withNullInput).toList());
    }

    @Test
    void token_credentialsInQueryOrJson_notReadAsForm() throws Exception {
        // Given / When: credentials passed in the query string, then as a JSON body
        MvcResult query = perform(post("/v1/auth/token?username=admin&password=" + PASSWORD))
                .andExpect(status().is(422)).andReturn();
        MvcResult jsonBody = perform(post("/v1/auth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().is(422)).andReturn();

        // Then: FastAPI's OAuth2PasswordRequestForm only reads form fields of the body
        assertThat((List<?>) body(query).get("detail")).hasSize(2);
        assertThat((List<?>) body(jsonBody).get("detail")).hasSize(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void token_invalidGrantTypeAndSurface_422InFastApiOrder() throws Exception {
        // Given / When
        MvcResult result = perform(post("/v1/auth/token?surface=admin")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "client_credentials")
                .param("username", "admin").param("password", PASSWORD))
                .andExpect(status().is(422)).andReturn();

        // Then: form errors first, then the query error, with pydantic types/messages/ctx
        List<Object> detail = (List<Object>) body(result).get("detail");
        assertThat(detail).containsExactly(
                Map.of("type", "string_pattern_mismatch", "loc", List.of("body", "grant_type"),
                        "msg", "String should match pattern '^password$'", "input", "client_credentials",
                        "ctx", Map.of("pattern", "^password$")),
                Map.of("type", "literal_error", "loc", List.of("query", "surface"),
                        "msg", "Input should be 'manager' or 'user'", "input", "admin",
                        "ctx", Map.of("expected", "'manager' or 'user'")));
    }

    @Test
    void token_headerAndQuerySurfaceDiffer_403Mismatch() throws Exception {
        // Given / When / Then
        perform(post("/v1/auth/token?surface=manager").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header(SURFACE_HEADER, "user")
                .param("username", "admin").param("password", PASSWORD))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"detail\":\"login surface mismatch\"}", true));
    }

    @Test
    void me_activeUser_returnsUserOutWithClaimGroups() throws Exception {
        // Given: admin in a real organization
        fx.createOrg("g1", "Group 1", "active");
        fx.addMembership("admin", "g1");
        Map<String, Object> bundle = login("admin", "manager");

        // When
        MvcResult result = perform(get("/v1/auth/me").header("Authorization", bearer(bundle)))
                .andExpect(status().isOk()).andReturn();

        // Then
        assertThat(body(result)).isEqualTo(Map.of("user_id", "admin", "display_name", "Name admin",
                "is_admin", true, "status", "active", "groups", List.of("g1")));
    }

    @Test
    void me_withoutToken_401NotAuthenticated() throws Exception {
        // Given / When / Then: FastAPI OAuth2PasswordBearer
        perform(get("/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().json("{\"detail\":\"Not authenticated\"}", true));
    }

    @Test
    void me_invalidToken_401InvalidOrExpired() throws Exception {
        // Given / When / Then
        perform(get("/v1/auth/me").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().json("{\"detail\":\"invalid or expired token\"}", true));
    }

    @Test
    void me_userDisabledAfterLogin_401() throws Exception {
        // Given: user1 logged in, then got disabled
        Map<String, Object> bundle = login("user1", "user");
        fx.handler().update("identity_user", Map.of("user_id", "user1"), Map.of("status", "disabled"));

        // When / Then
        perform(get("/v1/auth/me").header("Authorization", bearer(bundle)))
                .andExpect(status().isUnauthorized())
                .andExpect(content().json("{\"detail\":\"user not found or disabled\"}", true));
    }

    @Test
    void me_tokenSurfaceDiffersFromIngress_403() throws Exception {
        // Given: a user-surface token presented through the manager entry point
        Map<String, Object> bundle = login("user1", "user");

        // When / Then
        perform(get("/v1/auth/me").header("Authorization", bearer(bundle)).header(SURFACE_HEADER, "manager"))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"detail\":\"login surface mismatch\"}", true));
    }

    @Test
    void meOrgs_noRealOrg_returnsNoOrgEntry() throws Exception {
        // Given
        Map<String, Object> bundle = login("user1", "user");

        // When / Then
        MvcResult result = perform(get("/v1/auth/me/orgs").header("Authorization", bearer(bundle)))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(result)).isEqualTo(Map.of("orgs", List.of(
                Map.of("group_id", IdentityModels.NO_ORG_GROUP_ID, "display_name", "\u65e0\u7ec4\u7ec7"))));
    }

    @Test
    void userSession_userSurface_returnsUserAndOrgs() throws Exception {
        // Given
        Map<String, Object> bundle = login("user1", "user");

        // When / Then
        MvcResult result = perform(get("/v1/auth/user-session").header("Authorization", bearer(bundle)))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(result)).containsOnlyKeys("user_id", "orgs").containsEntry("user_id", "user1");
    }

    @Test
    void userSession_managerSurface_403() throws Exception {
        // Given
        Map<String, Object> bundle = login("user1", "manager");

        // When / Then
        perform(get("/v1/auth/user-session").header("Authorization", bearer(bundle)))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"detail\":\"user session required\"}", true));
    }

    @Test
    void refresh_boundToLoginSurface_rotatesOnlyOnMatchingSurface() throws Exception {
        // Given: a user-surface bundle (as the federation flow issues)
        Map<String, Object> bundle = login("user1", "user");
        String refreshBody = refreshJson(bundle);

        // When / Then: a manager refresh is refused by query and by ingress header
        perform(post("/v1/auth/refresh?surface=manager").contentType(MediaType.APPLICATION_JSON)
                .content(refreshBody))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().json("{\"detail\":\"auth_invalid_refresh\"}", true));
        perform(post("/v1/auth/refresh").header(SURFACE_HEADER, "manager").contentType(MediaType.APPLICATION_JSON)
                .content(refreshBody))
                .andExpect(status().isUnauthorized());

        // When / Then: a plain refresh rotates and keeps the user surface
        MvcResult rotated = perform(post("/v1/auth/refresh?surface=user").contentType(MediaType.APPLICATION_JSON)
                .content(refreshBody))
                .andExpect(status().isOk()).andReturn();
        Map<String, Object> next = body(rotated);
        assertThat(next).containsOnlyKeys("access_token", "token_type", "expires_in", "refresh_token");
        assertThat(fx.tokens().decodeAccessToken((String) next.get("access_token"))).containsEntry("surface", "user");
        perform(post("/v1/auth/refresh").contentType(MediaType.APPLICATION_JSON).content(refreshBody))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refresh_invalidSurfaceQuery_422() throws Exception {
        // Given / When / Then
        perform(post("/v1/auth/refresh?surface=other").contentType(MediaType.APPLICATION_JSON)
                .content("{\"refresh_token\":\"x\"}"))
                .andExpect(status().is(422))
                .andExpect(content().json("{\"detail\":[{\"type\":\"literal_error\",\"loc\":[\"query\",\"surface\"],"
                        + "\"msg\":\"Input should be 'manager' or 'user'\",\"input\":\"other\","
                        + "\"ctx\":{\"expected\":\"'manager' or 'user'\"}}]}", true));
    }

    @Test
    void refresh_missingRefreshToken_422() throws Exception {
        // Given / When / Then
        MvcResult result = perform(post("/v1/auth/refresh").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is(422)).andReturn();
        Map<?, ?> first = (Map<?, ?>) ((List<?>) body(result).get("detail")).get(0);
        assertThat(first.get("type")).isEqualTo("missing");
        assertThat(first.get("loc")).isEqualTo(List.of("body", "refresh_token"));
    }

    @Test
    void logout_refreshToken_okAndRevoked() throws Exception {
        // Given
        Map<String, Object> bundle = login("admin", "manager");
        String refreshBody = refreshJson(bundle);

        // When / Then
        perform(post("/v1/auth/logout").contentType(MediaType.APPLICATION_JSON).content(refreshBody))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"ok\":true}", true));
        perform(post("/v1/auth/refresh").contentType(MediaType.APPLICATION_JSON).content(refreshBody))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void publicKey_noAuth_returnsPem() throws Exception {
        // Given / When
        MvcResult result = perform(get("/v1/auth/public_key"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/x-pem-file"))
                .andReturn();

        // Then
        assertThat(result.getResponse().getContentAsString()).startsWith("-----BEGIN PUBLIC KEY-----");
    }

    private static Map<String, Object> withNullInput(Map<String, Object> err) {
        Map<String, Object> out = new LinkedHashMap<>(err);
        out.put("input", null);
        return out;
    }
}
