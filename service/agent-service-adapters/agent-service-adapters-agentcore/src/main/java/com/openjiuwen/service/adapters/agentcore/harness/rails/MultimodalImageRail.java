/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Prepare image attachments for native multimodal model input.
 *
 * <p>Translates {@code rails/multimodal_image_rail.py::MultimodalImageRail}.
 *
 * <p>When image-multimodal is enabled, the Python version installs a context-window
 * mutator that injects image content parts into the latest user message. The Java
 * {@code ModelContext} does not expose a window-mutator hook, so the injection path
 * ({@code ensure_multimodal_image_window_mutator}) is stubbed here. The strip path
 * (removing image content blocks when multimodal is disabled) is fully translated
 * via {@code getMessages()}/{@code setMessages()}.
 *
 * @since 0.2.5
 */
public class MultimodalImageRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(MultimodalImageRail.class);

    private Boolean isEnableImageMultimodal;
    private Object deepAgent;

    public MultimodalImageRail() {
        this(null);
    }

    public MultimodalImageRail(Boolean isEnableImageMultimodal) {
        this.isEnableImageMultimodal = isEnableImageMultimodal;
    }

    @Override
    public int priority() {
        return 75;
    }

    @Override
    public void init(Object agent) {
        this.deepAgent = agent;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        ModelContext context = ctx.getContext();
        if (context == null) {
            return;
        }
        if (readImageMultimodalEnabled()) {
            // NOTE: the window-mutator injection path is not available in Java
            // ModelContext. The stripImageContentBlocks path below handles the
            // disabled case. When agent-core-java adds a context-window mutator
            // hook, enable the injection here.
            LOG.debug("[MultimodalImageRail] image multimodal enabled — injection path stubbed");
            return;
        }

        int removed = stripImageContentFromModelContext(context);
        if (removed > 0) {
            LOG.info("Removed {} image content block(s) from chat-model context", removed);
        }
    }

    private boolean readImageMultimodalEnabled() {
        if (isEnableImageMultimodal != null) {
            return isEnableImageMultimodal;
        }
        Object deepConfig = getAttribute(deepAgent, "deepConfig");
        if (deepConfig == null) {
            deepConfig = getAttribute(deepAgent, "_deep_config");
        }
        if (deepConfig == null) {
            return false;
        }
        Object value = getAttribute(deepConfig, "enableReadImageMultimodal");
        if (value == null) {
            value = getAttribute(deepConfig, "enable_read_image_multimodal");
        }
        if (value instanceof Boolean isParsed) {
            return isParsed;
        }
        return false;
    }

    /**
     * Strip image content blocks from all messages in the model context.
     *
     * @param context the model context whose messages are cleaned
     * @return total number of blocks removed
     */
    static int stripImageContentFromModelContext(ModelContext context) {
        List<BaseMessage> messages = context.getMessages();
        int removedTotal = 0;
        List<BaseMessage> updated = new ArrayList<>();
        boolean isChanged = false;

        for (BaseMessage message : messages) {
            Object content = message.getContent();
            Object[] result = stripImageContentBlocks(content);
            Object sanitized = result[0];
            int removed = (int) result[1];
            if (removed > 0) {
                removedTotal += removed;
                // setContent is public on BaseMessage and not overridden by any message type, so the public
                // setter is called directly. The migrated code looked the method up with getDeclaredMethod on
                // the concrete class, which never declares it, so the lookup always failed and the image blocks
                // were counted but never removed.
                message.setContent(sanitized);
                isChanged = true;
            }
            updated.add(message);
        }

        if (isChanged) {
            context.setMessages(updated);
        }
        return removedTotal;
    }

    /** Placeholder text left in a message whose image blocks were all removed. */
    static final String IMAGE_CONTENT_OMITTED =
            "[Image content omitted from chat-model context. Use the original image "
                    + "path or a vision tool when image analysis is required.]";
    private static final Set<String> IMAGE_CONTENT_TYPES = Set.of("image", "image_url", "input_image");

    /**
     * Remove image content blocks from one message content value.
     *
     * <p>Inlined from the private repository's {@code UserPromptBuilder}; the rest of that class is not part
     * of phase 1.
     *
     * @param content the message content, a list of parts or any other value
     * @return the sanitized content and the number of removed blocks
     */
    @SuppressWarnings("unchecked")
    static Object[] stripImageContentBlocks(Object content) {
        if (!(content instanceof List<?> list)) {
            return new Object[]{content, 0};
        }
        List<Object> keptParts = new ArrayList<>();
        int removed = 0;
        for (Object part : list) {
            if (isImageContentBlock(part)) {
                removed++;
            } else {
                keptParts.add(part);
            }
        }
        if (removed == 0) {
            return new Object[]{content, 0};
        }
        if (keptParts.isEmpty()) {
            return new Object[]{IMAGE_CONTENT_OMITTED, removed};
        }
        List<String> textParts = new ArrayList<>();
        for (Object part : keptParts) {
            String text = textFromContentPart(part);
            if (text == null) {
                return new Object[]{keptParts, removed};
            }
            if (!text.isEmpty()) {
                textParts.add(text);
            }
        }
        String joined = String.join("\n", textParts).strip();
        return new Object[]{joined.isEmpty() ? IMAGE_CONTENT_OMITTED : joined, removed};
    }

    private static boolean isImageContentBlock(Object part) {
        if (!(part instanceof Map<?, ?> rawMap)) {
            return false;
        }
        Map<String, Object> partMap = (Map<String, Object>) rawMap;
        String blockType = String.valueOf(partMap.getOrDefault("type", "")).strip().toLowerCase();
        if (IMAGE_CONTENT_TYPES.contains(blockType)) {
            return true;
        }
        return partMap.containsKey("image_url") || partMap.containsKey("image");
    }

    private static String textFromContentPart(Object part) {
        if (part instanceof String text) {
            return text;
        }
        if (part instanceof Map<?, ?> map) {
            Object text = ((Map<String, Object>) map).get("text");
            if (text instanceof String value) {
                return value;
            }
        }
        return null;
    }

    private static Object getAttribute(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        try {
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(obj);
        } catch (Exception e) {
            return null;
        }
    }
}
