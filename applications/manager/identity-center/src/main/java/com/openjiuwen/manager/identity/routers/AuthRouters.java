/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import com.openjiuwen.manager.identity.core.auth.IdentityAuthService;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.manager.identity.schemas.LogoutBody;
import com.openjiuwen.manager.identity.schemas.RefreshBody;
import com.openjiuwen.manager.identity.schemas.TokenResponse;
import com.openjiuwen.manager.identity.schemas.UserOut;
import com.openjiuwen.manager.identity.security.JwtKeys;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/routers/auth_routers.py.
 *
 * <p>Authentication routes under {@code /v1/auth}: OAuth2 password flow {@code /token}, {@code /me},
 * {@code /me/orgs}, {@code /user-session}, {@code /refresh}, {@code /logout}, {@code /public_key}. Error
 * {@code detail} values are stable codes (the frontend maps them to bilingual messages and falls back to a generic
 * sentence for unknown codes). Error bodies are rendered here exactly like FastAPI's {@code HTTPException} and
 * request-validation responses.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/v1/auth")
public class AuthRouters {
    private static final String DETAIL = "detail";
    private static final int UNPROCESSABLE = 422;
    private static final String MANAGER = IdentityAuthService.SURFACE_MANAGER;
    private static final String USER = IdentityAuthService.SURFACE_USER;
    private static final MediaType PEM = MediaType.parseMediaType("application/x-pem-file");

    /** Login error code to (HTTP status, detail). Unknown codes map to 400 with the code itself as detail. */
    private static final Map<String, ErrorSpec> LOGIN_ERR = Map.of(
            IdentityAuthService.BAD_CREDENTIALS, new ErrorSpec(HttpStatus.UNAUTHORIZED, "auth_bad_credentials"),
            IdentityAuthService.DISABLED, new ErrorSpec(HttpStatus.FORBIDDEN, "auth_disabled"),
            IdentityAuthService.INVALID_REFRESH, new ErrorSpec(HttpStatus.UNAUTHORIZED, "auth_invalid_refresh"));

    private final IdentityAuthService service;
    private final Deps deps;
    private final JwtKeys jwtKeys;

    /**
     * Creates the controller.
     *
     * @param service authentication service
     * @param deps auth dependencies (current claims, login surface)
     * @param jwtKeys JWT signing keys (public key endpoint)
     */
    public AuthRouters(IdentityAuthService service, Deps deps, JwtKeys jwtKeys) {
        this.service = service;
        this.deps = deps;
        this.jwtKeys = jwtKeys;
    }

    /**
     * OAuth2 password flow: form {@code username}/{@code password} to access JWT + refresh token (the Swagger
     * Authorize button of the Python service calls this endpoint).
     *
     * <p>Like FastAPI's {@code OAuth2PasswordRequestForm}, the form fields are read from the request body only
     * (any content type is accepted; a non-form body simply has no fields), the last value of a repeated field
     * wins, and {@code surface} is read from the query string only.
     *
     * @param request current request
     * @return token response or error body
     */
    @PostMapping("/token")
    public ResponseEntity<Object> token(HttpServletRequest request) {
        Map<String, List<String>> query = queryParams(request);
        String grantType = formValue(request, query, "grant_type");
        String username = formValue(request, query, "username");
        String password = formValue(request, query, "password");
        String surface = lastValue(query, "surface");
        List<Map<String, Object>> errors = new ArrayList<>();
        String grant = emptyAsNull(grantType);
        if (grant != null && !"password".equals(grant)) {
            Map<String, Object> err = validationError("string_pattern_mismatch", List.of("body", "grant_type"),
                    "String should match pattern '^password$'", grant);
            err.put("ctx", Map.of("pattern", "^password$"));
            errors.add(err);
        }
        if (emptyAsNull(username) == null) {
            errors.add(missing("username"));
        }
        if (emptyAsNull(password) == null) {
            errors.add(missing("password"));
        }
        surfaceError(surface).ifPresent(errors::add);
        if (!errors.isEmpty()) {
            return unprocessable(errors);
        }
        String effective = Optional.ofNullable(Deps.loginSurface(request, surface)).orElse(MANAGER);
        AuthResult result = service.login(username, password, effective);
        if (result.isError()) {
            return raise(result.error());
        }
        return ResponseEntity.ok(toTokenResponse(result.bundle()));
    }

    /**
     * Current user (from the JWT claims, corrected by the latest database state).
     *
     * @param request current request
     * @return user view or error body
     */
    @GetMapping("/me")
    public ResponseEntity<Object> me(HttpServletRequest request) {
        Map<String, Object> claims = deps.getCurrentClaims(request);
        Optional<Map<String, Object>> user = service.getUser(pyStr(claims.get("sub")));
        if (user.isEmpty() || !IdentityAuthService.isActive(user.get())) {
            return detail(HttpStatus.UNAUTHORIZED, "user not found or disabled");
        }
        Map<String, Object> row = user.get();
        Object displayName = row.get("display_name");
        Object status = row.get("status");
        return ResponseEntity.ok(new UserOut(
                String.valueOf(row.get("user_id")),
                displayName == null ? null : displayName.toString(),
                truthy(row.get("is_admin")),
                status == null ? null : status.toString(),
                groups(claims.get("groups"))));
    }

    /**
     * Organizations the current user may select (the "no organization" entry is omitted when real ones exist).
     *
     * @param request current request
     * @return {@code {"orgs": [...]}}
     */
    @GetMapping("/me/orgs")
    public Map<String, Object> myOrgs(HttpServletRequest request) {
        Map<String, Object> claims = deps.getCurrentClaims(request);
        return Map.of("orgs", service.listMyOrgs(pyStr(claims.get("sub"))));
    }

    /**
     * Returns the active user and their current organizations for user-plane authorization.
     *
     * @param request current request
     * @return {@code {"user_id", "orgs"}} or error body
     */
    @GetMapping("/user-session")
    public ResponseEntity<Object> userSession(HttpServletRequest request) {
        Map<String, Object> claims = deps.getCurrentClaims(request);
        if (!USER.equals(claims.get("surface"))) {
            return detail(HttpStatus.FORBIDDEN, "user session required");
        }
        Object sub = claims.get("sub");
        String userId = sub == null || "".equals(sub) || Boolean.FALSE.equals(sub) ? "" : sub.toString();
        Optional<Map<String, Object>> user = service.getUser(userId);
        if (user.isEmpty() || !IdentityAuthService.isActive(user.get())) {
            return detail(HttpStatus.UNAUTHORIZED, "user not found or disabled");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", userId);
        out.put("orgs", service.listMyOrgs(userId));
        return ResponseEntity.ok(out);
    }

    /**
     * Exchanges a refresh token for a new token bundle (rotating the refresh token).
     *
     * @param body refresh body
     * @param request current request (optional {@code surface} query parameter)
     * @return token response or error body
     */
    @PostMapping("/refresh")
    public ResponseEntity<Object> refresh(@Valid @RequestBody RefreshBody body, HttpServletRequest request) {
        String surface = lastValue(queryParams(request), "surface");
        Optional<Map<String, Object>> surfaceErr = surfaceError(surface);
        if (surfaceErr.isPresent()) {
            return unprocessable(List.of(surfaceErr.get()));
        }
        AuthResult result = service.refresh(body.refreshToken(), Deps.loginSurface(request, surface));
        if (result.isError()) {
            return raise(result.error());
        }
        return ResponseEntity.ok(toTokenResponse(result.bundle()));
    }

    /**
     * Revokes a refresh token.
     *
     * @param body logout body
     * @return {@code {"ok": true}}
     */
    @PostMapping("/logout")
    public Map<String, Object> logout(@Valid @RequestBody LogoutBody body) {
        service.logout(body.refreshToken());
        return Map.of("ok", true);
    }

    /**
     * RS256 public key (PEM). Resource servers verify JWTs locally with it, without calling back this service.
     *
     * @return PEM bytes with media type {@code application/x-pem-file}
     */
    @GetMapping("/public_key")
    public ResponseEntity<byte[]> publicKey() {
        return ResponseEntity.ok().contentType(PEM).body(jwtKeys.publicPem());
    }

    private static TokenResponse toTokenResponse(Map<String, Object> bundle) {
        Object expiresIn = bundle.get("expires_in");
        return new TokenResponse(
                String.valueOf(bundle.get("access_token")),
                String.valueOf(bundle.get("token_type")),
                expiresIn instanceof Number ? ((Number) expiresIn).longValue() : Long.parseLong(expiresIn.toString()),
                String.valueOf(bundle.get("refresh_token")));
    }

    /** Python {@code _raise(code)}: mapped status/detail plus {@code WWW-Authenticate: Bearer}. */
    private static ResponseEntity<Object> raise(String code) {
        ErrorSpec spec = LOGIN_ERR.getOrDefault(code, new ErrorSpec(HttpStatus.BAD_REQUEST, code));
        return ResponseEntity.status(spec.status())
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(Map.of(DETAIL, spec.detail()));
    }

    private static ResponseEntity<Object> detail(HttpStatus status, String detail) {
        return ResponseEntity.status(status).body(Map.of(DETAIL, detail));
    }

    private static ResponseEntity<Object> unprocessable(List<Map<String, Object>> errors) {
        return ResponseEntity.status(HttpStatusCode.valueOf(UNPROCESSABLE)).body(Map.of(DETAIL, errors));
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

    private static Map<String, Object> missing(String field) {
        return validationError("missing", List.of("body", field), "Field required", null);
    }

    private static Map<String, Object> validationError(String type, List<String> loc, String msg, Object input) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("type", type);
        err.put("loc", loc);
        err.put("msg", msg);
        err.put("input", input);
        return err;
    }

    /**
     * Query parameters parsed like Starlette ({@code urllib.parse.parse_qsl(qs, keep_blank_values=True)}).
     *
     * @param request request
     * @return name to values in order of appearance
     */
    private static Map<String, List<String>> queryParams(HttpServletRequest request) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        String qs = request.getQueryString();
        if (qs == null || qs.isEmpty()) {
            return out;
        }
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = unquotePlus(eq < 0 ? pair : pair.substring(0, eq));
            String value = eq < 0 ? "" : unquotePlus(pair.substring(eq + 1));
            out.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        return out;
    }

    /** Python {@code urllib.parse.unquote_plus}: invalid percent escapes are kept verbatim. */
    private static String unquotePlus(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return text.replace('+', ' ');
        }
    }

    /** Starlette {@code MultiDict.get}: the last value of a repeated key, or null when absent. */
    private static String lastValue(Map<String, List<String>> params, String name) {
        List<String> values = params.get(name);
        return values == null || values.isEmpty() ? null : values.get(values.size() - 1);
    }

    /**
     * Last value of a form field sent in the request body. The servlet API merges query-string and body
     * parameters, so the values that came from the query string are discounted.
     */
    private static String formValue(HttpServletRequest request, Map<String, List<String>> query, String name) {
        String[] values = request.getParameterValues(name);
        int fromQuery = query.getOrDefault(name, List.of()).size();
        if (values == null || values.length <= fromQuery) {
            return null;
        }
        return values[values.length - 1];
    }

    /** FastAPI treats an empty form value of a field as not sent. */
    private static String emptyAsNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** Python {@code str(value)}: {@code None} renders as {@code "None"}, booleans as {@code True}/{@code False}. */
    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return value.toString();
    }

    private static List<String> groups(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection) {
            for (Object item : (Collection<?>) raw) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        return value != null;
    }

    /** HTTP status and detail of a mapped login error. */
    private record ErrorSpec(HttpStatus status, String detail) {
    }
}
