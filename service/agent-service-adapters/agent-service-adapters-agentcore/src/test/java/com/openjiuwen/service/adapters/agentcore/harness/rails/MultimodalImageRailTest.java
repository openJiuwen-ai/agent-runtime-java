/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the image content stripping that protects models without image input.
 */
class MultimodalImageRailTest {

    @Test
    void imageBlocksAreRemovedAndTextPartsAreJoined() {
        List<Object> parts = List.of("look at this", Map.of("type", "image_url", "image_url", "data:image/png;base64,AAA"),
                Map.of("type", "text", "text", "and this"));
        Object[] result = MultimodalImageRail.stripImageContentBlocks(parts);
        assertEquals("look at this\nand this", result[0]);
        assertEquals(1, result[1]);
    }

    @Test
    void everyImageTypeIsRecognised() {
        for (String type : List.of("image", "image_url", "input_image", "IMAGE")) {
            assertEquals(1, MultimodalImageRail.stripImageContentBlocks(List.of(Map.of("type", type)))[1], type);
        }
        assertEquals(1, MultimodalImageRail.stripImageContentBlocks(
                List.of(Map.of("image", "x")))[1]);
        assertEquals(0, MultimodalImageRail.stripImageContentBlocks(List.of(Map.of("type", "text")))[1]);
    }

    @Test
    void messageWithOnlyImagesKeepsAPlaceholderInsteadOfEmptyContent() {
        Object[] result = MultimodalImageRail.stripImageContentBlocks(List.of(Map.of("type", "image")));
        assertEquals(MultimodalImageRail.IMAGE_CONTENT_OMITTED, result[0]);
        assertEquals(1, result[1]);
    }

    @Test
    void nonImageContentIsReturnedUnchanged() {
        String text = "plain";
        assertSame(text, MultimodalImageRail.stripImageContentBlocks(text)[0]);
        List<Object> parts = List.of(Map.of("type", "text", "text", "a"));
        assertSame(parts, MultimodalImageRail.stripImageContentBlocks(parts)[0]);
    }

    @Test
    void stripFromModelContextRewritesSubclassMessagesAndRemovesTheImageBlocks() {
        // setContent is declared once on BaseMessage and inherited by every message type; the rewrite must
        // therefore go through the public setter rather than a lookup on the concrete class.
        UserMessage mixed = new UserMessage("placeholder");
        mixed.setContent(new ArrayList<>(List.of("keep", Map.of("type", "image"))));
        ModelContext context = context(new ArrayList<>(List.of(mixed)));

        assertEquals(1, MultimodalImageRail.stripImageContentFromModelContext(context));
        assertEquals("keep", mixed.getContent());
    }

    @Test
    void stripFromModelContextReplacesAnImageOnlyMessageWithThePlaceholder() {
        AssistantMessage imageOnly = new AssistantMessage("placeholder");
        imageOnly.setContent(new ArrayList<>(List.of(Map.of("type", "image_url", "image_url", "data:..."),
                Map.of("type", "input_image"))));
        ModelContext context = context(new ArrayList<>(List.of(imageOnly)));

        assertEquals(2, MultimodalImageRail.stripImageContentFromModelContext(context));
        assertEquals(MultimodalImageRail.IMAGE_CONTENT_OMITTED, imageOnly.getContent());
    }

    @Test
    void stripFromModelContextRewritesEveryAffectedMessageInPlace() {
        UserMessage first = new UserMessage("p");
        first.setContent(new ArrayList<>(List.of(Map.of("type", "image"))));
        UserMessage second = new UserMessage("p");
        second.setContent(new ArrayList<>(List.of("b", Map.of("type", "image"))));
        UserMessage untouched = new UserMessage("plain");
        ModelContext context = context(new ArrayList<>(List.of(first, second, untouched)));

        assertEquals(2, MultimodalImageRail.stripImageContentFromModelContext(context));
        assertEquals(MultimodalImageRail.IMAGE_CONTENT_OMITTED, first.getContent());
        assertEquals("b", second.getContent());
        assertEquals("plain", untouched.getContent());
        assertEquals(List.of(first, second, untouched), context.getMessages());
    }

    @Test
    void stripFromModelContextLeavesTheListAloneWhenNothingMatches() {
        UserMessage plain = new UserMessage("text");
        ModelContext context = context(new ArrayList<>(List.of(plain)));
        assertEquals(0, MultimodalImageRail.stripImageContentFromModelContext(context));
        assertTrue(context.getMessages().contains(plain));
    }

    /** A ModelContext stand-in that only backs the two methods the rail touches. */
    private static ModelContext context(List<BaseMessage> messages) {
        return (ModelContext) java.lang.reflect.Proxy.newProxyInstance(ModelContext.class.getClassLoader(),
                new Class<?>[] {ModelContext.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMessages" -> messages;
                    case "setMessages" -> {
                        messages.clear();
                        messages.addAll((List<BaseMessage>) args[0]);
                        yield null;
                    }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> null;
                });
    }
}
