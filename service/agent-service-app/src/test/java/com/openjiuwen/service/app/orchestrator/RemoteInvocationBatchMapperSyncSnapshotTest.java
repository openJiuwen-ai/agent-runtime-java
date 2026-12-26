/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test for C9: restoring and re-snapshotting a legacy sync shadow must not add async
 * member fields.
 *
 * @since 0.1.0
 */
class RemoteInvocationBatchMapperSyncSnapshotTest {
    @Test
    @SuppressWarnings("unchecked")
    void restoreThenSnapshotLegacySyncShadowKeepsSyncFormat() {
        Map<String, Object> legacyMember = new LinkedHashMap<>();
        legacyMember.put("index", 0);
        legacyMember.put("toolCallId", "call-a");
        legacyMember.put("toolName", "tool-call-a");
        legacyMember.put("agentName", "agent-call-a");
        legacyMember.put("state", "COMPLETED");
        legacyMember.put("remoteTaskId", "remote-a");
        legacyMember.put("resultCategory", "COMPLETED");
        legacyMember.put("result", "answer");
        Map<String, Object> legacySnapshot = new LinkedHashMap<>();
        legacySnapshot.put("batchId", "batch-sync");
        legacySnapshot.put("parentTaskId", "parent-1");
        legacySnapshot.put("resume", true);
        legacySnapshot.put("state", "READY_TO_RESUME");
        legacySnapshot.put("members", List.of(legacyMember));

        RemoteInvocationBatchMapper mapper = new RemoteInvocationBatchMapper(null);
        RemoteInvocationBatch restored = mapper.restore(legacySnapshot, request(), "parent-1", observer());
        Map<String, Object> resaved = mapper.snapshot(restored, "READY_TO_RESUME");
        Map<String, Object> resavedMember = ((List<Map<String, Object>>) resaved.get("members")).get(0);

        assertThat(resaved).doesNotContainKey("asyncDelegation");
        assertThat(resavedMember)
                .containsEntry("state", "COMPLETED")
                .containsEntry("remoteTaskId", "remote-a")
                .doesNotContainKeys("currentInvocationAccepted", "executionNoticeReceived", "submissionAccepted");
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation-1");
        request.setMetadata(Map.of());
        return request;
    }

    private static SerialQueryStreamObserver observer() {
        return new SerialQueryStreamObserver(mock(QueryStreamObserver.class));
    }
}
