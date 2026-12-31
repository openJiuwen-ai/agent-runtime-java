/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The requests for the user to answer that an agent emits as interrupt chunks. */
final class UserInterrupts {
    private UserInterrupts() {
    }

    /**
     * Returns the interrupts contained in an interrupt chunk.
     *
     * @param data payload of the interrupt chunk
     * @return the interrupts; empty when the payload holds none
     */
    static List<Map<String, Object>> of(Object data) {
        List<Map<String, Object>> interrupts = new ArrayList<>();
        if (data instanceof Map<?, ?> map) {
            interrupts.add(copy(map));
            return interrupts;
        }
        if (data instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    interrupts.add(copy(map));
                }
            }
        }
        return interrupts;
    }

    private static Map<String, Object> copy(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }
}
