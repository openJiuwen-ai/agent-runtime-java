/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.reset;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.config.RestIngressSwitch;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.controller.query.QueryIngressSupport;
import com.openjiuwen.service.spec.dto.ResetConversationRequest;
import com.openjiuwen.service.spec.dto.ResetConversationResponse;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizedResource;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * MVC stack reset conversation controller ({@code POST /v1/reset_conversation}).
 *
 * @since 0.1.0
 */
@RestController
@ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = RestIngressSwitch.PREFIX, name = RestIngressSwitch.ENABLED, havingValue = "true",
        matchIfMissing = true)
public class ResetConversationMvcController {
    private final ObjectProvider<ServeOrchestrator> orchestratorProvider;

    private final ObjectProvider<AgentReadiness> readinessProvider;

    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostedIngressResolver hostedResolver;

    public ResetConversationMvcController(ObjectProvider<ServeOrchestrator> orchestratorProvider,
        ObjectProvider<AgentReadiness> readinessProvider, ObjectMapper objectMapper) {
        this.orchestratorProvider = orchestratorProvider;
        this.readinessProvider = readinessProvider;
        this.objectMapper = objectMapper;
    }

    /**
     * Resets conversation state on the v1 path.
     *
     * @param request the reset request body
     * @param response the servlet response
     * @return the reset response, or {@code null} when an error body was written
     * @throws IOException IOException
     */
    @PostMapping(value = AgentServicePaths.RESET_CONVERSATION_V1, produces = MediaType.APPLICATION_JSON_VALUE)
    @AuthorizedResource(resource = "session", action = "reset", resourceIdProperty = "conversationId")
    public ResetConversationResponse resetV1(@RequestBody ResetConversationRequest request,
        HttpServletResponse response) throws IOException {
        return handleReset(request, response);
    }

    ResetConversationResponse handleReset(ResetConversationRequest request, HttpServletResponse response)
        throws IOException {
        ResetIngressSupport.ValidationResult validation = ResetIngressSupport.validate(request);
        if (!validation.valid()) {
            writeJson(response, validation.errorStatus(), validation.errorBody());
            return null;
        }
        if (!isAgentReady()) {
            writeJson(response, HttpStatus.SERVICE_UNAVAILABLE.value(), QueryIngressSupport.agentNotReady());
            return null;
        }
        ServeOrchestrator orchestrator;
        try {
            if (hostedResolver == null) {
                orchestrator = orchestratorProvider.getIfAvailable();
            } else {
                var target = hostedResolver.resolveOrDefault(request.getAgentId());
                if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                        instanceof org.springframework.web.context.request.ServletRequestAttributes attributes) {
                    HostedIngressResolver.selected(attributes.getRequest(), target);
                }
                orchestrator = target.orchestrator();
            }
        } catch (HostedIngressResolver.SelectionException error) {
            writeJson(response, error.status(), Map.of("type", "error", "error", error.getMessage(),
                    "reason", error.reason()));
            return null;
        }
        if (orchestrator == null) {
            writeJson(response, HttpStatus.SERVICE_UNAVAILABLE.value(), QueryIngressSupport.serviceUnavailable());
            return null;
        }
        orchestrator.resetConversation(validation.conversationId());
        return ResetConversationResponse.ok(validation.conversationId());
    }

    private boolean isAgentReady() {
        AgentReadiness readiness = readinessProvider.getIfAvailable();
        return readiness == null || readiness.isAgentLoaded();
    }

    private void writeJson(HttpServletResponse response, int status, Object value) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), value);
    }
}

@RestController
@ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "openjiuwen.service.query", name = "legacy-path-enabled", havingValue = "true",
    matchIfMissing = true)
@ConditionalOnProperty(prefix = RestIngressSwitch.PREFIX, name = RestIngressSwitch.ENABLED, havingValue = "true",
        matchIfMissing = true)
class ResetLegacyMvcController {
    private final ResetConversationMvcController delegate;

    ResetLegacyMvcController(ResetConversationMvcController delegate) {
        this.delegate = delegate;
    }

    /**
     * Resets conversation state on the legacy path.
     *
     * @param request the reset request body
     * @param response the servlet response
     * @return the reset response, or {@code null} when an error body was written
     * @throws IOException IOException
     */
    @PostMapping(value = AgentServicePaths.RESET_CONVERSATION_LEGACY, produces = MediaType.APPLICATION_JSON_VALUE)
    @AuthorizedResource(resource = "session", action = "reset", resourceIdProperty = "conversationId")
    public ResetConversationResponse resetLegacy(@RequestBody ResetConversationRequest request,
        HttpServletResponse response) throws IOException {
        return delegate.handleReset(request, response);
    }
}
