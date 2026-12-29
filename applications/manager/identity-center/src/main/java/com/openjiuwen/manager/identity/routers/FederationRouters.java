/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.manager.identity.App;
import com.openjiuwen.manager.identity.HTTPException;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService.CallbackOutcome;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService.TokenIssuers;
import com.openjiuwen.manager.identity.core.federation.LoginService;
import com.openjiuwen.manager.identity.schemas.FederationConnectionOut;
import com.openjiuwen.manager.identity.schemas.FederationConnectionsOut;
import com.openjiuwen.manager.identity.security.FederationCode;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationError;
import com.openjiuwen.runtime.service.UnknownFederationConnection;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of identity_center/routers/federation_routers.py.
 *
 * <p>Browser routes joining enterprise federation to local OAuth2/JWT tokens, mounted at
 * {@code /v1/auth/federation}. Error bodies are FastAPI's {@code {"detail": ...}}; responses that carry tokens
 * or one-time codes are sent with {@code Cache-Control: no-store} and {@code Referrer-Policy: no-referrer}.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/v1/auth/federation")
public class FederationRouters {
    private static final Logger LOG = LoggerFactory.getLogger(FederationRouters.class);
    private static final Map<String, String> PRIVATE_HEADERS =
        Map.of(HttpHeaders.CACHE_CONTROL, "no-store", "Referrer-Policy", "no-referrer");
    private static final Pattern BINDING_PATTERN = Pattern.compile("[A-Za-z0-9_-]{43,128}");
    private static final String DETAIL = "detail";
    private static final String USER = "user";
    private static final String MANAGER = "manager";
    private static final String INVALID_EXTERNAL_TOKEN = "invalid_external_access_token";
    private static final int MAX_TOKEN_LENGTH = 32768;
    private static final int MAX_STATE_LENGTH = 128;
    private static final int MAX_CODE_LENGTH = 4096;
    private static final int MAX_EXCHANGE_CODE_LENGTH = 256;
    private static final int UNPROCESSABLE = 422;
    private static final int BINDING_BYTES = 32;
    private static final Pattern PLACEHOLDER = Pattern.compile("%([1-4])\\$s");
    private static final String LOCATION_SAFE = ":/%#?=@[]!$&'()*+,;";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final MediaType HTML_UTF8 = MediaType.parseMediaType("text/html; charset=utf-8");

    private final App app;
    private final Deps deps;
    private final TokenIssuers issuers;

    /**
     * Creates the controller.
     *
     * @param app application lifespan holding the federation service (Python {@code app.state})
     * @param deps auth dependencies (current claims)
     * @param authService local token issuing service
     * @param federationCode sealing of handed-off access tokens
     */
    public FederationRouters(App app, Deps deps, IdentityAuthService authService, FederationCode federationCode) {
        this.app = app;
        this.deps = deps;
        this.issuers = new TokenIssuers(authService, federationCode);
    }

    /**
     * Python {@code get_federation_service}: the service, or 503 when federation is unavailable.
     *
     * @return the federation service
     * @throws HTTPException 503 when the service is not available
     */
    public IdentityFederationService getFederationService() {
        return app.federationService().orElseThrow(
            () -> new HTTPException(HttpStatus.SERVICE_UNAVAILABLE.value(), "federation service is unavailable"));
    }

    /**
     * List enabled enterprise login choices without exposing issuer details.
     *
     * @param request current request (query {@code surface}: optional requested login surface)
     * @return the connections offered on the surface
     */
    @GetMapping("/connections")
    public ResponseEntity<Object> listConnections(HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        String surface = lastValue(queryParams(request), "surface");
        requireValidSurface(surface);
        String effective = Optional.ofNullable(Deps.loginSurface(request, surface)).orElse(USER);
        List<FederationConnectionOut> out = new ArrayList<>();
        for (FederationConnection connection : service.connections()) {
            if (service.supportsSurface(connection.connectionId(), effective)) {
                out.add(new FederationConnectionOut(connection.connectionId(), connection.organizationName(),
                    service.flow(connection.connectionId())));
            }
        }
        return ResponseEntity.ok(new FederationConnectionsOut(out));
    }

    /**
     * Public browser PKCE configuration of a connection.
     *
     * @param connectionId connection id
     * @param request current request (query {@code surface}: optional requested login surface)
     * @return the configuration
     */
    @GetMapping("/{connection_id}/configuration")
    public ResponseEntity<Object> browserConfiguration(@PathVariable("connection_id") String connectionId,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        String surface = lastValue(queryParams(request), "surface");
        requireValidSurface(surface);
        try {
            service.requireSurface(connectionId,
                Optional.ofNullable(Deps.loginSurface(request, surface)).orElse(USER));
            return withPrivateHeaders(ResponseEntity.ok()).body(service.browserConfiguration(connectionId));
        } catch (UnknownFederationConnection exc) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), exc.getMessage());
        } catch (FederationError exc) {
            throw new HTTPException(HttpStatus.BAD_REQUEST.value(), exc.getMessage());
        }
    }

    /**
     * Logs in with an access token obtained by the browser PKCE flow ({@code Authorization: Bearer ...}).
     *
     * @param connectionId connection id
     * @param request current request (query {@code surface}: optional requested login surface)
     * @return the local token response
     */
    @PostMapping("/{connection_id}/token-login")
    public ResponseEntity<Object> browserTokenLogin(@PathVariable("connection_id") String connectionId,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        String surface = lastValue(queryParams(request), "surface");
        requireValidSurface(surface);
        String token = bearerToken(request.getHeader(HttpHeaders.AUTHORIZATION));
        AuthResult result;
        try {
            result = service.loginWithAccessToken(connectionId, LoginService.pyStrip(token),
                Optional.ofNullable(Deps.loginSurface(request, surface)).orElse(USER), issuers);
        } catch (UnknownFederationConnection exc) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), exc.getMessage(), PRIVATE_HEADERS);
        } catch (FederationError exc) {
            throw new HTTPException(HttpStatus.UNAUTHORIZED.value(), INVALID_EXTERNAL_TOKEN, PRIVATE_HEADERS);
        }
        if (result.isError()) {
            int status = "disabled".equals(result.error()) ? HttpStatus.FORBIDDEN.value()
                : HttpStatus.UNAUTHORIZED.value();
            throw new HTTPException(status, result.error(), PRIVATE_HEADERS);
        }
        return withPrivateHeaders(ResponseEntity.ok()).body(federatedTokenResponse(result.bundle()));
    }

    /**
     * Hands a refreshed customer access token ({@code X-User-Token: Bearer ...}) to the current session.
     *
     * @param connectionId connection id
     * @param request current request
     * @return the federation access token
     */
    @PostMapping("/{connection_id}/token-handoff")
    public ResponseEntity<Object> refreshHandoff(@PathVariable("connection_id") String connectionId,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        Map<String, Object> claims = deps.getCurrentClaims(request);
        String token = bearerToken(request.getHeader("X-User-Token"));
        try {
            service.requireSurface(connectionId, String.valueOf(claims.get("surface")));
            Map<String, Object> handoff = service.refreshTokenHandoff(
                connectionId, LoginService.pyStrip(token), String.valueOf(claims.get("sub")), issuers);
            return withPrivateHeaders(ResponseEntity.ok()).body(federationAccessToken(handoff));
        } catch (UnknownFederationConnection exc) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), exc.getMessage(), PRIVATE_HEADERS);
        } catch (FederationError exc) {
            throw new HTTPException(HttpStatus.FORBIDDEN.value(), "invalid_external_token_binding",
                PRIVATE_HEADERS);
        }
    }

    /**
     * Starts a federation login and redirects the browser to the identity provider.
     *
     * @param connectionId connection id
     * @param request current request (query {@code return_to} and {@code surface})
     * @return 303 redirect, with the browser binding cookie for OIDC
     */
    @GetMapping("/{connection_id}/login")
    public ResponseEntity<Object> beginLogin(@PathVariable("connection_id") String connectionId,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        Map<String, List<String>> query = queryParams(request);
        String returnTo = lastValue(query, "return_to");
        String surface = lastValue(query, "surface");
        requireValidSurface(surface);
        boolean bound;
        String binding;
        String loginUrl;
        try {
            String effective = Optional.ofNullable(Deps.loginSurface(request, surface)).orElse(USER);
            service.requireSurface(connectionId, effective);
            bound = service.requiresBrowserBinding(connectionId);
            binding = cookie(request, service.browserCookieName()).orElse("");
            if (!BINDING_PATTERN.matcher(binding).matches()) {
                binding = newBinding();
            }
            String target = returnTo == null || returnTo.isEmpty() ? service.loginPath(effective) : returnTo;
            loginUrl = service.beginLogin(connectionId, target, bound ? binding : null, effective);
        } catch (UnknownFederationConnection exc) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), exc.getMessage());
        } catch (FederationError exc) {
            throw new HTTPException(HttpStatus.BAD_REQUEST.value(), exc.getMessage());
        }
        ResponseEntity.BodyBuilder builder = withPrivateHeaders(ResponseEntity.status(HttpStatus.SEE_OTHER))
            .header(HttpHeaders.LOCATION, quoteLocation(loginUrl));
        if (bound) {
            builder.header(HttpHeaders.SET_COOKIE, setCookie(service, binding));
        }
        return builder.build();
    }

    /**
     * OIDC query callback: only a server-validated identity can create a local code.
     *
     * @param connectionId connection id
     * @param request current request
     * @return 303 redirect to the return target or to the login page with {@code federation_error}
     */
    @GetMapping("/{connection_id}/callback")
    public ResponseEntity<Object> completeOidcLogin(@PathVariable("connection_id") String connectionId,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        String surface = null;
        String redirectUrl;
        try {
            surface = Deps.loginSurface(request, null);
            if (surface != null) {
                service.requireSurface(connectionId, surface);
            }
            if (!service.requiresBrowserBinding(connectionId)) {
                throw new HTTPException(HttpStatus.METHOD_NOT_ALLOWED.value(),
                    "this provider requires a POST callback");
            }
            Map<String, List<String>> query = queryParams(request);
            Map<String, String> parameters = new LinkedHashMap<>();
            query.forEach((key, values) -> parameters.put(key, values.get(values.size() - 1)));
            for (String key : List.of("code", "state", "iss", "error")) {
                if (query.getOrDefault(key, List.of()).size() > 1) {
                    throw new FederationError("duplicate OIDC callback parameter");
                }
            }
            if (codePoints(parameters.getOrDefault("state", "")) > MAX_STATE_LENGTH
                || codePoints(parameters.getOrDefault("code", "")) > MAX_CODE_LENGTH) {
                throw new FederationError("invalid OIDC callback parameter");
            }
            CallbackOutcome outcome = service.completeCallback(connectionId, parameters,
                cookie(request, service.browserCookieName()).orElse(null), surface, issuers);
            redirectUrl = outcome.redirectUrl();
        } catch (UnknownFederationConnection exc) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), exc.getMessage());
        } catch (FederationError exc) {
            // Never echo upstream error descriptions, authorization codes or state.
            LOG.warn("federation.oidc_login_failed connection_id={} reason={}", connectionId, exc.getMessage());
            String loginPath = service.callbackErrorPath(connectionId, surface, exc);
            redirectUrl = loginPath + "?federation_error=authentication_failed";
        }
        return withPrivateHeaders(ResponseEntity.status(HttpStatus.SEE_OTHER))
            .header(HttpHeaders.LOCATION, quoteLocation(redirectUrl)).build();
    }

    /**
     * Render the explicitly labelled development-only enterprise login form.
     *
     * @param request current request (query {@code connection_id} and {@code authorization_request_id})
     * @return the HTML form
     */
    @GetMapping("/demo/idp/login")
    public ResponseEntity<Object> demoLogin(HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        Map<String, List<String>> query = queryParams(request);
        String connectionId = lastValue(query, "connection_id");
        String authorizationRequestId = lastValue(query, "authorization_request_id");
        List<Map<String, Object>> errors = new ArrayList<>();
        if (connectionId == null) {
            errors.add(validationError("missing", List.of("query", "connection_id"), "Field required", null));
        }
        if (authorizationRequestId == null) {
            errors.add(validationError("missing", List.of("query", "authorization_request_id"), "Field required",
                null));
        }
        if (!errors.isEmpty()) {
            throw new HTTPException(UNPROCESSABLE, errors);
        }
        if (!service.demoEnabled() || !"enterprise-demo".equals(connectionId)) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), "demo federation is disabled");
        }
        try {
            service.requirePendingRequest(connectionId, authorizationRequestId);
        } catch (FederationError exc) {
            throw new HTTPException(HttpStatus.BAD_REQUEST.value(), exc.getMessage());
        }
        String safeConnection = htmlEscape(connectionId);
        String safeRequest = htmlEscape(authorizationRequestId);
        String safeAdminGroup = htmlEscape(service.demoAdminGroup());
        String action = htmlEscape(service.publicPath("/v1/auth/federation/" + connectionId + "/callback"));
        String page = """
            <!doctype html>
            <html><head><meta charset="utf-8"><title>Enterprise Demo IdP</title>
            <style>
            body{font-family:system-ui;max-width:460px;margin:60px auto;color:#222}
            .card{border:1px solid #ddd;border-radius:12px;padding:24px}
            label,input,button{display:block;width:100%;box-sizing:border-box}
            input{padding:10px;margin:6px 0 14px}button{padding:11px}
            .warning{background:#fff3cd;padding:10px;border-radius:6px;font-size:14px}
            </style></head><body><div class="card">
            <h2>Enterprise Demo IdP</h2>
            <p class="warning">Local simulation only. No SAML XML is accepted or verified.</p>
            <form method="post" action="%1$s">
            <input type="hidden" name="authorization_request_id" value="%2$s">
            <input type="hidden" name="connection_id" value="%3$s">
            <label>Employee ID<input name="employee_id" value="employee-10086" required></label>
            <label>Display name<input name="display_name" value="Enterprise Alice" required></label>
            <label>Email<input name="email" value="alice@enterprise.example"></label>
            <label>Groups (comma-separated)<input name="groups" value="employees"></label>
            <p>Use <code>%4$s</code> to simulate a verified enterprise admin group.</p>
            <button type="submit">Enterprise sign in</button></form>
            </div></body></html>""";
        Map<String, String> values = Map.of("1", action, "2", safeRequest, "3", safeConnection, "4", safeAdminGroup);
        Matcher matcher = PLACEHOLDER.matcher(page);
        StringBuilder body = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(body, Matcher.quoteReplacement(values.get(matcher.group(1))));
        }
        matcher.appendTail(body);
        return ResponseEntity.ok().contentType(HTML_UTF8).body(body.toString());
    }

    /**
     * Form-post callback of server-code providers that do not need a browser binding (demo provider).
     *
     * @param connectionId connection id
     * @param request current request
     * @return 303 redirect to the return target
     */
    @PostMapping("/{connection_id}/callback")
    public ResponseEntity<Object> completeLogin(@PathVariable("connection_id") String connectionId,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        Map<String, String> parameters = formValues(request);
        String redirectUrl;
        try {
            String surface = Deps.loginSurface(request, null);
            if (surface != null) {
                service.requireSurface(connectionId, surface);
            }
            if (service.requiresBrowserBinding(connectionId)) {
                throw new HTTPException(HttpStatus.METHOD_NOT_ALLOWED.value(), "OIDC requires a GET callback");
            }
            redirectUrl = service.completeCallback(connectionId, parameters, null, surface, issuers).redirectUrl();
        } catch (UnknownFederationConnection exc) {
            throw new HTTPException(HttpStatus.NOT_FOUND.value(), exc.getMessage());
        } catch (FederationError exc) {
            throw new HTTPException(HttpStatus.BAD_REQUEST.value(), exc.getMessage());
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .header(HttpHeaders.LOCATION, quoteLocation(redirectUrl)).build();
    }

    /**
     * Redeems the one-time {@code federation_code} for local tokens.
     *
     * @param body JSON body {@code {"code": "..."}}
     * @param request current request (query {@code surface}: optional requested login surface)
     * @return the local token response
     */
    @PostMapping("/exchange")
    public ResponseEntity<Object> exchangeCode(@RequestBody(required = false) JsonNode body,
        HttpServletRequest request) {
        IdentityFederationService service = getFederationService();
        String surface = lastValue(queryParams(request), "surface");
        List<Map<String, Object>> errors = new ArrayList<>();
        surfaceError(surface).ifPresent(errors::add);
        String code = validateExchangeBody(body, errors);
        if (!errors.isEmpty()) {
            throw new HTTPException(UNPROCESSABLE, errors);
        }
        AuthResult result = service.exchangeCode(code,
            Optional.ofNullable(Deps.loginSurface(request, surface)).orElse(USER),
            cookie(request, service.browserCookieName()).orElse(null), issuers);
        if (result.isError()) {
            int status = "disabled".equals(result.error()) ? HttpStatus.FORBIDDEN.value()
                : HttpStatus.UNAUTHORIZED.value();
            throw new HTTPException(status, result.error());
        }
        return withPrivateHeaders(ResponseEntity.ok()).body(federatedTokenResponse(result.bundle()));
    }

    private static ResponseEntity.BodyBuilder withPrivateHeaders(ResponseEntity.BodyBuilder builder) {
        for (Map.Entry<String, String> header : PRIVATE_HEADERS.entrySet()) {
            builder.header(header.getKey(), header.getValue());
        }
        return builder;
    }

    /** {@code scheme, _, token = header.partition(" ")} with the Python acceptance rules. */
    private static String bearerToken(String header) {
        String value = header == null ? "" : header;
        int space = value.indexOf(' ');
        String scheme = space < 0 ? value : value.substring(0, space);
        String token = space < 0 ? "" : value.substring(space + 1);
        if (!"bearer".equalsIgnoreCase(scheme) || LoginService.pyStrip(token).isEmpty()
            || codePoints(token) > MAX_TOKEN_LENGTH) {
            throw new HTTPException(HttpStatus.UNAUTHORIZED.value(), INVALID_EXTERNAL_TOKEN, PRIVATE_HEADERS);
        }
        return token;
    }

    /** Starlette {@code set_cookie(httponly, samesite="lax", secure, max_age, path)} header value. */
    private static String setCookie(IdentityFederationService service, String binding) {
        StringBuilder out = new StringBuilder();
        out.append(service.browserCookieName()).append('=').append(binding)
            .append("; HttpOnly; Max-Age=").append(service.browserCookieTtl())
            .append("; Path=").append(service.browserCookiePath())
            .append("; SameSite=lax");
        if (service.secureBrowserCookie()) {
            out.append("; Secure");
        }
        return out.toString();
    }

    /** Starlette {@code RedirectResponse}: {@code quote(url, safe=":/%#?=@[]!$&'()*+,;")}. */
    private static String quoteLocation(String url) {
        StringBuilder out = new StringBuilder();
        for (byte b : url.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-' || c == '~';
            if (unreserved || (c < 0x80 && LOCATION_SAFE.indexOf(c) >= 0)) {
                out.append((char) c);
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return out.toString();
    }

    private static String newBinding() {
        byte[] bytes = new byte[BINDING_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Optional<String> cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        Optional<String> found = Optional.empty();
        if (cookies != null) {
            for (Cookie item : cookies) {
                if (name.equals(item.getName())) {
                    found = Optional.ofNullable(item.getValue());
                }
            }
        }
        return found;
    }

    /**
     * Starlette {@code request.query_params}: {@code parse_qsl(query_string, keep_blank_values=True)} of the URL
     * query only (the servlet parameter map would also merge form fields of the body).
     */
    private static Map<String, List<String>> queryParams(HttpServletRequest request) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        // Same parser as Starlette: invalid percent escapes stay verbatim while valid ones are still decoded.
        for (String[] pair : LoginService.parseQsl(request.getQueryString(), true)) {
            out.computeIfAbsent(pair[0], key -> new ArrayList<>()).add(pair[1]);
        }
        return out;
    }

    /** Starlette {@code MultiDict.get}: the last value of a repeated key, or {@code null} when absent. */
    private static String lastValue(Map<String, List<String>> params, String name) {
        List<String> values = params.get(name);
        return values == null || values.isEmpty() ? null : values.get(values.size() - 1);
    }

    /**
     * {@code {key: str(value) for key, value in (await request.form()).items()}}: the last value of every form
     * field of the body. The servlet API merges query-string values first, so those are discounted.
     */
    private static Map<String, String> formValues(HttpServletRequest request) {
        Map<String, List<String>> query = queryParams(request);
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
            String[] values = entry.getValue();
            int fromQuery = query.getOrDefault(entry.getKey(), List.of()).size();
            if (values != null && values.length > fromQuery) {
                out.put(entry.getKey(), values[values.length - 1]);
            }
        }
        return out;
    }

    private static int codePoints(String value) {
        return value.codePointCount(0, value.length());
    }

    private static Map<String, Object> federatedTokenResponse(Map<String, Object> result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("access_token", result.get("access_token"));
        out.put("token_type", result.getOrDefault("token_type", "bearer"));
        out.put("expires_in", result.get("expires_in"));
        out.put("refresh_token", result.get("refresh_token"));
        Object federation = result.get("federation");
        if (federation instanceof Map) {
            out.put("federation", federationAccessToken((Map<?, ?>) federation));
        }
        if (result.get("federation_expires_at") != null) {
            out.put("federation_expires_at", result.get("federation_expires_at"));
        }
        return out;
    }

    private static Map<String, Object> federationAccessToken(Map<?, ?> federation) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("connection_id", federation.get("connection_id"));
        out.put("user_id", federation.get("user_id"));
        out.put("access_token", federation.get("access_token"));
        Object tokenType = federation.get("token_type");
        out.put("token_type", tokenType == null ? "Bearer" : tokenType);
        return out;
    }

    /** Pydantic validation of {@code FederationCodeExchangeBody} ({@code code: str}, 1..256 characters). */
    private static String validateExchangeBody(JsonNode body, List<Map<String, Object>> errors) {
        if (body == null || body.isMissingNode() || body.isNull()) {
            errors.add(validationError("missing", List.of("body"), "Field required", null));
            return "";
        }
        if (!body.isObject()) {
            errors.add(validationError("model_attributes_type", List.of("body"),
                "Input should be a valid dictionary or object to extract fields from", body));
            return "";
        }
        JsonNode code = body.get("code");
        if (code == null) {
            errors.add(validationError("missing", List.of("body", "code"), "Field required", body));
            return "";
        }
        if (!code.isTextual()) {
            errors.add(validationError("string_type", List.of("body", "code"), "Input should be a valid string",
                code));
            return "";
        }
        String text = code.textValue();
        int length = codePoints(text);
        if (length < 1) {
            Map<String, Object> err = validationError("string_too_short", List.of("body", "code"),
                "String should have at least 1 character", text);
            err.put("ctx", Map.of("min_length", 1));
            errors.add(err);
        } else if (length > MAX_EXCHANGE_CODE_LENGTH) {
            Map<String, Object> err = validationError("string_too_long", List.of("body", "code"),
                "String should have at most 256 characters", text);
            err.put("ctx", Map.of("max_length", MAX_EXCHANGE_CODE_LENGTH));
            errors.add(err);
        } else {
            return text;
        }
        return "";
    }

    private static void requireValidSurface(String surface) {
        Optional<Map<String, Object>> error = surfaceError(surface);
        if (error.isPresent()) {
            throw new HTTPException(UNPROCESSABLE, List.of(error.get()));
        }
    }

    /** FastAPI {@code LoginSurface | None} query validation (Pydantic {@code literal_error}). */
    private static Optional<Map<String, Object>> surfaceError(String surface) {
        if (surface == null || MANAGER.equals(surface) || USER.equals(surface)) {
            return Optional.empty();
        }
        Map<String, Object> err = validationError("literal_error", List.of("query", "surface"),
            "Input should be 'manager' or 'user'", surface);
        err.put("ctx", Map.of("expected", "'manager' or 'user'"));
        return Optional.of(err);
    }

    private static Map<String, Object> validationError(String type, List<String> loc, String msg, Object input) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("type", type);
        err.put("loc", loc);
        err.put("msg", msg);
        err.put("input", input);
        return err;
    }

    /** Python {@code html.escape(value, quote=True)}. */
    private static String htmlEscape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#x27;");
    }
}
