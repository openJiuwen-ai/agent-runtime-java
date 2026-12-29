/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.template.RuntimeValidation;
import com.openjiuwen.manager.server.core.template.TemplateInUseError;
import com.openjiuwen.manager.server.core.template.TemplateValidationError;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.manager.server.schemas.TemplateSchemaValidationError;

import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Port of manager_server/routers/template_routers.py.
 *
 * <p>Shared helpers of the template CRUD routers ({@link TemplateRouters} and {@link TemplateRoutersPart2}):
 * <ul>
 *   <li>{@link #httpFromValueError(IllegalArgumentException)} - Python {@code _http_from_value_error};</li>
 *   <li>{@link #httpError(int, Object)} - Python {@code fastapi.HTTPException(status_code, detail)}, where
 *       {@code detail} may be a string, a dict or a list. It builds the application-wide {@link HttpException},
 *       which the global error advice renders exactly like FastAPI: {@code {"detail": <detail>}} with the given
 *       status;</li>
 *   <li>{@link #bindQuery(MultiValueMap, Class)} - FastAPI {@code Annotated[Model, Query()]} binding of the
 *       snake_case query parameters into a template query model, with the pydantic 422 error items;</li>
 *   <li>{@link #checkTemplateId(String, String)} - the {@code TemplateIdPath} path constraint
 *       ({@code min_length=1, max_length=100}).</li>
 * </ul>
 *
 * <p>The Python per-request service factories ({@code _model_template_svc(handler)} and friends) have no Java
 * counterpart: the services are Spring beans bound to the shared {@code DbHandler} and are injected into the
 * controllers.
 *
 * @since 2026-12-18
 */
@Component
public class TemplateRouterSupport {
    /** Python {@code TemplateIdPath} {@code max_length}. */
    public static final int TEMPLATE_ID_MAX_LENGTH = 100;

    private final ObjectMapper objectMapper;

    /**
     * Creates the helper bean.
     *
     * @param objectMapper the application object mapper (used to run the query models' delegating creators)
     */
    public TemplateRouterSupport(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ responses

    /**
     * Builds {@code ResponseModel(code=200, message="success", data=data)}.
     *
     * @param data payload
     * @return the success envelope
     */
    public static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    /**
     * Builds the {@code {"deleted": True}} payload.
     *
     * @return the payload
     */
    public static Map<String, Object> deleted() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", true);
        return data;
    }

    /**
     * Builds the {@code {"deleted": True, "template_id": template_id}} payload.
     *
     * @param templateId template id
     * @return the payload
     */
    public static Map<String, Object> deleted(String templateId) {
        Map<String, Object> data = deleted();
        data.put("template_id", templateId);
        return data;
    }

    /**
     * Returns the value of a "maybe absent" service result, or throws HTTP 404 with {@code detail}.
     *
     * @param result the service result
     * @param notFoundDetail the 404 detail string
     * @param <T> value type
     * @return the present value
     */
    public static <T> T orNotFound(Optional<T> result, String notFoundDetail) {
        return result.orElseThrow(() -> httpError(404, notFoundDetail));
    }

    // ------------------------------------------------------------------ errors

    /**
     * Python {@code HTTPException(status_code=status, detail=detail)}.
     *
     * @param status HTTP status
     * @param detail string, map or list detail
     * @return the exception to throw
     */
    public static HttpException httpError(int status, Object detail) {
        return new HttpException(status, detail);
    }

    /**
     * Python {@code HTTPException(status_code=status, detail=detail) from cause}.
     *
     * @param status HTTP status
     * @param detail string, map or list detail
     * @param cause the original error
     * @return the exception to throw
     */
    public static HttpException httpError(int status, Object detail, Throwable cause) {
        HttpException error = new HttpException(status, detail);
        error.initCause(cause);
        return error;
    }

    /**
     * Python {@code str(exc)}: the message, or an empty string when there is none.
     *
     * @param exc the error
     * @return the message text
     */
    public static String str(Throwable exc) {
        return Objects.toString(exc.getMessage(), "");
    }

    /**
     * Python {@code {"code": exc.code, "message": str(exc), "count": exc.count}} of a
     * {@code TemplateInUseError}.
     *
     * @param exc the in-use error
     * @return the 400 detail map
     */
    public static Map<String, Object> templateInUseDetail(TemplateInUseError exc) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", exc.getCode());
        detail.put("message", str(exc));
        detail.put("count", exc.getCount());
        return detail;
    }

    /**
     * Python {@code _http_from_value_error}: {@code ValueError} becomes 400; localizable errors keep their
     * {@code code} so the frontend can map them.
     *
     * @param exc the value error
     * @return the HTTP 400 error to throw
     */
    public static HttpException httpFromValueError(IllegalArgumentException exc) {
        if (exc instanceof TemplateInUseError inUse) {
            return httpError(400, templateInUseDetail(inUse), exc);
        }
        IllegalArgumentException classified = RuntimeValidation.maybeClassifyValueError(exc);
        if (classified instanceof TemplateValidationError validation) {
            return httpError(400, RuntimeValidation.validationHttpDetail(validation), exc);
        }
        return httpError(400, str(exc), exc);
    }

    // ------------------------------------------------------------------ request validation

    /**
     * Validates a {@code TemplateIdPath} path parameter ({@code min_length=1, max_length=100}); a violation
     * is rejected with FastAPI's 422 body.
     *
     * @param name path parameter name, e.g. {@code template_id} or {@code policy_id}
     * @param value path value
     * @return the value
     */
    public static String checkTemplateId(String name, String value) {
        if (value == null || value.isEmpty()) {
            Map<String, Object> error = validationItem("string_too_short", List.of("path", name),
                    "String should have at least 1 character", Objects.toString(value, ""));
            error.put("ctx", Map.of("min_length", 1));
            throw httpError(422, List.of(error));
        }
        if (value.length() > TEMPLATE_ID_MAX_LENGTH) {
            Map<String, Object> error = validationItem("string_too_long", List.of("path", name),
                    "String should have at most " + TEMPLATE_ID_MAX_LENGTH + " characters", value);
            error.put("ctx", Map.of("max_length", TEMPLATE_ID_MAX_LENGTH));
            throw httpError(422, List.of(error));
        }
        return value;
    }

    /**
     * FastAPI {@code Annotated[QueryModel, Query()]}: binds the query string to a template query model. The raw
     * string values are handed to the model's pydantic-compatible validator ({@code modelValidate}, reached
     * through its delegating Jackson creator), so defaults ({@code page=1}, {@code page_size=20}), lax
     * string-to-int/bool coercion and constraints are exactly the Python ones. For a repeated parameter the
     * last value wins (Starlette {@code QueryParams.get}); unknown parameters are ignored (the query models do
     * not forbid extras). A validation failure is rejected with HTTP 422 and the pydantic error items, their
     * {@code loc} prefixed with {@code "query"}.
     *
     * @param params raw query parameters
     * @param type query model type
     * @param <T> query type
     * @return the bound query
     */
    public <T> T bindQuery(MultiValueMap<String, String> params, Class<T> type) {
        Map<String, Object> raw = new LinkedHashMap<>();
        if (params != null) {
            for (Map.Entry<String, List<String>> entry : params.entrySet()) {
                List<String> values = entry.getValue();
                if (values != null && !values.isEmpty()) {
                    raw.put(entry.getKey(), values.get(values.size() - 1));
                }
            }
        }
        try {
            return objectMapper.convertValue(raw, type);
        } catch (IllegalArgumentException exc) {
            Optional<TemplateSchemaValidationError> validation = findValidationError(exc);
            if (validation.isPresent()) {
                throw httpError(422, validation.get().errors("query"), exc);
            }
            throw httpError(422, List.of(validationItem("value_error", List.of("query"),
                    "Value error, " + rootMessage(exc), null)), exc);
        }
    }

    private static Optional<TemplateSchemaValidationError> findValidationError(Throwable exc) {
        Throwable current = exc;
        int depth = 0;
        while (current != null && depth < 16) {
            if (current instanceof TemplateSchemaValidationError validation) {
                return Optional.of(validation);
            }
            current = current.getCause() == current ? null : current.getCause();
            depth++;
        }
        return Optional.empty();
    }

    private static Map<String, Object> validationItem(String type, List<Object> loc, String msg, Object input) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("loc", loc);
        item.put("msg", msg);
        item.put("input", input);
        return item;
    }

    private static String rootMessage(Throwable exc) {
        Throwable current = exc;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return Objects.toString(current.getMessage(), "");
    }
}
