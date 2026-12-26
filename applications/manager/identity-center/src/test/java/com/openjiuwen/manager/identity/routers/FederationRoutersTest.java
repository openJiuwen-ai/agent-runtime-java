/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import static com.openjiuwen.manager.identity.core.federation.OidcTestRuntime.CALLBACK;
import static com.openjiuwen.manager.identity.core.federation.OidcTestRuntime.ISSUER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.App;
import com.openjiuwen.manager.identity.ExceptionHandlers;
import com.openjiuwen.manager.identity.JacksonConfig;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService;
import com.openjiuwen.manager.identity.core.federation.OidcTestRuntime;
import com.openjiuwen.manager.identity.core.federation.oidc.TestJwts;
import com.openjiuwen.manager.identity.infrastructure.Settings;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Port of the HTTP cases of identity_center/tests/unit_tests/test_oidc_federation.py and of
 * identity_center/tests/system_tests/test_federation_http_flow.py (federation routes only) for
 * {@code identity_center/routers/federation_routers.py}, driven through a standalone MockMvc with the app's
 * exception handlers and Jackson configuration. The Python {@code httpx} client keeps cookies; here the browser
 * binding cookie is carried explicitly.
 *
 * @since 2026-12-18
 */
class FederationRoutersTest {
    private static final String ROOT = "/v1/auth/federation";
    private static final String SURFACE_HEADER = "X-Jiuwen-Web-Surface";

    @TempDir
    Path dir;

    private OidcTestRuntime rt;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        rt = new OidcTestRuntime(dir);
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().identityJacksonCustomizer().customize(builder);
        mapper = builder.build();
    }

    @AfterEach
    void tearDown() {
        rt.close();
    }

    /** {@code _federation_client(service)}. */
    private Client client(IdentityFederationService service) {
        App app = mock(App.class);
        when(app.federationService()).thenReturn(Optional.ofNullable(service));
        Deps deps = new Deps(rt.tokens, rt.authService, app);
        FederationRouters routers = new FederationRouters(app, deps, rt.authService, rt.federationCode);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(routers)
                .setControllerAdvice(new ExceptionHandlers())
                .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter(mapper))
                .build();
        return new Client(mvc);
    }

    /** Minimal cookie-keeping HTTP client over MockMvc. */
    private static final class Client {
        private final MockMvc mvc;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        Client(MockMvc mvc) {
            this.mvc = mvc;
        }

        MockHttpServletResponse send(MockHttpServletRequestBuilder request) {
            headers.forEach(request::header);
            cookies.forEach((name, value) -> request.cookie(new Cookie(name, value)));
            try {
                MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
                for (String header : response.getHeaders("Set-Cookie")) {
                    String pair = header.split(";", 2)[0];
                    int eq = pair.indexOf('=');
                    cookies.put(pair.substring(0, eq), pair.substring(eq + 1));
                }
                return response;
            } catch (Exception exc) {
                // MockMvc.perform declares Exception; a failure here is a test infrastructure error.
                throw new IllegalStateException(exc);
            }
        }
    }

    private Map<String, Object> json(MockHttpServletResponse response) {
        try {
            return mapper.readValue(response.getContentAsString(StandardCharsets.UTF_8), new TypeReference<>() { });
        } catch (IOException exc) {
            throw new IllegalStateException(exc);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> connections(MockHttpServletResponse response) {
        return (List<Map<String, Object>>) json(response).get("connections");
    }

    private Map<String, Object> decode(MockHttpServletResponse response) {
        return rt.tokens.decodeAccessToken(String.valueOf(json(response).get("access_token")));
    }

    private static String state(MockHttpServletResponse response) {
        return OidcTestRuntime.query(response.getHeader("Location")).get("state").get(0);
    }

    private static MockHttpServletRequestBuilder exchange(String code) {
        return post(ROOT + "/exchange").contentType(MediaType.APPLICATION_JSON)
                .content(TestJwts.json(Map.of("code", code)));
    }

    private IdentityFederationService browserService(String surface) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("name", "Enterprise");
        connection.put("flow", "browser_pkce");
        if (surface != null) {
            connection.put("surface", surface);
        }
        connection.put("claim_mapping", Map.of("display_name", "employee.full_name"));
        Map<String, String> extra = new HashMap<>();
        extra.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        return rt.service(OidcTestRuntime.connectionFileSettings(dir, connection, extra));
    }

    private Settings serverSettings(Map<String, Object> overrides, Map<String, String> extra) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("flow", "server_code");
        connection.put("redirect_uri", CALLBACK);
        connection.put("client_secret", "unit-test-client-secret");
        connection.putAll(overrides);
        return OidcTestRuntime.connectionFileSettings(dir, connection, extra);
    }

    /** {@code _assert_hidden_on_surface}. */
    private void assertHiddenOnSurface(Client http, String surface) {
        http.headers.put("Authorization", "Bearer " + rt.browserToken(Map.of()));
        http.headers.put(SURFACE_HEADER, surface);
        assertThat(json(http.send(get(ROOT + "/connections")))).isEqualTo(Map.of("connections", List.of()));
        assertThat(http.send(get(ROOT + "/keycloak/configuration")).getStatus()).isEqualTo(404);
        assertThat(http.send(get(ROOT + "/keycloak/login")).getStatus()).isEqualTo(404);
        assertThat(http.send(post(ROOT + "/keycloak/token-login")).getStatus()).isEqualTo(404);
        assertThat(rt.calls).isEmpty();
    }

    @Test
    void tokenLogin_browserContract_separatesCredentials() {
        // Given a browser PKCE connection
        Client http = client(browserService("user"));

        // When listing / Then the browser flow is announced
        assertThat(connections(http.send(get(ROOT + "/connections"))).get(0)).containsEntry("flow", "browser_pkce");

        // When the bearer token is missing or forged / Then 401 without caching
        for (String token : List.of("", "Bearer forged")) {
            MockHttpServletResponse response = http.send(post(ROOT + "/keycloak/token-login")
                    .header("Authorization", token));
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(json(response)).containsEntry("detail", "invalid_external_access_token");
        }

        // When a valid customer token is presented / Then a local token is issued and the customer token handed off
        String raw = rt.browserToken(Map.of());
        MockHttpServletResponse login = http.send(post(ROOT + "/keycloak/token-login")
                .header("Authorization", "Bearer " + raw));
        assertThat(login.getStatus()).isEqualTo(200);
        assertThat(login.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        Map<String, Object> bundle = json(login);
        assertThat(decode(login)).containsEntry("surface", "user");
        assertThat(bundle.get("access_token")).isNotEqualTo(raw);
        @SuppressWarnings("unchecked")
        Map<String, Object> federation = (Map<String, Object>) bundle.get("federation");
        assertThat(federation).containsEntry("access_token", raw).doesNotContainKey("refresh_token");
        assertThat(bundle).doesNotContainKeys("user", "federation_expires_at");

        // When the handoff is refreshed with the local session / Then it is bound to the same user
        MockHttpServletResponse handoff = http.send(post(ROOT + "/keycloak/token-handoff")
                .header("Authorization", "Bearer " + bundle.get("access_token"))
                .header("X-User-Token", "Bearer " + raw));
        assertThat(handoff.getStatus()).isEqualTo(200);
        assertThat(json(handoff)).containsEntry("user_id", federation.get("user_id"));
        assertThat(http.send(get(ROOT + "/unknown/configuration")).getStatus()).isEqualTo(404);
    }

    @ParameterizedTest
    @CsvSource({"user,manager", "manager,user"})
    void tokenLogin_explicitOidcSurface_stillRestrictsAccess(String surface, String other) {
        // Given a connection restricted to one surface
        Client http = client(rt.service(OidcTestRuntime.connectionFileSettings(dir,
                Map.of("surface", surface), Map.of())));

        // Then it is invisible on the other surface and usable on its own
        assertHiddenOnSurface(http, other);
        http.headers.put(SURFACE_HEADER, surface);
        MockHttpServletResponse response = http.send(post(ROOT + "/keycloak/token-login"));
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(decode(response)).containsEntry("surface", surface);
    }

    private String consolidationLogin(String connectionId, String requested, Map<String, Object> config,
            String token) {
        Map<String, Object> connection = new LinkedHashMap<>(config);
        connection.put("connection_id", connectionId);
        IdentityFederationService service = rt.service(
                OidcTestRuntime.connectionFileSettings(dir, connection, Map.of()));
        MockHttpServletResponse response = client(service).send(post(ROOT + "/" + connectionId + "/token-login")
                .header("Authorization", "Bearer " + token).header(SURFACE_HEADER, requested));
        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> claims = decode(response);
        assertThat(claims).containsEntry("surface", requested);
        return String.valueOf(claims.get("sub"));
    }

    @Test
    void tokenLogin_existingBinding_survivesConnectionConsolidationAndRollback() {
        // Given one customer token and connections that are split, merged and split again
        String token = rt.browserToken(Map.of());
        String original = consolidationLogin("keycloak", "user", Map.of("surface", "user"), token);
        String separate = consolidationLogin("kc-manager", "manager", Map.of("surface", "manager"), token);

        // Then every connection keeps its own binding
        assertThat(original).isNotEqualTo(separate);
        assertThat(consolidationLogin("keycloak", "manager", Map.of(), token)).isEqualTo(original);
        assertThat(consolidationLogin("keycloak", "user", Map.of(), token)).isEqualTo(original);
        assertThat(consolidationLogin("keycloak", "user", Map.of("surface", "user"), token)).isEqualTo(original);
        assertThat(consolidationLogin("kc-manager", "manager", Map.of("surface", "manager"), token))
                .isEqualTo(separate);
        Map<Object, Object> bindings = new HashMap<>();
        for (Map<String, Object> row : rt.rows("federated_identity")) {
            bindings.put(row.get("connection_id"), row.get("user_id"));
        }
        assertThat(bindings).isEqualTo(Map.of("keycloak", original, "kc-manager", separate));
    }

    @ParameterizedTest
    @CsvSource({"user,manager", "manager,user"})
    void callback_connectionReassignedDuringLogin_rejected(String first, String second) {
        // Given a login started while the connection served the first surface
        Client started = client(rt.service(serverSettings(Map.of("surface", first), Map.of())));
        MockHttpServletResponse start = started.send(get(ROOT + "/keycloak/login?surface=" + first));
        assertThat(start.getStatus()).isEqualTo(303);
        String state = state(start);
        rt.codes.put("pending", rt.stateData(state));

        // When another replica with a changed policy receives the callback
        Client updated = client(rt.service(serverSettings(Map.of("surface", second), Map.of())));
        updated.cookies.putAll(started.cookies);
        MockHttpServletResponse response = updated.send(
                get(ROOT + "/keycloak/callback?state=" + state + "&code=pending"));

        // Then the state is consumed and nothing is exchanged
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(rt.callsEndingWith("/token")).isZero();
        assertThat(rt.rows("federation_login_code")).isEmpty();
        assertThat(rt.handler.get("federation_login_state", Map.of("request_id", state))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"manager,user,/auth", "user,manager,/portal/auth"})
    void exchange_sharedServerCode_bindsInitiatingSurface(String surface, String other, String path) {
        // Given a shared server-code connection behind the /portal/idp prefix
        Client http = client(rt.service(serverSettings(Map.of(),
                Map.of("IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", "/portal/idp"))));

        // When a login starts on one surface and the callback claims the other
        MockHttpServletResponse started = http.send(get(ROOT + "/keycloak/login?surface=" + surface));
        assertThat(started.getStatus()).isEqualTo(303);
        String state = state(started);
        Map<String, Object> data = rt.stateData(state);
        assertThat(data).containsEntry("surface", surface);
        rt.codes.put("test-code", data);
        MockHttpServletResponse callback = http.send(get(
                ROOT + "/keycloak/callback?state=" + state + "&code=test-code&surface=" + other));

        // Then the redirect and the code follow the initiating surface
        assertThat(callback.getStatus()).isEqualTo(303);
        URI target = URI.create(callback.getHeader("Location"));
        assertThat(target.getPath()).isEqualTo(path);
        String code = OidcTestRuntime.query(callback.getHeader("Location")).get("federation_code").get(0);
        assertThat(http.send(exchange(code).queryParam("surface", other)).getStatus()).isEqualTo(401);
        http.headers.put(SURFACE_HEADER, surface);
        MockHttpServletResponse result = http.send(exchange(code));
        assertThat(result.getStatus()).isEqualTo(200);
        assertThat(result.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(decode(result)).containsEntry("surface", surface);
        assertThat(http.send(exchange(code)).getStatus()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {" user, manager ", "<unset>"})
    @SuppressWarnings("unchecked")
    void tokenLogin_sharedBrowserConnection_isolatesSessionsForOneSubject(String surfaceConfig) {
        // Given a browser connection shared by both surfaces
        Client http = client(browserService("<unset>".equals(surfaceConfig) ? null : surfaceConfig));
        String token = rt.browserToken(Map.of());
        List<Map<String, Object>> claimsBySurface = new ArrayList<>();
        for (String surface : List.of("user", "manager")) {
            // When the subject logs in on the surface
            Map<String, String> headers = Map.of(SURFACE_HEADER, surface, "Authorization", "Bearer " + token);
            List<Map<String, Object>> listed = connections(http.send(withHeaders(get(ROOT + "/connections"),
                    headers)));
            assertThat(listed).extracting(item -> item.get("connection_id")).containsExactly("keycloak");
            assertThat(http.send(withHeaders(get(ROOT + "/keycloak/configuration"), headers)).getStatus())
                    .isEqualTo(200);
            MockHttpServletResponse response = http.send(withHeaders(post(ROOT + "/keycloak/token-login"),
                    headers));
            assertThat(response.getStatus()).isEqualTo(200);
            Map<String, Object> bundle = json(response);

            // Then the local session and token belong to that surface only
            Map<String, Object> session = rt.handler.get("auth_session",
                    Map.of("refresh_token", bundle.get("refresh_token"))).orElseThrow();
            assertThat((Map<String, Object>) session.get("data")).containsEntry("surface", surface);
            Map<String, Object> claims = decode(response);
            Map<String, String> handoff = new LinkedHashMap<>();
            handoff.put("Authorization", "Bearer " + bundle.get("access_token"));
            handoff.put("X-User-Token", "Bearer " + token);
            handoff.put(SURFACE_HEADER, surface);
            MockHttpServletResponse refreshed = http.send(withHeaders(post(ROOT + "/keycloak/token-handoff"),
                    handoff));
            assertThat(refreshed.getStatus()).isEqualTo(200);
            assertThat(json(refreshed)).containsEntry("user_id", claims.get("sub"));
            handoff.put(SURFACE_HEADER, "user".equals(surface) ? "manager" : "user");
            assertThat(http.send(withHeaders(post(ROOT + "/keycloak/token-handoff"), handoff)).getStatus())
                    .isEqualTo(403);
            claimsBySurface.add(claims);
        }
        Map<String, Object> user = claimsBySurface.get(0);
        Map<String, Object> manager = claimsBySurface.get(1);
        assertThat(user.get("sub")).isEqualTo(manager.get("sub"));
        assertThat(user).containsEntry("surface", "user").containsEntry("is_admin", false);
        assertThat(manager).containsEntry("surface", "manager").containsEntry("is_admin", false);
        assertThat(rt.rows("identity_user")).hasSize(1);
        assertThat(rt.rows("federated_identity")).hasSize(1);
        assertThat(http.send(post(ROOT + "/keycloak/token-login?surface=manager").header(SURFACE_HEADER, "user")
                .header("Authorization", "Bearer " + token)).getStatus()).isEqualTo(403);
        assertThat(http.send(get(ROOT + "/connections?surface=manager,user")).getStatus()).isEqualTo(422);
    }

    private static MockHttpServletRequestBuilder withHeaders(MockHttpServletRequestBuilder request,
            Map<String, String> headers) {
        headers.forEach(request::header);
        return request;
    }

    // ------------------------------------------------------------------ OIDC callback error redirects

    /** {@code oidc_http} fixture: the legacy server-code connection with a surface, behind /portal/idp. */
    private Client oidcHttp(String surface) {
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("name", "Keycloak");
        connection.put("surface", surface);
        return client(rt.service(serverSettings(connection,
                Map.of("IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", "/portal/idp"))));
    }

    static Stream<Arguments> callbacksWithoutState() {
        return Stream.of(
                Arguments.of("manager", null, "/auth"),
                Arguments.of("user", null, "/portal/auth"),
                Arguments.of("manager,user", "manager", "/auth"),
                Arguments.of("manager,user", "user", "/portal/auth"),
                Arguments.of("manager,user", null, "/portal/auth"));
    }

    @ParameterizedTest
    @MethodSource("callbacksWithoutState")
    void callback_errorWithoutState_usesIngressOrConnection(String surface, String ingress, String expected) {
        // Given a callback for an unknown state
        Client http = oidcHttp(surface);
        MockHttpServletRequestBuilder request = get(ROOT + "/keycloak/callback?state=missing&surface=manager");
        if (ingress != null) {
            request.header(SURFACE_HEADER, ingress);
        }

        // When
        MockHttpServletResponse response = http.send(request);

        // Then the browser returns to the login page of the ingress or connection surface
        assertThat(response.getStatus()).isEqualTo(303);
        assertThat(response.getHeader("Location")).isEqualTo(expected + "?federation_error=authentication_failed");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @ParameterizedTest
    @CsvSource({"manager,/auth", "user,/portal/auth"})
    void callback_sharedOidcError_usesValidatedState(String startedOn, String expected) {
        // Given a login started on one surface of a shared connection
        Client http = oidcHttp("manager,user");
        MockHttpServletResponse login = http.send(get(ROOT + "/keycloak/login?surface=" + startedOn));
        assertThat(login.getStatus()).isEqualTo(303);
        String state = state(login);
        String other = "user".equals(startedOn) ? "manager" : "user";

        // When the issuer reports an error and the query claims the other surface
        MockHttpServletResponse response = http.send(get(ROOT + "/keycloak/callback?state=" + state
                + "&error=access_denied&surface=" + other));

        // Then the redirect follows the validated state, which is consumed
        assertThat(response.getStatus()).isEqualTo(303);
        assertThat(response.getHeader("Location")).isEqualTo(expected + "?federation_error=authentication_failed");
        assertThat(rt.handler.get("federation_login_state", Map.of("request_id", state))).isEmpty();
        assertThat(rt.rows("federation_login_code")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"manager,expired,/auth", "'manager,user',expired,/portal/auth", "'manager,user',unbound,/portal/auth"})
    void callback_errorWithUnverifiedState_ignoresIt(String surface, String failure, String expected) {
        // Given a login started on the manager surface
        Client http = oidcHttp(surface);
        MockHttpServletResponse login = http.send(get(ROOT + "/keycloak/login?surface=manager"));
        assertThat(login.getStatus()).isEqualTo(303);
        String state = state(login);
        if ("expired".equals(failure)) {
            rt.expireLoginState(state);
        } else {
            http.cookies.clear();
        }

        // When the callback cannot be verified
        MockHttpServletResponse response = http.send(get(ROOT + "/keycloak/callback?state=" + state
                + "&code=unused"));

        // Then the unverified state does not choose the login page and the issuer is never asked
        assertThat(response.getStatus()).isEqualTo(303);
        assertThat(response.getHeader("Location")).isEqualTo(expected + "?federation_error=authentication_failed");
        assertThat(rt.callsEndingWith("/token")).isZero();
    }

    @Test
    void callback_duplicateOrOversizedParameters_redirectWithError() {
        // Given a server-code connection
        Client http = oidcHttp("user");

        // When the callback repeats a protocol parameter or carries an oversized state
        MockHttpServletResponse duplicate = http.send(get(ROOT + "/keycloak/callback?state=a&state=b"));
        MockHttpServletResponse oversized = http.send(get(ROOT + "/keycloak/callback?state=" + "s".repeat(129)));

        // Then both fail closed to the login page
        assertThat(duplicate.getHeader("Location")).isEqualTo("/portal/auth?federation_error=authentication_failed");
        assertThat(oversized.getHeader("Location")).isEqualTo("/portal/auth?federation_error=authentication_failed");
        assertThat(http.send(post(ROOT + "/keycloak/callback")).getStatus()).isEqualTo(405);
    }

    // ------------------------------------------------------------------ environment connection surface

    static Stream<Arguments> environmentConnections() {
        Map<String, String> legacyBrowser = new HashMap<>();
        legacyBrowser.put("IDENTITY_FEDERATION_OIDC_FLOW", "browser_pkce");
        legacyBrowser.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", null);
        Map<String, String> sso = Map.of("IDENTITY_SSO_SERVER_URL", ISSUER,
                "IDENTITY_SSO_LOGIN_CLIENT_ID", "identity-center", "IDENTITY_SSO_TOKEN_AUDIENCE", "egress_gateway");
        List<Arguments> out = new ArrayList<>();
        for (Object[] flow : new Object[][] {{"server_code", Map.of()}, {"browser_pkce", legacyBrowser},
            {"browser_pkce", sso}}) {
            for (String[] configured : new String[][] {{null, "user"}, {"", "user"}, {"user", "user"},
                {"manager", "manager"}}) {
                out.add(Arguments.of(flow[0], flow[1], configured[0], configured[1]));
            }
        }
        return out.stream();
    }

    @ParameterizedTest
    @MethodSource("environmentConnections")
    void login_environmentConnectionSurface_isEnforced(String flow, Map<String, String> overrides,
            String configured, String expected) {
        // Given the environment connection with IDENTITY_FEDERATION_OIDC_SURFACE
        Map<String, String> values = new HashMap<>(overrides);
        if (configured != null) {
            values.put("IDENTITY_FEDERATION_OIDC_SURFACE", configured);
        }
        Client http = client(rt.service(OidcTestRuntime.settings(values)));

        // Then it is hidden on the other surface and usable on its own
        assertHiddenOnSurface(http, "user".equals(expected) ? "manager" : "user");
        String sub = environmentLogin(http, expected, flow);
        assertThat(sub).isNotEmpty();
    }

    /** {@code _environment_login}. */
    private String environmentLogin(Client http, String surface, String flow) {
        http.headers.put(SURFACE_HEADER, surface);
        List<Map<String, Object>> listed = connections(http.send(get(ROOT + "/connections")));
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0)).containsEntry("connection_id", "keycloak").containsEntry("flow", flow);
        MockHttpServletResponse response;
        if ("server_code".equals(flow)) {
            MockHttpServletResponse login = http.send(get(ROOT + "/keycloak/login"));
            assertThat(login.getStatus()).isEqualTo(303);
            String state = state(login);
            Map<String, Object> data = rt.stateData(state);
            assertThat(data).containsEntry("surface", surface);
            rt.codes.put("test-code", data);
            MockHttpServletResponse callback = http.send(get(ROOT + "/keycloak/callback?state=" + state
                    + "&code=test-code"));
            assertThat(callback.getStatus()).isEqualTo(303);
            String code = OidcTestRuntime.query(callback.getHeader("Location")).get("federation_code").get(0);
            response = http.send(exchange(code));
        } else {
            response = http.send(post(ROOT + "/keycloak/token-login")
                    .header("Authorization", "Bearer " + rt.browserToken(Map.of())));
        }
        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> claims = decode(response);
        assertThat(claims).containsEntry("surface", surface).containsEntry("is_admin", false);
        return String.valueOf(claims.get("sub"));
    }

    // ------------------------------------------------------------------ system test: demo HTTP flow

    @ParameterizedTest
    @ValueSource(strings = {"", "/portal/idp"})
    void demoFlow_httpRoundTrip_issuesNormalIdentityToken(String publicPrefix) {
        // Given the demo connection only
        Settings settings = Settings.of(Map.of(
                "IDENTITY_FEDERATION_DEMO_ENABLED", "true",
                "IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", publicPrefix,
                "IDENTITY_SEED_ADMIN", "false",
                "IDENTITY_SEED_USER1", "false"));
        Client client = client(rt.service(settings));

        // Then it is listed for the user surface only
        MockHttpServletResponse listed = client.send(get(ROOT + "/connections"));
        assertThat(listed.getStatus()).isEqualTo(200);
        assertThat(json(listed)).isEqualTo(Map.of("connections", List.of(Map.of(
                "connection_id", "enterprise-demo", "name", "Enterprise Demo SSO", "flow", "server_code"))));
        assertThat(json(client.send(get(ROOT + "/connections?surface=manager"))))
                .isEqualTo(Map.of("connections", List.of()));
        String loginUrl = ROOT + "/enterprise-demo/login";
        assertThat(client.send(get(loginUrl + "?surface=manager")).getStatus()).isEqualTo(404);
        for (String untrusted : List.of("%2F%2Fother.example%2Fauth", "%2Fother-app%2Fauth")) {
            assertThat(client.send(get(URI.create(loginUrl + "?return_to=" + untrusted))).getStatus()).isEqualTo(400);
        }
        assertThat(client.send(get(loginUrl + "?surface=manager").header(SURFACE_HEADER, "user")).getStatus())
                .isEqualTo(403);

        // When the login starts / Then the demo IdP page is reached through the public prefix
        MockHttpServletResponse started = client.send(get(loginUrl));
        assertThat(started.getStatus()).isEqualTo(303);
        String upstreamUrl = started.getHeader("Location");
        assertThat(upstreamUrl).startsWith(publicPrefix + ROOT + "/demo/idp/login?");
        MockHttpServletResponse page = client.send(get(upstreamUrl.substring(publicPrefix.length())));
        assertThat(page.getStatus()).isEqualTo(200);
        assertThat(page.getContentAsByteArray()).asString(StandardCharsets.UTF_8).contains("Local simulation only");

        // When the employee signs in at the demo IdP
        String requestId = OidcTestRuntime.query(upstreamUrl).get("authorization_request_id").get(0);
        MockHttpServletResponse callback = demoCallback(client, requestId, "enterprise-admins", Map.of(
                "is_admin", "false"));
        assertThat(callback.getStatus()).isEqualTo(303);
        String location = callback.getHeader("Location");
        String expectedPath = (publicPrefix.endsWith("/idp")
                ? publicPrefix.substring(0, publicPrefix.length() - "/idp".length()) : publicPrefix) + "/auth";
        assertThat(URI.create(location).getPath()).isEqualTo(expectedPath);
        String code = OidcTestRuntime.query(location).get("federation_code").get(0);

        // Then the code is bound to the user surface and single-use
        assertThat(client.send(exchange(code).queryParam("surface", "manager")).getStatus()).isEqualTo(401);
        MockHttpServletResponse exchanged = client.send(exchange(code));
        assertThat(exchanged.getStatus()).isEqualTo(200);
        Map<String, Object> claims = decode(exchanged);
        assertThat(claims).containsEntry("surface", "user").containsEntry("is_admin", false);
        assertThat(json(exchanged)).containsKey("refresh_token");
        assertThat(client.send(exchange(code)).getStatus()).isEqualTo(401);
        Map<String, Object> user = rt.handler.get("identity_user", Map.of("user_id", claims.get("sub")))
                .orElseThrow();
        assertThat(user).containsEntry("display_name", "HTTP Enterprise User").containsEntry("is_admin", false);

        // When the same employee returns with forged admin claims / Then the account is reused and not admin
        MockHttpServletResponse startedAgain = client.send(get(URI.create(loginUrl + "?return_to=%2Fauth")));
        assertThat(startedAgain.getStatus()).isEqualTo(303);
        String againId = OidcTestRuntime.query(startedAgain.getHeader("Location"))
                .get("authorization_request_id").get(0);
        MockHttpServletResponse callbackAgain = demoCallback(client, againId, "employees",
                Map.of("is_admin", "true", "role", "admin"));
        assertThat(callbackAgain.getStatus()).isEqualTo(303);
        String againCode = OidcTestRuntime.query(callbackAgain.getHeader("Location")).get("federation_code").get(0);
        Map<String, Object> downgraded = decode(client.send(exchange(againCode)));
        assertThat(downgraded).containsEntry("sub", claims.get("sub")).containsEntry("is_admin", false);
    }

    private static MockHttpServletResponse demoCallback(Client client, String requestId, String groups,
            Map<String, String> extra) {
        MockHttpServletRequestBuilder request = post(ROOT + "/enterprise-demo/callback")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("authorization_request_id", requestId)
                .param("connection_id", "enterprise-demo")
                .param("employee_id", "employee-http-10086")
                .param("display_name", "HTTP Enterprise User")
                .param("email", "http-user@example.test")
                .param("groups", groups);
        extra.forEach(request::param);
        return client.send(request);
    }

    @Test
    void connections_repeatedSurfaceQuery_usesLastValueLikeStarlette() {
        // Given a connection restricted to the manager surface
        Client http = client(browserService("manager"));

        // When the surface query parameter is repeated / Then the last value wins (no comma-joined 422)
        assertThat(connections(http.send(get(ROOT + "/connections?surface=user&surface=manager"))))
                .extracting(item -> item.get("connection_id")).containsExactly("keycloak");
        assertThat(connections(http.send(get(ROOT + "/connections?surface=manager&surface=user")))).isEmpty();
    }

    @Test
    void connections_invalidPercentEscape_decodesLikeStarletteQueryParams() {
        // Given a raw query whose first escape is invalid and whose second one is valid
        Client http = client(browserService("manager"));
        MockHttpServletRequestBuilder request = get(ROOT + "/connections").with(raw -> {
            raw.setQueryString("surface=%ZZ%6Danager");
            return raw;
        });

        // When
        MockHttpServletResponse response = http.send(request);

        // Then parse_qsl keeps the invalid escape verbatim and still decodes the valid one ("%ZZmanager")
        assertThat(response.getStatus()).isEqualTo(422);
        List<Map<String, Object>> detail = (List<Map<String, Object>>) json(response).get("detail");
        assertThat(detail).singleElement().satisfies(error -> {
            assertThat(error).containsEntry("type", "literal_error").containsEntry("input", "%ZZmanager");
            assertThat(error.get("loc")).isEqualTo(List.of("query", "surface"));
        });
    }

    @Test
    void tokenLogin_noBreakSpaceOnlyToken_isRejectedLikePythonStrip() {
        // Given a bearer header whose token is only a no-break space (Python str.strip removes it)
        Client http = client(browserService("user"));

        // When
        MockHttpServletResponse response = http.send(post(ROOT + "/keycloak/token-login")
                .header("Authorization", "Bearer \u00a0"));

        // Then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(json(response)).containsEntry("detail", "invalid_external_access_token");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void routes_serviceUnavailable_return503() {
        // Given no federation service on the application state
        Client http = client(null);

        // When / Then
        MockHttpServletResponse response = http.send(get(ROOT + "/connections"));
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(json(response)).containsEntry("detail", "federation service is unavailable");
    }
}
