/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.multipart.MultipartFile;

/**
 * Wraps Spring's {@code RequestParamMethodArgumentResolver} so single-valued query parameters bind like FastAPI
 * (Starlette {@code QueryParams}) instead of Spring's rules.
 *
 * <ul>
 * <li>An empty value ({@code ?page=}) is a value, not "absent": Spring replaces it by the
 * {@code defaultValue}; FastAPI validates {@code ""} (422 {@code int_parsing} / {@code bool_parsing} for
 * non-string types, the empty string itself for {@code str}).</li>
 * <li>A repeated parameter ({@code ?scope=a&scope=b}) yields the last value; Spring would join the values
 * ({@code "a,b"}) or take the first one.</li>
 * </ul>
 * Collection, array, map and multipart parameters are passed through unchanged.
 *
 * @since 2026-12-18
 */
public final class PydanticRequestParamResolver implements HandlerMethodArgumentResolver {
    private final HandlerMethodArgumentResolver delegate;

    /**
     * Creates the decorator.
     *
     * @param delegate Spring's {@code RequestParamMethodArgumentResolver}
     */
    public PydanticRequestParamResolver(HandlerMethodArgumentResolver delegate) {
        this.delegate = delegate;
    }

    /**
     * Returns the decorated resolver.
     *
     * @return delegate
     */
    public HandlerMethodArgumentResolver delegate() {
        return delegate;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return delegate.supportsParameter(parameter);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
        NativeWebRequest webRequest, WebDataBinderFactory binderFactory) throws Exception {
        Class<?> type = parameter.nestedIfOptional().getNestedParameterType();
        HttpServletRequest servlet = webRequest.getNativeRequest(HttpServletRequest.class);
        Optional<String> name = parameterName(parameter);
        if (!isScalar(type) || servlet == null || name.isEmpty()) {
            return delegate.resolveArgument(parameter, mavContainer, webRequest, binderFactory);
        }
        String[] values = servlet.getParameterValues(name.get());
        if (values == null || values.length == 0) {
            return delegate.resolveArgument(parameter, mavContainer, webRequest, binderFactory);
        }
        String last = values[values.length - 1];
        RequestParam param = parameter.getParameterAnnotation(RequestParam.class);
        boolean hasDefault = param != null && !ValueConstants.DEFAULT_NONE.equals(param.defaultValue());
        if (last.isEmpty() && hasDefault) {
            if (type == String.class || type == CharSequence.class || type == Object.class) {
                return parameter.isOptional() ? Optional.of(last) : last;
            }
            throw new MethodArgumentTypeMismatchException(last, type, name.get(), parameter,
                new IllegalArgumentException("empty value"));
        }
        NativeWebRequest effective = webRequest;
        if (values.length > 1) {
            effective = new ServletWebRequest(new LastValueRequest(servlet, name.get(), last),
                webRequest.getNativeResponse(HttpServletResponse.class));
        }
        return delegate.resolveArgument(parameter, mavContainer, effective, binderFactory);
    }

    private static boolean isScalar(Class<?> type) {
        return !type.isArray() && !Collection.class.isAssignableFrom(type) && !Map.class.isAssignableFrom(type)
            && !MultipartFile.class.isAssignableFrom(type) && !type.getName().startsWith("jakarta.servlet.http.Part");
    }

    private static Optional<String> parameterName(MethodParameter parameter) {
        RequestParam param = parameter.getParameterAnnotation(RequestParam.class);
        String name = param == null ? "" : param.name();
        if (name.isEmpty()) {
            String javaName = parameter.getParameterName();
            name = javaName == null ? "" : javaName;
        }
        return name.isEmpty() ? Optional.empty() : Optional.of(name);
    }

    /** Request view in which one parameter has only its last value. */
    private static final class LastValueRequest extends HttpServletRequestWrapper {
        private final String name;

        private final String value;

        LastValueRequest(HttpServletRequest request, String name, String value) {
            super(request);
            this.name = name;
            this.value = value;
        }

        @Override
        public String getParameter(String parameterName) {
            return name.equals(parameterName) ? value : super.getParameter(parameterName);
        }

        @Override
        public String[] getParameterValues(String parameterName) {
            return name.equals(parameterName) ? new String[] {value} : super.getParameterValues(parameterName);
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            Map<String, String[]> map = new LinkedHashMap<>(super.getParameterMap());
            map.put(name, new String[] {value});
            return map;
        }
    }
}
