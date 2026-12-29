/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.openjiuwen.runtime.service.Envelope;
import com.openjiuwen.runtime.service.FrameworkError;
import com.openjiuwen.runtime.service.Metadata;
import com.openjiuwen.runtime.service.ResponseEnvelope;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Port of openjiuwen_runtime/service/server/rest_adapter.py and routing/router.py error rendering, as used by
 * agent_runtime.
 *
 * <p>Renders exceptions that escape an agent-runtime controller exactly like the Python service framework:
 * <ul>
 * <li>{@link FrameworkError} (including every {@link AgentRuntimeError}): {@code ResponseEnvelope(ok=false,
 * error_code, error_message)} with the status of {@code http_status_for(code)} (business codes are registered by
 * {@link Errors#registerCodes()}); like the Python router's {@code _error_response} the envelope never carries
 * {@code retry_after} (only the SM handlers, which catch business errors themselves, add it);</li>
 * <li>any other exception: {@code internal} envelope (500) with {@code error_message=str(exc)} (router
 * {@code FrameworkError(str(exc))});</li>
 * <li>request body/parameter validation failures: FastAPI's {@code 422 {"detail": [...]}}, with the warning log
 * line of {@code _on_request_validation_error};</li>
 * <li>unknown route / wrong method / {@link ResponseStatusException}: Starlette's {@code {"detail": ...}}
 * body.</li>
 * </ul>
 *
 * <p>The envelope echoes the request {@code type} and {@code metadata} when the controller bound the parsed
 * request envelope with {@link #bindEnvelope(HttpServletRequest, Envelope)}; otherwise the fallback body of
 * {@code _error_json} is used ({@code type=""}, {@code metadata={"request_id": ""}}).
 *
 * @since 2026-12-18
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class AgentRuntimeErrorAdvice {
    /** Request attribute holding the parsed request {@link Envelope}. */
    public static final String ENVELOPE_ATTRIBUTE = AgentRuntimeErrorAdvice.class.getName() + ".envelope";

    private static final Logger LOG = LoggerFactory.getLogger(AgentRuntimeErrorAdvice.class);

    private static final int UNPROCESSABLE_ENTITY = 422;

    private static final int MAX_LOGGED_ERRORS = 3;

    /**
     * Binds the parsed request envelope so error responses echo its type and metadata.
     *
     * @param request current request
     * @param env parsed envelope
     */
    public static void bindEnvelope(HttpServletRequest request, Envelope<?> env) {
        request.setAttribute(ENVELOPE_ATTRIBUTE, env);
    }

    /**
     * Framework and business errors.
     *
     * @param exc exception
     * @param request current request
     * @return the error envelope
     */
    @ExceptionHandler(FrameworkError.class)
    public ResponseEntity<Map<String, Object>> handleFrameworkError(FrameworkError exc, HttpServletRequest request) {
        Envelope<?> env = boundEnvelope(request);
        String code = exc.code();
        // Server-side trace: validation/not_found/deadline errors used to return only an envelope with no log
        LOG.warn("dispatch framework error: type={} request_id={} code={} detail={}",
            env == null ? "" : env.type(), requestId(env), code, exc.message());
        // MessageRouter._error_response / rest_adapter._error_json: no retry_after on this path
        return errorBody(env, code, exc.message(), null);
    }

    /**
     * Request body / parameter validation failures (FastAPI 422).
     *
     * @param exc exception
     * @param request current request
     * @return the 422 body
     */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class,
        HandlerMethodValidationException.class, ServletRequestBindingException.class,
        MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String, Object>> handleValidation(Exception exc, HttpServletRequest request) {
        List<Map<String, Object>> errors = validationErrors(exc);
        StringBuilder summary = new StringBuilder();
        for (int i = 0; i < Math.min(errors.size(), MAX_LOGGED_ERRORS); i++) {
            if (i > 0) {
                summary.append("; ");
            }
            Map<String, Object> error = errors.get(i);
            List<?> loc = (List<?>) error.get("loc");
            List<String> parts = new ArrayList<>();
            for (Object part : loc) {
                parts.add(String.valueOf(part));
            }
            summary.append(String.join(".", parts)).append(": ").append(error.getOrDefault("msg", "?"));
        }
        if (summary.length() == 0) {
            summary.append("no details");
        }
        if (errors.size() > MAX_LOGGED_ERRORS) {
            summary.append(" (+").append(errors.size() - MAX_LOGGED_ERRORS).append(" more)");
        }
        Envelope<?> env = boundEnvelope(request);
        String requestId = requestId(env);
        LOG.warn("request validation failed: path={} request_id={} detail={}",
            request.getRequestURI(), requestId.isEmpty() ? "-" : requestId, summary);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", errors);
        return ResponseEntity.status(UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * Unknown route (Starlette 404).
     *
     * @param exc exception
     * @return {@code {"detail": "Not Found"}}
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception exc) {
        return detail(HttpStatus.NOT_FOUND.value(), "Not Found");
    }

    /**
     * Wrong method (Starlette 405).
     *
     * @param exc exception
     * @return {@code {"detail": "Method Not Allowed"}}
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException exc) {
        return detail(HttpStatus.METHOD_NOT_ALLOWED.value(), "Method Not Allowed");
    }

    /**
     * Unsupported content type (FastAPI rejects a non-JSON body with 422).
     *
     * @param exc exception
     * @param request current request
     * @return the 422 body
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMediaType(HttpMediaTypeNotSupportedException exc,
        HttpServletRequest request) {
        return handleValidation(exc, request);
    }

    /**
     * {@code HTTPException(status, detail)} equivalent.
     *
     * @param exc exception
     * @return {@code {"detail": reason}}
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException exc) {
        String reason = exc.getReason();
        if (reason == null) {
            HttpStatus status = HttpStatus.resolve(exc.getStatusCode().value());
            reason = status == null ? "" : status.getReasonPhrase();
        }
        return detail(exc.getStatusCode().value(), reason);
    }

    /**
     * Any other exception (router {@code except Exception}: top-level boundary, logged with stack trace and
     * normalized into an {@code internal} envelope so no bare 500 page is returned).
     *
     * @param exc exception
     * @param request current request
     * @return the internal error envelope
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception exc, HttpServletRequest request) {
        Envelope<?> env = boundEnvelope(request);
        LOG.error("dispatch failed: type={} request_id={}", env == null ? "" : env.type(), requestId(env), exc);
        String message = exc.getMessage() == null ? "" : exc.getMessage();
        return errorBody(env, com.openjiuwen.runtime.service.ErrorCode.INTERNAL, message, null);
    }

    private static ResponseEntity<Map<String, Object>> errorBody(Envelope<?> env, String code, String message,
        Integer retryAfter) {
        int status = com.openjiuwen.runtime.service.Errors.httpStatusFor(code);
        Map<String, Object> body;
        if (env != null) {
            Metadata metadata = env.metadata() == null ? new Metadata("") : env.metadata();
            body = ResponseEnvelope.error(env.type(), metadata, code, message, retryAfter).toDict();
        } else {
            // rest_adapter._error_json
            body = new LinkedHashMap<>();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("request_id", "");
            body.put("type", "");
            body.put("metadata", metadata);
            body.put("rawdata", new LinkedHashMap<String, Object>());
            body.put("ok", false);
            body.put("error_code", code);
            body.put("error_message", message);
            body.put("version", Envelope.DEFAULT_VERSION);
            if (retryAfter != null) {
                body.put("retry_after", retryAfter);
            }
        }
        return ResponseEntity.status(status).body(body);
    }

    private static ResponseEntity<Map<String, Object>> detail(int status, Object detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", detail);
        return ResponseEntity.status(status).body(body);
    }

    private static Envelope<?> boundEnvelope(HttpServletRequest request) {
        Object env = request.getAttribute(ENVELOPE_ATTRIBUTE);
        return env instanceof Envelope ? (Envelope<?>) env : null;
    }

    private static String requestId(Envelope<?> env) {
        if (env == null || env.metadata() == null || env.metadata().requestId() == null) {
            return "";
        }
        return env.metadata().requestId();
    }

    private static List<Map<String, Object>> validationErrors(Exception exc) {
        List<Map<String, Object>> errors = new ArrayList<>();
        if (exc instanceof MethodArgumentNotValidException) {
            for (ObjectError error : ((MethodArgumentNotValidException) exc).getBindingResult().getAllErrors()) {
                List<Object> loc = new ArrayList<>();
                loc.add("body");
                Object input = null;
                if (error instanceof FieldError) {
                    FieldError field = (FieldError) error;
                    for (String part : field.getField().split("\\.")) {
                        loc.add(part);
                    }
                    input = field.getRejectedValue();
                }
                errors.add(error("value_error", loc, error.getDefaultMessage(), input));
            }
        } else if (exc instanceof HttpMessageNotReadableException) {
            String message = exc.getMessage() == null ? "" : exc.getMessage();
            if (message.startsWith("Required request body is missing")) {
                errors.add(error("missing", List.of("body"), "Field required", null));
            } else {
                Map<String, Object> item = error("json_invalid", List.of("body", 0), "JSON decode error",
                    new LinkedHashMap<String, Object>());
                Map<String, Object> ctx = new LinkedHashMap<>();
                ctx.put("error", message);
                item.put("ctx", ctx);
                errors.add(item);
            }
        } else if (exc instanceof MethodArgumentTypeMismatchException) {
            MethodArgumentTypeMismatchException mismatch = (MethodArgumentTypeMismatchException) exc;
            errors.add(error("type_error", List.of("query", mismatch.getName()),
                String.valueOf(mismatch.getMessage()), mismatch.getValue()));
        } else {
            errors.add(error("value_error", List.of("request"), String.valueOf(exc.getMessage()), null));
        }
        return errors;
    }

    private static Map<String, Object> error(String type, List<Object> loc, String msg, Object input) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("loc", loc);
        item.put("msg", msg == null ? "" : msg);
        item.put("input", input);
        return item;
    }
}
