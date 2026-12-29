/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import com.openjiuwen.manager.server.infrastructure.web.PydanticScalarConverters;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestCookieException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Port of manager_server/infrastructure/errors/app_error.py (module functions).
 *
 * <p>Request language resolution and the global exception handlers ({@code register_error_handlers} /
 * {@code app_error_handler}) plus the FastAPI/Starlette default handlers the Python service relies on:
 * <ul>
 * <li>{@link AppError}: status {@code exc.status_code}, body {@code {"detail": exc.to_detail(locale)}};</li>
 * <li>{@link HttpException} and Spring {@link ResponseStatusException}: {@code {"detail": detail}} with the
 * exception headers (FastAPI {@code HTTPException});</li>
 * <li>request validation errors (body/query/path/header): 422 {@code {"detail": [{"type", "loc", "msg",
 * "input", "ctx"?}, ...]}} (FastAPI {@code RequestValidationError}) with pydantic v2 error types and messages, see
 * {@link PydanticErrors} and {@link RequestValidationErrors}; the raw JSON body is buffered by this advice
 * ({@link RequestBodyAdvice}) so the items carry pydantic's {@code input};</li>
 * <li>no route: 404 {@code {"detail": "Not Found"}}; wrong method: 405 {@code {"detail": "Method Not
 * Allowed"}};</li>
 * <li>anything else: 500 {@code text/plain} {@code Internal Server Error} (Starlette
 * {@code ServerErrorMiddleware}), installed as the last {@link HandlerExceptionResolver} so other units'
 * {@code @RestControllerAdvice} classes still get their own exception types first.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class AppErrorModule implements WebMvcConfigurer, RequestBodyAdvice {
    /** Default language. */
    public static final String DEFAULT_LOCALE = "en";

    /** Supported languages. */
    public static final List<String> SUPPORTED = List.of("zh", "en");

    private static final Logger LOG = LoggerFactory.getLogger(AppErrorModule.class);

    private static final int UNPROCESSABLE = 422;

    // ------------------------------------------------------------------ locale

    /**
     * Normalizes a language tag. {@code Accept-Language} may be {@code "zh-CN,zh;q=0.9,en;q=0.8"}: only the
     * primary tag counts.
     *
     * @param value raw header / explicit value
     * @return {@code zh} or {@code en}; empty when not recognised
     */
    public static Optional<String> normalizeLocale(String value) {
        if (value == null || value.isEmpty()) {
            return Optional.empty();
        }
        String token = value.strip().toLowerCase(Locale.ROOT).replace("_", "-");
        if (token.isEmpty()) {
            return Optional.empty();
        }
        String primary = token.split(",", 2)[0].split(";", 2)[0].strip();
        if (primary.startsWith("zh")) {
            return Optional.of("zh");
        }
        if (primary.startsWith("en")) {
            return Optional.of("en");
        }
        return Optional.empty();
    }

    /**
     * Resolves the final language: explicit value, then {@code X-Language}, then {@code Accept-Language}; falls
     * back to English.
     *
     * @param request current request; may be {@code null}
     * @param explicit explicit language; may be {@code null}
     * @return {@code zh} or {@code en}
     */
    public static String resolveLocale(HttpServletRequest request, String explicit) {
        if (explicit != null && !explicit.isEmpty()) {
            Optional<String> normalized = normalizeLocale(explicit);
            if (normalized.isPresent()) {
                return normalized.get();
            }
        }
        if (request != null) {
            for (String header : List.of("x-language", "accept-language")) {
                Optional<String> normalized = normalizeLocale(request.getHeader(header));
                if (normalized.isPresent()) {
                    return normalized.get();
                }
            }
        }
        return DEFAULT_LOCALE;
    }

    /**
     * Resolves the language of a request (no explicit value).
     *
     * @param request current request; may be {@code null}
     * @return {@code zh} or {@code en}
     */
    public static String resolveLocale(HttpServletRequest request) {
        return resolveLocale(request, null);
    }

    // ------------------------------------------------------------------ business / HTTP errors

    /**
     * Python {@code app_error_handler}.
     *
     * @param exc business error
     * @param request current request
     * @return {@code {"detail": {...}}} with the error status
     */
    @ExceptionHandler(AppError.class)
    public ResponseEntity<Object> appErrorHandler(AppError exc, HttpServletRequest request) {
        String locale = resolveLocale(request);
        return ResponseEntity.status(exc.statusCode())
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("detail", exc.toDetail(locale)));
    }

    /**
     * FastAPI {@code http_exception_handler} for {@link HttpException}.
     *
     * @param exc HTTP exception
     * @return {@code {"detail": detail}} with status and headers
     */
    @ExceptionHandler(HttpException.class)
    public ResponseEntity<Object> httpExceptionHandler(HttpException exc) {
        HttpHeaders headers = new HttpHeaders();
        exc.headers().forEach(headers::add);
        return detailResponse(exc.statusCode(), exc.detail(), headers);
    }

    /**
     * FastAPI {@code http_exception_handler} for Spring {@link ResponseStatusException} (same rendering as
     * {@link HttpException}; the reason is the detail).
     *
     * @param exc status exception
     * @return {@code {"detail": reason}} with status and headers
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Object> responseStatusHandler(ResponseStatusException exc) {
        int status = exc.getStatusCode().value();
        Object detail = exc.getReason() != null ? exc.getReason() : HttpException.reasonPhrase(status);
        HttpHeaders headers = new HttpHeaders();
        headers.addAll(exc.getHeaders());
        return detailResponse(status, detail, headers);
    }

    /**
     * Starlette 404 for an unknown path.
     *
     * @param exc no-resource exception
     * @return 404 {@code {"detail": "Not Found"}}
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Object> notFoundHandler(Exception exc) {
        return detailResponse(HttpStatus.NOT_FOUND.value(), "Not Found", new HttpHeaders());
    }

    /**
     * Starlette 405 for a known path with another method.
     *
     * @param exc method exception
     * @return 405 {@code {"detail": "Method Not Allowed"}} with {@code Allow}
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Object> methodNotAllowedHandler(HttpRequestMethodNotSupportedException exc) {
        HttpHeaders headers = new HttpHeaders();
        if (exc.getSupportedHttpMethods() != null && !exc.getSupportedHttpMethods().isEmpty()) {
            headers.setAllow(exc.getSupportedHttpMethods());
        }
        return detailResponse(HttpStatus.METHOD_NOT_ALLOWED.value(), "Method Not Allowed", headers);
    }

    // ------------------------------------------------------------------ validation (422)

    /**
     * Path / query / header / query-model values are converted with pydantic's lax rules (booleans {@code t/f/y/n},
     * strict integers, no empty-to-null), so conversion failures become the matching 422 items.
     *
     * @param binder data binder of the current handler argument
     */
    @InitBinder
    public void pydanticScalarEditors(WebDataBinder binder) {
        PydanticScalarConverters.registerEditors(binder);
    }

    /**
     * {@code @Valid @RequestBody} and {@code @Valid} query-model failures (and plain binding failures).
     *
     * @param exc binding exception
     * @param request current request
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<Object> bodyValidationHandler(BindException exc, HttpServletRequest request) {
        MethodParameter parameter = exc instanceof MethodArgumentNotValidException notValid
            ? notValid.getParameter() : null;
        return validationResponse(RequestValidationErrors.fromBinding(exc.getBindingResult().getAllErrors(),
            parameter, exc.getBindingResult().getTarget(), request));
    }

    /**
     * Spring MVC's built-in method validation (constraints on handler parameters, plus {@code @Valid} bodies of
     * such handlers).
     *
     * @param exc method validation exception
     * @param request current request
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Object> methodValidationHandler(HandlerMethodValidationException exc,
        HttpServletRequest request) {
        return validationResponse(RequestValidationErrors.fromMethodValidation(exc, request));
    }

    /**
     * Bean Validation constraint violations raised outside data binding (an AOP method-validation proxy).
     *
     * @param exc constraint violations
     * @param request current request
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> constraintViolationHandler(ConstraintViolationException exc,
        HttpServletRequest request) {
        return validationResponse(RequestValidationErrors.fromViolations(exc.getConstraintViolations(), request));
    }

    /**
     * Unreadable body: missing body, invalid JSON, wrong JSON types, or a validator in a record constructor.
     *
     * @param exc conversion exception
     * @param request current request
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Object> unreadableBodyHandler(HttpMessageNotReadableException exc,
        HttpServletRequest request) {
        Throwable cause = exc.getCause();
        if (cause == null) {
            return validationResponse(List.of(PydanticErrors.missing(List.of("body"), null)));
        }
        Optional<JsonFailure> failure = JsonFailure.of(cause);
        if (failure.isPresent()) {
            return validationResponse(RequestValidationErrors.fromJsonFailure(failure.get(), request));
        }
        return validationResponse(List.of(RequestValidationErrors.jsonInvalid(0, "Expecting value")));
    }

    /**
     * Unsupported body content type: FastAPI cannot read a model from it.
     *
     * @param exc media type exception
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Object> mediaTypeHandler(HttpMediaTypeNotSupportedException exc) {
        return validationResponse(List.of(PydanticErrors.item("model_attributes_type", List.of("body"),
            "Input should be a valid dictionary or object to extract fields from", null, null)));
    }

    /**
     * Missing query parameter.
     *
     * @param exc missing parameter
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Object> missingQueryHandler(MissingServletRequestParameterException exc) {
        return validationResponse(List.of(PydanticErrors.missing(List.of("query", exc.getParameterName()), null)));
    }

    /**
     * Missing header.
     *
     * @param exc missing header
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Object> missingHeaderHandler(MissingRequestHeaderException exc) {
        return validationResponse(List.of(PydanticErrors.missing(
            List.of("header", exc.getHeaderName().toLowerCase(Locale.ROOT)), null)));
    }

    /**
     * Missing cookie.
     *
     * @param exc missing cookie
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(MissingRequestCookieException.class)
    public ResponseEntity<Object> missingCookieHandler(MissingRequestCookieException exc) {
        return validationResponse(List.of(PydanticErrors.missing(List.of("cookie", exc.getCookieName()), null)));
    }

    /**
     * Missing multipart part (FastAPI {@code File(...)} / {@code Form(...)}).
     *
     * @param exc missing part
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<Object> missingPartHandler(MissingServletRequestPartException exc) {
        return validationResponse(List.of(PydanticErrors.missing(List.of("body", exc.getRequestPartName()), null)));
    }

    /**
     * Path/query/header value that cannot be converted to the parameter type.
     *
     * @param exc type mismatch
     * @return 422 FastAPI validation body
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Object> typeMismatchHandler(MethodArgumentTypeMismatchException exc) {
        return validationResponse(List.of(RequestValidationErrors.fromTypeMismatch(exc.getParameter(), exc.getName(),
            exc.getRequiredType(), exc.getValue())));
    }

    // ------------------------------------------------------------------ raw body capture

    /**
     * Applies to every {@code @RequestBody}: the raw bytes are kept for the validation error {@code input}.
     *
     * @param methodParameter body parameter
     * @param targetType target type
     * @param converterType converter
     * @return always {@code true}
     */
    @Override
    public boolean supports(MethodParameter methodParameter, Type targetType,
        Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    /**
     * Reads the body once, stores it as a request attribute and hands the converter a replayable copy.
     *
     * @param inputMessage body message
     * @param parameter body parameter
     * @param targetType target type
     * @param converterType converter
     * @return a message over the buffered bytes
     * @throws IOException when the body cannot be read
     */
    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage, MethodParameter parameter, Type targetType,
        Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        byte[] bytes = inputMessage.getBody().readAllBytes();
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes != null) {
            attributes.setAttribute(RawBody.ATTRIBUTE, bytes, RequestAttributes.SCOPE_REQUEST);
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
     * Returns the converted body unchanged.
     *
     * @param body converted body
     * @param inputMessage body message
     * @param parameter body parameter
     * @param targetType target type
     * @param converterType converter
     * @return {@code body}
     */
    @Override
    public Object afterBodyRead(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
        Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        return body;
    }

    /**
     * Returns the empty-body value unchanged.
     *
     * @param body empty-body value
     * @param inputMessage body message
     * @param parameter body parameter
     * @param targetType target type
     * @param converterType converter
     * @return {@code body}
     */
    @Override
    public Object handleEmptyBody(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
        Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        return body;
    }

    // ------------------------------------------------------------------ 500 fallback

    /**
     * Installs the Starlette-style 500 fallback after Spring's own resolvers.
     *
     * @param resolvers configured resolvers
     */
    @Override
    public void extendHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
        resolvers.add(new InternalServerErrorResolver());
    }

    /**
     * Last-resort resolver: logs the exception and answers 500 {@code text/plain} {@code Internal Server Error}.
     */
    static final class InternalServerErrorResolver implements HandlerExceptionResolver, Ordered {
        @Override
        public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
            Object handler, Exception ex) {
            if (response.isCommitted()) {
                LOG.error("Exception in ASGI application (response already committed)", ex);
                return new ModelAndView();
            }
            LOG.error("Exception in ASGI application: {} {}", request.getMethod(), request.getRequestURI(), ex);
            try {
                response.reset();
                response.setStatus(HttpStatus.INTERNAL_SERVER_ERROR.value());
                response.setContentType("text/plain; charset=utf-8");
                response.getOutputStream().write("Internal Server Error".getBytes(StandardCharsets.UTF_8));
                response.flushBuffer();
            } catch (IOException io) {
                LOG.warn("Cannot write the 500 response", io);
            }
            return new ModelAndView();
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static ResponseEntity<Object> detailResponse(int status, Object detail, HttpHeaders headers) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", detail);
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity<Object> validationResponse(List<Map<String, Object>> errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", errors);
        return ResponseEntity.status(UNPROCESSABLE).contentType(MediaType.APPLICATION_JSON)
            .body(body);
    }
}
