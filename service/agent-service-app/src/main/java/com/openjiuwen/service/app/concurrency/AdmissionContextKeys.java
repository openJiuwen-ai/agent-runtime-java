/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;

/**
 * Package-internal {@code ServerCallContext} state keys used by the admission handoff.
 *
 * <p>These keys are not part of any public protocol and are only read/written by
 * {@link DefaultTaskAdmissionRuntime}. {@link #LEGACY_HANDOVER_MARKER} keeps the existing
 * direct-entry Boolean handover compatibility path unchanged.</p>
 */
final class AdmissionContextKeys {
    static final String EXECUTION_TICKET = "_openjiuwen_admission_execution_ticket";

    static final String EXECUTION_SIGNAL = "_openjiuwen_admission_execution_signal";

    static final String LEGACY_HANDOVER_MARKER = TaskAdmissionService.HANDOVER_MARKER_KEY;

    private AdmissionContextKeys() {
    }
}
