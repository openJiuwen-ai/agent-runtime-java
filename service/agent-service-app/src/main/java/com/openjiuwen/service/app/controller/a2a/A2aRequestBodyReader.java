/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;

/** Decodes a single authorized JSON-RPC request using the application's String converter. */
final class A2aRequestBodyReader {
    private final StringHttpMessageConverter converter;

    A2aRequestBodyReader(StringHttpMessageConverter converter) {
        this.converter = converter;
    }

    String read(HttpServletRequest request, long limit) throws LimitedBodyInputStream.BodyLimitExceededException {
        ServletServerHttpRequest message = new ServletServerHttpRequest(request);
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.putAll(message.getHeaders());
            MediaType type = headers.getContentType();
            if (!converter.canRead(String.class, type)) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
            }
            // Make the converter read through EOF, including the overflow probe at the exact limit.
            headers.remove(HttpHeaders.CONTENT_LENGTH);
            InputStream source = request.getInputStream();
            InputStream body = limit < 0 ? source : new LimitedBodyInputStream(source, limit);
            return converter.read(String.class, new HttpInputMessage() {
                @Override
                public InputStream getBody() {
                    return body;
                }

                @Override
                public HttpHeaders getHeaders() {
                    return headers;
                }
            });
        } catch (LimitedBodyInputStream.BodyLimitExceededException e) {
            throw e;
        } catch (InvalidMediaTypeException e) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Invalid Content-Type", e);
        } catch (IOException e) {
            throw new HttpMessageNotReadableException("I/O error while reading JSON-RPC request", e, message);
        }
    }
}
