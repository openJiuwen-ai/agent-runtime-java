/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.cron;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.harness.prompts.tools.ToolMetadataRegistry;
import com.openjiuwen.harness.tools.CronTool;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Creates the agent-core cron tools for one request from a {@link HarnessCronBackend}.
 *
 * <p>The tool set mirrors Python's {@code cron_tools.build_tools}: the unified
 * {@code cron} action tool plus the legacy {@code cron_*} tools. The installed
 * agent-core version builds those tools with a generic description; the prompt
 * metadata registered by {@link ToolMetadataRegistry} (7-field cron guidance)
 * is attached here so the model sees the same instructions as in Python.</p>
 *
 * @since 2026-12-24
 */
public final class HarnessCronTools {
    /** Delivery channels advertised by the tools' {@code targets} schema. */
    static final List<String> TARGET_CHANNELS = List.of(
            "web", "tui", "feishu", "dingtalk", "wecom", "wechat", "whatsapp");

    /** Target used when the agent omits one. */
    static final String DEFAULT_TARGET_CHANNEL = "web";

    private HarnessCronTools() {
    }

    /**
     * Creates the cron tools of one request.
     *
     * @param backend backend managing the scheduled tasks
     * @param context current request context
     * @param language prompt language ({@code cn} or {@code en})
     * @param agentId agent id recorded in the tool descriptions
     * @return tools to add to the agent's tool list
     */
    public static List<Tool> create(HarnessCronBackend backend, HarnessCronContext context, String language,
            String agentId) {
        Objects.requireNonNull(backend, "backend");
        HarnessCronContext resolved = context == null
                ? new HarnessCronContext(DEFAULT_TARGET_CHANNEL, "", Map.of(), "") : context;
        CronTool.CronToolContext coreContext = new CronTool.CronToolContext(resolved.channelId(),
                resolved.sessionId(), resolved.metadata(), resolved.mode());
        List<Tool> raw = CronTool.createCronTools(adapter(backend, resolved), coreContext, language,
                TARGET_CHANNELS, DEFAULT_TARGET_CHANNEL, true, agentId);
        List<Tool> enriched = new ArrayList<>(raw.size());
        for (Tool tool : raw) {
            enriched.add(withPromptMetadata(tool, language));
        }
        return enriched;
    }

    private static CronTool.CronToolBackend adapter(HarnessCronBackend backend, HarnessCronContext context) {
        return new CronTool.CronToolBackend() {
            @Override
            public List<Map<String, Object>> listJobs(boolean shouldIncludeDisabled) throws Exception {
                return backend.listJobs(shouldIncludeDisabled, context);
            }

            @Override
            public Map<String, Object> getJob(String jobId) throws Exception {
                return backend.getJob(jobId, context);
            }

            @Override
            public Map<String, Object> createJob(Map<String, Object> params, CronTool.CronToolContext ignored)
                    throws Exception {
                return backend.createJob(params, context);
            }

            @Override
            public Map<String, Object> updateJob(String jobId, Map<String, Object> patch,
                    CronTool.CronToolContext ignored) throws Exception {
                return backend.updateJob(jobId, patch, context);
            }

            @Override
            public boolean deleteJob(String jobId) throws Exception {
                return backend.deleteJob(jobId, context);
            }

            @Override
            public Map<String, Object> toggleJob(String jobId, boolean shouldEnable) throws Exception {
                return backend.toggleJob(jobId, shouldEnable, context);
            }

            @Override
            public List<Map<String, Object>> previewJob(String jobId, int count) throws Exception {
                return backend.previewJob(jobId, count, context);
            }

            @Override
            public String runNow(String jobId) throws Exception {
                return backend.runNow(jobId, context);
            }

            @Override
            public Map<String, Object> status() throws Exception {
                return backend.status(context);
            }

            @Override
            public List<Map<String, Object>> getRuns(String jobId, int limit) throws Exception {
                return backend.getRuns(jobId, limit);
            }

            @Override
            public Map<String, Object> wake(String text, CronTool.CronToolContext ignored, String mode)
                    throws Exception {
                return backend.wake(text, context, mode);
            }
        };
    }

    private static Tool withPromptMetadata(Tool source, String language) {
        ToolCard original = source.getCard();
        if (original == null) {
            return source;
        }
        String name = original.getName() == null ? "" : original.getName();
        String description = original.getDescription();
        Map<String, Object> inputParams = original.getInputParams();
        try {
            description = ToolMetadataRegistry.getToolDescription(name, language);
            inputParams = ToolMetadataRegistry.getToolInputParams(name, language);
        } catch (IllegalStateException unregistered) {
            // Keep the tool's own description when this core version has no provider for it.
        }
        Map<String, Object> properties = original.getProperties() == null
                ? Map.of() : new java.util.LinkedHashMap<>(original.getProperties());
        ToolCard card = new ToolCard(original.getId(), original.getName(), description, inputParams, properties);
        card.setParallelSafe(original.isParallelSafe());
        card.setStateless(original.isStateless());
        card.setIdempotent(original.isIdempotent());
        if (source instanceof LocalFunction local && local.getFunc() != null) {
            // The core tool validates its inputs against its own card; rebuild it so the enriched
            // schema (name, cron_expr, timezone, ...) is the one validated and the defaults applied.
            return new LocalFunction(card, local.getFunc());
        }
        return new MetadataTool(card, source);
    }

    private static final class MetadataTool extends Tool {
        private final Tool delegate;

        MetadataTool(ToolCard card, Tool delegate) {
            super(card);
            this.delegate = delegate;
        }

        @Override
        public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
            return delegate.invoke(inputs, kwargs);
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
            return delegate.stream(inputs, kwargs);
        }
    }
}
