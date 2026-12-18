/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.WebUtils;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.ValueInstantiationException;

/**
 * Port of identity_center/app.py (the FastAPI default exception handlers installed by {@code FastAPI(...)}).
 *
 * <p>Renders errors exactly like FastAPI/Starlette:
 * <ul>
 *   <li>{@link HTTPException} and any Spring {@link ResponseStatusException}: status, extra headers and
 *       {@code {"detail": detail}} (no body for 1xx/204/205/304).</li>
 *   <li>Request validation failures (bean validation, missing/ill-typed query, header or body values, invalid
 *       JSON, non-JSON bodies): 422 with {@code {"detail": [{"type", "loc", "msg", "input", "ctx"?}, ...]}} using
 *       the pydantic error types and messages. Like pydantic, errors are listed in field declaration order with
 *       at most one error per location ({@code missing}/type errors before length, length before pattern), and
 *       {@code input} is the value as received: the query string text, or the JSON value at the location (for
 *       {@code missing}, the enclosing JSON object). The raw JSON body is captured by this advice
 *       ({@link RequestBodyAdvice}) for that purpose.</li>
 *   <li>Unknown path: Starlette {@code redirect_slashes}, i.e. 307 to the same URL with the trailing slash added
 *       or removed when that path is a route; otherwise 404 {@code {"detail": "Not Found"}}.</li>
 *   <li>Other Spring MVC errors (wrong method 405 with {@code Allow}, ...): {@code {"detail": "<reason
 *       phrase>"}}.</li>
 *   <li>Anything else: 500 {@code text/plain} {@code Internal Server Error} without CORS headers (Starlette
 *       ServerErrorMiddleware, which sits outside the CORS middleware).</li>
 * </ul>
 * This advice has the lowest precedence; other advices of the app must declare a higher {@code @Order} so their
 * specific handlers win over the catch-all here.
 *
 * <p>Known differences: Jackson stops at the first unreadable value of a JSON body, and explicit {@code null}s
 * of non-optional fields are reported before (not together with) constraint errors, so such bodies may report
 * fewer errors than pydantic; {@code json_invalid} carries Jackson's offset and message instead of the
 * position and message of Python's {@code json} module.
 *
 * @since 2026-12-18
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class ExceptionHandlers implements RequestBodyAdvice {
    /** Request attribute holding the raw JSON request body bytes read by Spring MVC. */
    public static final String RAW_BODY_ATTRIBUTE = ExceptionHandlers.class.getName() + ".rawBody";

    private static final Logger LOG = LoggerFactory.getLogger(ExceptionHandlers.class);
    private static final int UNPROCESSABLE = 422;
    private static final int TEMPORARY_REDIRECT = 307;
    private static final int NOT_FOUND = 404;
    private static final int METHOD_NOT_ALLOWED = 405;
    private static final int RANK_OTHER = 4;
    private static final Pattern PATH_SEGMENT = Pattern.compile("([^.\\[\\]]+)|\\[(\\d+)]|\\[([^\\]]*)]");
    private static final PropertyNamingStrategies.SnakeCaseStrategy SNAKE =
            new PropertyNamingStrategies.SnakeCaseStrategy();
    private static final ObjectMapper RAW_JSON = new ObjectMapper();
    private static final MediaType TEXT_PLAIN_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);
    private static final Object ABSENT = new Object();

    private final ObjectProvider<RouteTable> routes;

    /**
     * Creates the handlers without route information ({@code redirect_slashes} disabled), for standalone setups.
     */
    public ExceptionHandlers() {
        this(null);
    }

    /**
     * Creates the handlers.
     *
     * @param routes route table used by {@code redirect_slashes}; may be null
     */
    @Autowired
    public ExceptionHandlers(ObjectProvider<RouteTable> routes) {
        this.routes = routes;
    }

    // ------------------------------------------------------------------ raw body capture (RequestBodyAdvice)

    @Override
    public boolean supports(MethodParameter methodParameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage, MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        byte[] bytes;
        try (InputStream in = inputMessage.getBody()) {
            bytes = in.readAllBytes();
        }
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes != null) {
            attributes.setAttribute(RAW_BODY_ATTRIBUTE, bytes, RequestAttributes.SCOPE_REQUEST);
        }
        HttpHeaders headers = inputMessage.getHeaders();
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(bytes);
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }
        };
    }

    /**
     * pydantic rejects {@code null} for fields that are not {@code Optional}; Jackson cannot tell an explicit
     * {@code null} from an absent creator property, so explicit nulls are checked here against the raw JSON. A
     * record component is non-nullable when it is primitive, a collection (Python list fields always have a list
     * default) or {@code @NotNull}; list items are never nullable.
     *
     * @throws RequestValidationError when the body has explicit nulls for non-nullable fields
     */
    @Override
    public Object afterBodyRead(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
            Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        Object bytes = attributes == null ? null
                : attributes.getAttribute(RAW_BODY_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        Object raw = parseJson(bytes);
        if (raw == ABSENT) {
            return body;
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        List<Object> loc = new ArrayList<>();
        loc.add("body");
        explicitNullErrors(raw, targetType, loc, errors);
        if (!errors.isEmpty()) {
            throw new RequestValidationError(errors);
        }
        return body;
    }

    private static void explicitNullErrors(Object raw, Type type, List<Object> loc, List<Map<String, Object>> out) {
        Class<?> rawClass = rawClass(type);
        if (rawClass.isRecord() && raw instanceof Map) {
            Map<?, ?> object = (Map<?, ?>) raw;
            for (RecordComponent component : rawClass.getRecordComponents()) {
                String name = wireName(component);
                if (!object.containsKey(name)) {
                    continue;
                }
                Object value = object.get(name);
                List<Object> childLoc = new ArrayList<>(loc);
                childLoc.add(name);
                if (value == null) {
                    if (!isNullable(component)) {
                        out.add(typeError(component.getType(), null, childLoc));
                    }
                } else {
                    explicitNullErrors(value, component.getGenericType(), childLoc, out);
                }
            }
        } else if (Collection.class.isAssignableFrom(rawClass) && raw instanceof List) {
            Type element = elementType(type);
            List<?> items = (List<?>) raw;
            for (int i = 0; i < items.size(); i++) {
                List<Object> childLoc = new ArrayList<>(loc);
                childLoc.add(i);
                if (items.get(i) == null) {
                    out.add(typeError(rawClass(element), null, childLoc));
                } else {
                    explicitNullErrors(items.get(i), element, childLoc, out);
                }
            }
        }
    }

    private static boolean isNullable(RecordComponent component) {
        Class<?> type = component.getType();
        Class<jakarta.validation.constraints.NotNull> notNull = jakarta.validation.constraints.NotNull.class;
        // @NotNull propagates from the record component to the accessor and, as a type annotation, to its type.
        boolean required = component.getAccessor().isAnnotationPresent(notNull)
                || component.getAnnotatedType().isAnnotationPresent(notNull);
        return !type.isPrimitive() && !Collection.class.isAssignableFrom(type) && !required;
    }

    private static String wireName(RecordComponent component) {
        JsonProperty property = component.getAnnotation(JsonProperty.class);
        if (property != null && !property.value().isEmpty()) {
            return property.value();
        }
        return SNAKE.translate(component.getName());
    }

    @Override
    public Object handleEmptyBody(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
            Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        return body;
    }

    // ------------------------------------------------------------------ handlers

    /**
     * FastAPI {@code http_exception_handler}.
     *
     * @param exc HTTP error
     * @return {@code {"detail": ...}} response
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Object> httpExceptionHandler(ResponseStatusException exc) {
        Object detail;
        if (exc instanceof HTTPException) {
            detail = ((HTTPException) exc).detail();
        } else {
            detail = exc.getReason() == null ? HTTPException.phrase(exc.getStatusCode().value()) : exc.getReason();
        }
        return detailResponse(exc.getStatusCode(), exc.getHeaders(), detail);
    }

    /**
     * Bean validation of a {@code @Valid} body or {@code @ModelAttribute} query object.
     *
     * @param exc validation error
     * @param request current request
     * @return 422 response
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> methodArgumentNotValid(MethodArgumentNotValidException exc,
            HttpServletRequest request) {
        MethodParameter parameter = exc.getParameter();
        String location = location(parameter);
        Type rootType = parameter == null ? Object.class : parameter.getGenericParameterType();
        return validationResponse(bindingErrors(exc.getBindingResult(), location, rootType, request));
    }

    /**
     * Method-level validation of handler parameters.
     *
     * @param exc validation error
     * @param request current request
     * @return 422 response
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Object> handlerMethodValidation(HandlerMethodValidationException exc,
            HttpServletRequest request) {
        List<Ranked> errors = new ArrayList<>();
        exc.getParameterValidationResults().forEach(result -> {
            MethodParameter parameter = result.getMethodParameter();
            String location = location(parameter);
            String name = parameterName(parameter);
            result.getResolvableErrors().forEach(error -> {
                if (error instanceof FieldError) {
                    errors.add(fieldError((FieldError) error, location, null, parameter.getGenericParameterType(),
                            request));
                } else {
                    List<Object> loc = new ArrayList<>(List.of(location));
                    if (!"body".equals(location)) {
                        loc.add(name);
                    }
                    String code = error.getCodes() == null || error.getCodes().length == 0
                            ? "" : lastSegment(error.getCodes()[error.getCodes().length - 1]);
                    Map<String, Object> out = constraintError(code, Map.of(), result.getArgument(), loc,
                            error.getDefaultMessage());
                    errors.add(new Ranked(List.of(parameter.getParameterIndex()), withReceivedInput(out, request)));
                }
            });
        });
        return validationResponse(pydanticOrder(errors));
    }

    /**
     * FastAPI {@code request_validation_exception_handler}.
     *
     * @param exc validation error
     * @return 422 response
     */
    @ExceptionHandler(RequestValidationError.class)
    public ResponseEntity<Object> requestValidation(RequestValidationError exc) {
        return validationResponse(new ArrayList<>(exc.errors()));
    }

    /**
     * Programmatic {@code @Validated} violations.
     *
     * @param exc violations
     * @return 422 response
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> constraintViolation(ConstraintViolationException exc) {
        List<Map<String, Object>> errors = new ArrayList<>();
        for (ConstraintViolation<?> violation : exc.getConstraintViolations()) {
            String leaf = "";
            for (Path.Node node : violation.getPropertyPath()) {
                leaf = node.getName() == null ? leaf : node.getName();
            }
            List<Object> loc = new ArrayList<>(List.of("query", SNAKE.translate(leaf)));
            String code = violation.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName();
            errors.add(constraintError(code, violation.getConstraintDescriptor().getAttributes(),
                    violation.getInvalidValue(), loc, violation.getMessage()));
        }
        return validationResponse(errors);
    }

    /**
     * Missing query parameter.
     *
     * @param exc error
     * @return 422 response
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Object> missingParameter(MissingServletRequestParameterException exc) {
        return validationResponse(List.of(missing(List.of("query", exc.getParameterName()))));
    }

    /**
     * Missing header.
     *
     * @param exc error
     * @return 422 response
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Object> missingHeader(MissingRequestHeaderException exc) {
        String name = exc.getHeaderName().toLowerCase(java.util.Locale.ROOT).replace('-', '_');
        return validationResponse(List.of(missing(List.of("header", name))));
    }

    /**
     * Query or path value that cannot be converted to the declared type.
     *
     * @param exc error
     * @return 422 response
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Object> typeMismatch(MethodArgumentTypeMismatchException exc) {
        List<Object> loc = List.of(location(exc.getParameter()), exc.getName());
        return validationResponse(List.of(typeError(exc.getRequiredType(), exc.getValue(), loc)));
    }

    /**
     * Unreadable request body (missing, invalid JSON, wrong JSON types).
     *
     * @param exc error
     * @param request current request
     * @return 422 response
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Object> notReadable(HttpMessageNotReadableException exc, HttpServletRequest request) {
        return validationResponse(List.of(withReceivedInput(bodyError(exc), request)));
    }

    /**
     * Body with a content type the handler cannot read: FastAPI only decodes JSON content types and validates the
     * raw text of any other body against the model.
     *
     * @param exc error
     * @param request current request
     * @return 422 response
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Object> mediaTypeNotSupported(HttpMediaTypeNotSupportedException exc,
            HttpServletRequest request) {
        byte[] bytes = readRemainingBody(request);
        if (bytes.length == 0) {
            return validationResponse(List.of(missing(List.of("body"))));
        }
        return validationResponse(List.of(error("model_attributes_type", List.of("body"),
                "Input should be a valid dictionary or object to extract fields from",
                new String(bytes, StandardCharsets.UTF_8), null)));
    }

    /**
     * Unknown path: Starlette {@code redirect_slashes} or 404 {@code {"detail": "Not Found"}}.
     *
     * @param exc no-handler error
     * @param request current request
     * @return 307 redirect or 404 response
     */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<Object> notFound(Exception exc, HttpServletRequest request) {
        String path = request.getRequestURI();
        RouteTable table = routes == null ? null : routes.getIfAvailable();
        if (table != null && path != null && !"/".equals(path)) {
            String redirectPath = path.endsWith("/") ? stripTrailingSlashes(path) : path + "/";
            if (table.matchesAnyRoute(redirectPath)) {
                return ResponseEntity.status(TEMPORARY_REDIRECT)
                        .header(HttpHeaders.LOCATION, redirectUrl(request, redirectPath))
                        .build();
            }
        }
        HttpHeaders headers = exc instanceof ErrorResponse ? ((ErrorResponse) exc).getHeaders() : null;
        return detailResponse(HttpStatusCode.valueOf(NOT_FOUND), headers, HTTPException.phrase(NOT_FOUND));
    }

    /**
     * Wrong method: Starlette answers 405 with {@code Allow} naming the method of the first partially matching
     * route ({@link RouteTable#allowedMethods(String)}); a path that matches no route at all is an unknown path.
     * Without a route table (standalone setups) Spring's supported methods are used.
     *
     * @param exc method error
     * @param request current request
     * @return 405, 307 redirect or 404 response
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Object> methodNotAllowed(HttpRequestMethodNotSupportedException exc,
            HttpServletRequest request) {
        RouteTable table = routes == null ? null : routes.getIfAvailable();
        if (table == null || request.getRequestURI() == null) {
            return detailResponse(exc.getStatusCode(), exc.getHeaders(), HTTPException.phrase(METHOD_NOT_ALLOWED));
        }
        Set<String> allowed = table.allowedMethods(request.getRequestURI());
        if (allowed.isEmpty()) {
            return notFound(exc, request);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ALLOW, String.join(", ", allowed));
        return detailResponse(HttpStatusCode.valueOf(METHOD_NOT_ALLOWED), headers,
                HTTPException.phrase(METHOD_NOT_ALLOWED));
    }

    /**
     * Catch-all at the application boundary (mirrors Starlette's ServerErrorMiddleware, which turns every
     * unhandled exception into a plain 500): Spring MVC errors that carry a status keep it with the reason phrase.
     *
     * @param exc error
     * @param response current response (reset for a 500, dropping the CORS headers like Starlette)
     * @return response
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> unhandled(Exception exc, HttpServletResponse response) {
        if (exc instanceof ErrorResponse) {
            ErrorResponse er = (ErrorResponse) exc;
            return detailResponse(er.getStatusCode(), er.getHeaders(),
                    HTTPException.phrase(er.getStatusCode().value()));
        }
        LOG.error("Exception in ASGI application", exc);
        if (response != null && !response.isCommitted()) {
            response.reset();
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(TEXT_PLAIN_UTF8)
                .body("Internal Server Error");
    }

    // ------------------------------------------------------------------ responses

    private static ResponseEntity<Object> detailResponse(HttpStatusCode status, HttpHeaders headers, Object detail) {
        int code = status.value();
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (headers != null) {
            HttpHeaders copy = new HttpHeaders();
            copy.addAll(headers);
            List<String> allow = headers.get(HttpHeaders.ALLOW);
            if (allow != null) {
                // Starlette joins the allowed methods with ", ".
                List<String> methods = new ArrayList<>();
                for (String value : allow) {
                    for (String method : value.split(",")) {
                        if (!method.isBlank()) {
                            methods.add(method.strip());
                        }
                    }
                }
                copy.set(HttpHeaders.ALLOW, String.join(", ", methods));
            }
            builder.headers(copy);
        }
        if (code < 200 || code == 204 || code == 205 || code == 304) {
            return builder.build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", detail);
        return builder.contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity<Object> validationResponse(List<Map<String, Object>> errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", errors);
        return ResponseEntity.status(UNPROCESSABLE).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static String stripTrailingSlashes(String path) {
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    /** Starlette {@code URL(scope=redirect_scope)}: scheme, Host header (or server address), path and query. */
    private static String redirectUrl(HttpServletRequest request, String path) {
        StringBuilder url = new StringBuilder(request.getScheme()).append("://");
        String host = request.getHeader(HttpHeaders.HOST);
        if (host != null) {
            url.append(host);
        } else {
            url.append(request.getServerName());
            int port = request.getServerPort();
            boolean defaultPort = ("http".equals(request.getScheme()) && port == 80)
                    || ("https".equals(request.getScheme()) && port == 443);
            if (!defaultPort) {
                url.append(':').append(port);
            }
        }
        url.append(path);
        String query = request.getQueryString();
        if (query != null && !query.isEmpty()) {
            url.append('?').append(query);
        }
        return url.toString();
    }

    /** The whole request body: what Spring already consumed (cached by {@link RawBodyFilter}) plus the rest. */
    private static byte[] readRemainingBody(HttpServletRequest request) {
        ContentCachingRequestWrapper cache = WebUtils.getNativeRequest(request, ContentCachingRequestWrapper.class);
        byte[] rest;
        try (InputStream in = request.getInputStream()) {
            rest = in.readAllBytes();
        } catch (IOException exc) {
            LOG.debug("cannot read the request body: {}", exc.getMessage());
            rest = new byte[0];
        }
        // Reading through the caching wrapper appends the rest to its cache, which then holds the whole body.
        return cache == null ? rest : cache.getContentAsByteArray();
    }

    // ------------------------------------------------------------------ locations and names

    private static String location(MethodParameter parameter) {
        if (parameter == null) {
            return "query";
        }
        if (parameter.hasParameterAnnotation(RequestBody.class)) {
            return "body";
        }
        if (parameter.hasParameterAnnotation(PathVariable.class)) {
            return "path";
        }
        if (parameter.hasParameterAnnotation(RequestHeader.class)) {
            return "header";
        }
        if (parameter.hasParameterAnnotation(CookieValue.class)) {
            return "cookie";
        }
        return "query";
    }

    private static String parameterName(MethodParameter parameter) {
        RequestParam rp = parameter.getParameterAnnotation(RequestParam.class);
        if (rp != null && !rp.name().isEmpty()) {
            return rp.name();
        }
        if (rp != null && !rp.value().isEmpty()) {
            return rp.value();
        }
        PathVariable pv = parameter.getParameterAnnotation(PathVariable.class);
        if (pv != null && !pv.name().isEmpty()) {
            return pv.name();
        }
        if (pv != null && !pv.value().isEmpty()) {
            return pv.value();
        }
        String name = parameter.getParameterName();
        return name == null ? "" : name;
    }

    // ------------------------------------------------------------------ pydantic error list

    /** One error with its pydantic sort key (field declaration indexes along the location). */
    private record Ranked(List<Integer> key, Map<String, Object> error) {
    }

    private static List<Map<String, Object>> bindingErrors(BindingResult result, String location, Type rootType,
            HttpServletRequest request) {
        List<Ranked> errors = new ArrayList<>();
        for (FieldError fe : result.getFieldErrors()) {
            errors.add(fieldError(fe, location, result, rootType, request));
        }
        List<Map<String, Object>> out = pydanticOrder(errors);
        for (ObjectError oe : result.getGlobalErrors()) {
            out.add(error("value_error", List.of(location), "Value error, " + oe.getDefaultMessage(), null,
                    Map.of("error", Map.of())));
        }
        return out;
    }

    private static Ranked fieldError(FieldError fe, String location, BindingResult result, Type rootType,
            HttpServletRequest request) {
        List<Object> segments = pathSegments(fe.getField());
        List<Object> loc = new ArrayList<>();
        loc.add(location);
        loc.addAll(segments);
        Map<String, Object> out;
        if ("typeMismatch".equals(fe.getCode())) {
            Class<?> type = result == null ? null : result.getFieldType(fe.getField());
            out = typeError(type, fe.getRejectedValue(), loc);
        } else {
            Map<String, Object> attributes = Map.of();
            String code = fe.getCode() == null ? "" : fe.getCode();
            if (fe.contains(ConstraintViolation.class)) {
                ConstraintViolation<?> violation = fe.unwrap(ConstraintViolation.class);
                attributes = violation.getConstraintDescriptor().getAttributes();
                code = violation.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName();
            }
            out = constraintError(code, attributes, fe.getRejectedValue(), loc, fe.getDefaultMessage());
        }
        return new Ranked(sortKey(rootType, segments), withReceivedInput(out, request));
    }

    /**
     * pydantic reports errors in field declaration order and at most one error per location: a missing or
     * ill-typed value first, then too short, too long, pattern mismatch.
     */
    private static List<Map<String, Object>> pydanticOrder(List<Ranked> errors) {
        List<Ranked> sorted = new ArrayList<>(errors);
        sorted.sort(Comparator.comparing(Ranked::key, ExceptionHandlers::compareKeys)
                .thenComparingInt(r -> rank(String.valueOf(r.error().get("type")))));
        List<Map<String, Object>> out = new ArrayList<>();
        List<Object> seen = new ArrayList<>();
        for (Ranked r : sorted) {
            Object loc = r.error().get("loc");
            if (!seen.contains(loc)) {
                seen.add(loc);
                out.add(r.error());
            }
        }
        return out;
    }

    private static int compareKeys(List<Integer> a, List<Integer> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = Integer.compare(a.get(i), b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    private static int rank(String type) {
        if ("missing".equals(type) || type.endsWith("_type") || type.endsWith("_parsing")) {
            return 0;
        }
        switch (type) {
            case "string_too_short":
            case "too_short":
                return 1;
            case "string_too_long":
            case "too_long":
                return 2;
            case "string_pattern_mismatch":
                return 3;
            default:
                return RANK_OTHER;
        }
    }

    /** Declaration indexes of the record components (and list indexes) along a field path. */
    private static List<Integer> sortKey(Type rootType, List<Object> segments) {
        List<Integer> key = new ArrayList<>();
        Type current = rootType;
        for (Object segment : segments) {
            if (segment instanceof Integer) {
                key.add((Integer) segment);
                current = elementType(current);
                continue;
            }
            Class<?> raw = rawClass(current);
            int index = Integer.MAX_VALUE;
            Type next = Object.class;
            RecordComponent[] components = raw.isRecord() ? raw.getRecordComponents() : new RecordComponent[0];
            for (int i = 0; i < components.length; i++) {
                if (componentHasName(components[i], String.valueOf(segment))) {
                    index = i;
                    next = components[i].getGenericType();
                    break;
                }
            }
            key.add(index);
            current = next;
        }
        return key;
    }

    private static boolean componentHasName(RecordComponent component, String name) {
        JsonProperty property = component.getAnnotation(JsonProperty.class);
        if (property != null && name.equals(property.value())) {
            return true;
        }
        return name.equals(component.getName()) || name.equals(SNAKE.translate(component.getName()));
    }

    private static Type elementType(Type type) {
        if (type instanceof ParameterizedType) {
            Type[] args = ((ParameterizedType) type).getActualTypeArguments();
            if (args.length == 1) {
                return args[0];
            }
        }
        Class<?> raw = rawClass(type);
        return raw.isArray() ? raw.getComponentType() : Object.class;
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class) {
            return (Class<?>) type;
        }
        if (type instanceof ParameterizedType) {
            return rawClass(((ParameterizedType) type).getRawType());
        }
        return Object.class;
    }

    /**
     * Replaces {@code input} with the value as received: the JSON value at the location of a body error (the
     * enclosing object for {@code missing}) or the query string text of a query error.
     */
    private static Map<String, Object> withReceivedInput(Map<String, Object> error, HttpServletRequest request) {
        if (request == null) {
            return error;
        }
        List<?> loc = (List<?>) error.get("loc");
        if (loc == null || loc.isEmpty()) {
            return error;
        }
        boolean missing = "missing".equals(error.get("type"));
        Object received = ABSENT;
        if ("body".equals(loc.get(0))) {
            Object raw = rawJson(request);
            if (raw != ABSENT) {
                List<?> path = loc.subList(1, missing ? Math.max(1, loc.size() - 1) : loc.size());
                received = resolve(raw, path);
            }
        } else if ("query".equals(loc.get(0)) && loc.size() == 2 && !missing) {
            String value = request.getParameter(String.valueOf(loc.get(1)));
            received = value == null ? ABSENT : value;
        }
        if (received != ABSENT && !(missing && loc.size() == 1)) {
            error.put("input", received);
        }
        return error;
    }

    private static Object rawJson(HttpServletRequest request) {
        return parseJson(request.getAttribute(RAW_BODY_ATTRIBUTE));
    }

    private static Object parseJson(Object bytes) {
        if (!(bytes instanceof byte[]) || ((byte[]) bytes).length == 0) {
            return ABSENT;
        }
        try {
            return RAW_JSON.readValue((byte[]) bytes, Object.class);
        } catch (IOException exc) {
            LOG.debug("request body is not valid JSON: {}", exc.getMessage());
            return ABSENT;
        }
    }

    private static Object resolve(Object root, List<?> path) {
        Object current = root;
        for (Object segment : path) {
            if (segment instanceof Integer && current instanceof List) {
                List<?> list = (List<?>) current;
                int index = (Integer) segment;
                if (index < 0 || index >= list.size()) {
                    return ABSENT;
                }
                current = list.get(index);
            } else if (current instanceof Map && ((Map<?, ?>) current).containsKey(String.valueOf(segment))) {
                current = ((Map<?, ?>) current).get(String.valueOf(segment));
            } else {
                return ABSENT;
            }
        }
        return current;
    }

    private static List<Object> pathSegments(String path) {
        List<Object> out = new ArrayList<>();
        Matcher m = PATH_SEGMENT.matcher(path == null ? "" : path);
        while (m.find()) {
            if (m.group(1) != null) {
                out.add(SNAKE.translate(m.group(1)));
            } else if (m.group(2) != null) {
                out.add(Integer.valueOf(m.group(2)));
            } else {
                out.add(m.group(3));
            }
        }
        return out;
    }

    private static String lastSegment(String code) {
        int dot = code.lastIndexOf('.');
        return dot < 0 ? code : code.substring(dot + 1);
    }

    private static Map<String, Object> constraintError(String code, Map<String, Object> attrs, Object value,
            List<Object> loc, String message) {
        switch (code) {
            case "NotNull":
                return missing(loc);
            case "Size":
            case "Length":
                return sizeError(intAttr(attrs, "min", 0), intAttr(attrs, "max", Integer.MAX_VALUE), value, loc);
            case "NotEmpty":
            case "NotBlank":
                if (value == null) {
                    return missing(loc);
                }
                return sizeError(1, Integer.MAX_VALUE, value instanceof CharSequence ? "" : value, loc);
            case "Pattern":
                return error("string_pattern_mismatch", loc,
                        "String should match pattern '" + attrs.get("regexp") + "'", value,
                        Map.of("pattern", String.valueOf(attrs.get("regexp"))));
            case "Min":
                return bound("greater_than_equal", "greater than or equal to", "ge", attrs.get("value"), value, loc);
            case "Max":
                return bound("less_than_equal", "less than or equal to", "le", attrs.get("value"), value, loc);
            case "DecimalMin":
                return Boolean.FALSE.equals(attrs.get("inclusive"))
                        ? bound("greater_than", "greater than", "gt", number(attrs.get("value")), value, loc)
                        : bound("greater_than_equal", "greater than or equal to", "ge", number(attrs.get("value")),
                                value, loc);
            case "DecimalMax":
                return Boolean.FALSE.equals(attrs.get("inclusive"))
                        ? bound("less_than", "less than", "lt", number(attrs.get("value")), value, loc)
                        : bound("less_than_equal", "less than or equal to", "le", number(attrs.get("value")),
                                value, loc);
            case "Positive":
                return bound("greater_than", "greater than", "gt", 0, value, loc);
            case "PositiveOrZero":
                return bound("greater_than_equal", "greater than or equal to", "ge", 0, value, loc);
            default:
                // pydantic renders the ValueError object of a custom validator as an empty JSON object.
                return error("value_error", loc, "Value error, " + message, value, Map.of("error", Map.of()));
        }
    }

    private static Object number(Object text) {
        if (text == null) {
            return 0;
        }
        String s = text.toString();
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException exc) {
            return Double.valueOf(s);
        }
    }

    private static int intAttr(Map<String, Object> attrs, String key, int defaultValue) {
        Object v = attrs.get(key);
        return v instanceof Number ? ((Number) v).intValue() : defaultValue;
    }

    private static Map<String, Object> bound(String type, String words, String ctxKey, Object limit, Object value,
            List<Object> loc) {
        return error(type, loc, "Input should be " + words + " " + limit, value, Map.of(ctxKey, limit));
    }

    private static Map<String, Object> sizeError(int min, int max, Object value, List<Object> loc) {
        int length = length(value);
        boolean tooShort = length < min;
        int limit = tooShort ? min : max;
        String plural = limit == 1 ? "" : "s";
        Map<String, Object> ctx = new LinkedHashMap<>();
        if (value instanceof CharSequence) {
            ctx.put(tooShort ? "min_length" : "max_length", limit);
            String msg = "String should have " + (tooShort ? "at least " : "at most ") + limit + " character"
                    + plural;
            return error(tooShort ? "string_too_short" : "string_too_long", loc, msg, value, ctx);
        }
        String fieldType = value instanceof Map ? "Dictionary" : "List";
        ctx.put("field_type", fieldType);
        ctx.put(tooShort ? "min_length" : "max_length", limit);
        ctx.put("actual_length", length);
        String msg = fieldType + " should have " + (tooShort ? "at least " : "at most ") + limit + " item" + plural
                + " after validation, not " + length;
        return error(tooShort ? "too_short" : "too_long", loc, msg, value, ctx);
    }

    private static int length(Object value) {
        if (value instanceof CharSequence) {
            String s = value.toString();
            return s.codePointCount(0, s.length());
        }
        if (value instanceof Collection) {
            return ((Collection<?>) value).size();
        }
        if (value instanceof Map) {
            return ((Map<?, ?>) value).size();
        }
        if (value != null && value.getClass().isArray()) {
            return Array.getLength(value);
        }
        return 0;
    }

    private static Map<String, Object> missing(List<Object> loc) {
        return error("missing", loc, "Field required", null, null);
    }

    private static Map<String, Object> typeError(Class<?> type, Object value, List<Object> loc) {
        boolean fromString = value instanceof String;
        if (type == null) {
            return error("value_error", loc, "Value error, invalid value", value, Map.of("error", Map.of()));
        }
        if (type == String.class || CharSequence.class.isAssignableFrom(type)) {
            return error("string_type", loc, "Input should be a valid string", value, null);
        }
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class
                || type == short.class || type == Short.class || type == BigInteger.class) {
            if (fromString) {
                return error("int_parsing", loc,
                        "Input should be a valid integer, unable to parse string as an integer", value, null);
            }
            if (value instanceof Double || value instanceof Float) {
                return error("int_from_float", loc,
                        "Input should be a valid integer, got a number with a fractional part", value, null);
            }
            return error("int_type", loc, "Input should be a valid integer", value, null);
        }
        if (type == boolean.class || type == Boolean.class) {
            // pydantic: strings and integers other than 0/1 cannot be interpreted; other values are not booleans.
            boolean parsing = fromString || value instanceof Integer || value instanceof Long
                    || value instanceof BigInteger;
            return parsing
                    ? error("bool_parsing", loc, "Input should be a valid boolean, unable to interpret input", value,
                            null)
                    : error("bool_type", loc, "Input should be a valid boolean", value, null);
        }
        if (type == double.class || type == Double.class || type == float.class || type == Float.class) {
            return fromString
                    ? error("float_parsing", loc, "Input should be a valid number, unable to parse string as a number",
                            value, null)
                    : error("float_type", loc, "Input should be a valid number", value, null);
        }
        if (Collection.class.isAssignableFrom(type) || type.isArray()) {
            return error("list_type", loc, "Input should be a valid list", value, null);
        }
        if (Map.class.isAssignableFrom(type)) {
            return error("dict_type", loc, "Input should be a valid dictionary", value, null);
        }
        if (type.isEnum()) {
            return error("enum", loc, "Input should be a valid enumeration member", value, null);
        }
        return error("model_attributes_type", loc,
                "Input should be a valid dictionary or object to extract fields from", value, null);
    }

    private static Map<String, Object> bodyError(HttpMessageNotReadableException exc) {
        Throwable cause = exc.getCause();
        while (cause != null && !(cause instanceof JsonMappingException) && !(cause instanceof JsonParseException)) {
            cause = cause.getCause();
        }
        if (cause == null) {
            String message = String.valueOf(exc.getMessage());
            if (message.startsWith("Required request body is missing")) {
                return missing(List.of("body"));
            }
            return jsonInvalid(-1, message);
        }
        if (cause instanceof JsonParseException) {
            JsonParseException jpe = (JsonParseException) cause;
            long offset = jpe.getLocation() == null ? -1 : jpe.getLocation().getCharOffset();
            return jsonInvalid(offset, jpe.getOriginalMessage());
        }
        JsonMappingException jme = (JsonMappingException) cause;
        List<Object> loc = new ArrayList<>();
        loc.add("body");
        for (JsonMappingException.Reference ref : jme.getPath()) {
            if (ref.getFieldName() != null) {
                loc.add(ref.getFieldName());
            } else if (ref.getIndex() >= 0) {
                loc.add(ref.getIndex());
            }
        }
        if (jme instanceof ValueInstantiationException) {
            Throwable root = jme.getCause() == null ? jme : jme.getCause();
            return error("value_error", loc, "Value error, " + root.getMessage(), null, Map.of("error", Map.of()));
        }
        if (jme instanceof MismatchedInputException) {
            MismatchedInputException mie = (MismatchedInputException) jme;
            if (loc.size() == 1 && String.valueOf(mie.getOriginalMessage()).startsWith("No content to map")) {
                return missing(loc);
            }
            Object value = mie instanceof InvalidFormatException ? ((InvalidFormatException) mie).getValue() : null;
            return typeError(mie.getTargetType(), value, loc);
        }
        return error("value_error", loc, "Value error, " + jme.getOriginalMessage(), null,
                Map.of("error", Map.of()));
    }

    private static Map<String, Object> jsonInvalid(long offset, String message) {
        List<Object> loc = new ArrayList<>();
        loc.add("body");
        loc.add(offset < 0 ? 0 : offset);
        return error("json_invalid", loc, "JSON decode error", Map.of(), Map.of("error", String.valueOf(message)));
    }

    private static Map<String, Object> error(String type, List<Object> loc, String msg, Object input,
            Map<String, Object> ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("loc", loc);
        out.put("msg", msg);
        out.put("input", input);
        if (ctx != null) {
            out.put("ctx", ctx);
        }
        return out;
    }
}
