/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.server.session.SessionMetadata.PermissionSelection;
import com.openjiuwen.service.server.session.SessionMetadata.SessionEquipment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers the equipment recorded for a session: its shape in the metadata file and that no other write loses it.
 *
 * @since 2026-12-23
 */
class SessionEquipmentTest {
    private static final SessionEquipment EQUIPMENT = new SessionEquipment("expert", List.of("plugin"),
            List.of("amap", "files"), List.of("preset"));

    @TempDir
    Path root;

    @Test
    void toMap_withoutEquipment_hasNoKey() {
        assertThat(metadata().toMap()).doesNotContainKey(SessionEquipment.KEY);
        assertThat(SessionMetadata.fromMap(metadata().toMap()).sessionEquipment()).isNull();
    }

    @Test
    void toMap_withEmptyEquipment_keepsAllFourKeys() {
        Map<String, Object> written = metadata().withSessionEquipment(SessionEquipment.EMPTY).toMap();

        // Everything switched off is a decision of the user, not the absence of one.
        assertThat(written.get(SessionEquipment.KEY)).isEqualTo(Map.of("agent_template_name", "",
                "plugin_names", List.of(), "mcp", List.of(), "preset_mcp_applied", List.of()));
        assertThat(SessionMetadata.fromMap(written).sessionEquipment()).isEqualTo(SessionEquipment.EMPTY);
    }

    @Test
    void fromMap_writtenByPython_normalizesNamesAndToleratesBadTypes() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("agent_template_name", 7);
        raw.put("plugin_names", "not-a-list");
        raw.put("mcp", Arrays.asList(" amap ", "", null, 3, "files", "amap"));

        SessionEquipment equipment = SessionEquipment.fromMap(raw);

        assertThat(equipment).isEqualTo(new SessionEquipment("", List.of(), List.of("amap", "files"), List.of()));
        assertThat(SessionEquipment.fromMap("text")).isNull();
        assertThat(SessionEquipment.fromMap(null)).isNull();
    }

    @Test
    void everyCopy_keepsTheEquipment() {
        SessionMetadata equipped = metadata().withSessionEquipment(EQUIPMENT);

        assertThat(List.of(equipped.withProcessing(true), equipped.withTitle("t"), equipped.withModel("m"),
                equipped.withPermissionSelection(new PermissionSelection("default", 1)),
                equipped.afterHistoryRecord(HistoryRecord.user("r", "web", "hi", 1.0D)),
                SessionMetadata.fromMap(equipped.toMap())))
                .allSatisfy(copy -> assertThat(copy.sessionEquipment()).isEqualTo(EQUIPMENT));
        assertThat(equipped.withPermissionSelection(new PermissionSelection("default", 1)).withSessionEquipment(null)
                .permissionSelection()).isNotNull();
    }

    @Test
    void store_everyOtherWrite_keepsTheEquipment() {
        FileSessionStore store = new FileSessionStore(root.resolve("sessions"));
        String id = store.create(create()).metadata().sessionId();

        assertThat(store.updateSessionEquipment(id, EQUIPMENT).orElseThrow().sessionEquipment()).isEqualTo(EQUIPMENT);
        store.markProcessing(id, true);
        store.appendHistory(id, HistoryRecord.user("r", "web", "hi", 1.0D));
        store.rename(id, "title");
        store.updatePermissionSelection(id, null, "full_access");
        store.resetProcessing();

        SessionMetadata read = new FileSessionStore(root.resolve("sessions")).get(id).orElseThrow();
        assertThat(read.sessionEquipment()).isEqualTo(EQUIPMENT);
        assertThat(read.title()).isEqualTo("title");
        assertThat(read.messageCount()).isEqualTo(1);
    }

    @Test
    void store_unknownSession_writesNothing() {
        FileSessionStore store = new FileSessionStore(root.resolve("sessions"));

        assertThat(store.updateSessionEquipment("session-missing", EQUIPMENT)).isEmpty();
        assertThat(store.get("session-missing")).isEmpty();
    }

    private static SessionCreateRequest create() {
        return new SessionCreateRequest("token", "web", "", "", "agent", "work", "", "", "");
    }

    private static SessionMetadata metadata() {
        return SessionMetadata.create("session-1", create());
    }
}
