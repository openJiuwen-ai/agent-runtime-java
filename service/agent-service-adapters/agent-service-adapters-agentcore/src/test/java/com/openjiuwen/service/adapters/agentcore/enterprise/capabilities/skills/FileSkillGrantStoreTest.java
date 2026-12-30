/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.harness.security.skillauthorization.GrantDecision;
import com.openjiuwen.harness.security.skillauthorization.GrantStatus;
import com.openjiuwen.harness.security.skillauthorization.SkillGrant;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillManifest;
import com.openjiuwen.harness.security.skillauthorization.SkillTrustLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that a grant lives in the file of its session, that it is seen by every store over the same
 * files, and that an epoch move, a revocation and a deletion retire it.
 */
class FileSkillGrantStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SESSION = "s-1";

    @TempDir
    Path temp;

    private Path sessions;
    private Path data;
    private FileSkillGrantStore store;

    @BeforeEach
    void setUp() throws IOException {
        sessions = temp.resolve("sessions");
        data = temp.resolve("data");
        Files.createDirectories(sessions.resolve(SESSION));
        store = new FileSkillGrantStore(() -> sessions, () -> data);
    }

    @Test
    void aGrantLivesInTheSessionFileAndIsReadByARebuiltStore() throws IOException {
        SkillManifest manifest = manifest("demo", "hash-a", "md-a", Map.of("tools", Map.of("bash", "allow")));
        long generation = store.getAuthorizationGeneration(SESSION);

        store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, GrantDecision.LOCAL, "call-1", generation);
        store.activatePending(SESSION, "main", "demo", manifest, "call-1");

        FileSkillGrantStore rebuilt = new FileSkillGrantStore(() -> sessions, () -> data);
        SkillGrant active = rebuilt.getActive(SESSION, "main").orElseThrow();
        assertThat(active).isNotNull();
        assertThat(active.getSkillName()).isEqualTo("demo");
        assertThat(active.getStatus()).isEqualTo(GrantStatus.ACTIVE);
        assertThat(active.getOverlaySnapshot()).containsEntry("tools", Map.of("bash", "allow"));
        assertThat(rebuilt.getAuthorizationGeneration(SESSION)).isEqualTo(generation);
        Map<String, Object> state = state();
        assertThat(state).containsEntry("schema", 2).containsEntry("session_id", SESSION);
        assertThat(state.get("worker_owner")).asString().isNotBlank();
    }

    @Test
    void movingTheEpochRetiresEveryApproval() {
        SkillManifest manifest = manifest("demo", "hash-a", "md-a", Map.of("tools", Map.of("bash", "allow")));
        long before = approve(manifest, GrantDecision.LOCAL);

        store.clearAll();

        long after = store.getAuthorizationGeneration(SESSION);
        assertThat(after).isNotEqualTo(before);
        assertThat(store.getActive(SESSION, "main")).as("a grant approved under the old epoch").isEmpty();
        assertThatThrownBy(() -> store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, GrantDecision.LOCAL, "call-2",
                before)).isInstanceOf(IllegalStateException.class).hasMessageContaining("changed");
    }

    @Test
    void aRevocationRetiresTheActiveGrantAndRefusesALateAnswer() {
        SkillManifest manifest = manifest("demo", "hash-a", "md-a", Map.of("tools", Map.of("bash", "allow")));
        long generation = approve(manifest, GrantDecision.SESSION);
        FileSkillGrantStore canceller = new FileSkillGrantStore(() -> sessions, () -> data);

        canceller.stageRevocation(SESSION);
        canceller.publishRevocation(SESSION);

        assertThat(sessions.resolve(SESSION).resolve(".skill_authorization").resolve("revocation.json")).exists();
        assertThat(store.getActive(SESSION, "main")).isEmpty();
        List<SkillGrant> grants = store.listGrants(SESSION, "main");
        assertThat(grants).hasSize(1);
        assertThat(grants.get(0).getStatus()).as("a session approval keeps its record").isEqualTo(
                GrantStatus.APPROVED_INACTIVE);
        assertThatThrownBy(() -> store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, GrantDecision.LOCAL, "call-2",
                generation)).isInstanceOf(IllegalStateException.class).hasMessageContaining("changed");
    }

    @Test
    void aDeletedSessionKeepsNoGrantAndTakesNoNewOne() throws IOException {
        SkillManifest manifest = manifest("demo", "hash-a", "md-a", Map.of("tools", Map.of("bash", "allow")));
        approve(manifest, GrantDecision.LOCAL);

        store.clearSession(SESSION);

        assertThat(state()).containsEntry("deleted", true);
        assertThat(store.getActive(SESSION, "main")).isEmpty();
        assertThatThrownBy(() -> store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, GrantDecision.LOCAL, "call-2",
                null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("deleted");
        store.clearSession("missing-session");
    }

    @Test
    void switchingTheFeatureOffClearsWhatAnEarlierProcessPersisted() throws IOException {
        approve(manifest("demo", "hash-a", "md-a", Map.of("tools", Map.of("bash", "allow"))), GrantDecision.LOCAL);

        store.syncFeatureState(SESSION, true);
        assertThat(store.listGrants(SESSION, "main")).hasSize(1);
        store.syncFeatureState(SESSION, false);

        assertThat(state()).containsEntry("feature_enabled", false);
        assertThat(store.listGrants(SESSION, "main")).isEmpty();
        assertThat(store.getActiveSkillExecution(SESSION, "main")).isNull();
    }

    @Test
    void anExecutionWindowIsSharedToo() {
        store.enterSkillExecution(SESSION, "main", "demo");

        assertThat(new FileSkillGrantStore(() -> sessions, () -> data).getActiveSkillExecution(SESSION, "main"))
                .isEqualTo("demo");
        store.exitSkillExecution(SESSION, "main");
        assertThat(store.getActiveSkillExecution(SESSION, "main")).isNull();
    }

    @Test
    void onlyARealSessionHasState() {
        for (String invalid : List.of("default", "", "  ", "../other", "a/b", "a\\b")) {
            assertThatThrownBy(() -> store.sessionDirectory(invalid)).as("id " + invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> store.sessionDirectory(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(store::authorizationGeneration).as("a generation belongs to a session")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.getAuthorizationGeneration("default")).isInstanceOf(RuntimeException.class);
        assertThat(FileSkillGrantStore.isRealSessionId("0f3a-9_b.c")).isTrue();
    }

    @Test
    void aSessionWithoutADirectoryIsReadAsEmptyAndRefusesWrites() {
        assertThat(store.getActive("s-2", "main")).isEmpty();
        assertThatThrownBy(() -> store.listGrants("s-2", null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.getAuthorizationGeneration("s-2"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not initialized");
    }

    @Test
    void aSessionWhoseWorkerHasGoneRetiresItsGrants() throws IOException {
        approve(manifest("demo", "hash-a", "md-a", Map.of("tools", Map.of("bash", "allow"))), GrantDecision.LOCAL);
        Path stateFile = sessions.resolve(SESSION).resolve(".skill_authorization").resolve("state.json");
        Map<String, Object> state = new LinkedHashMap<>(state());
        state.put("worker_owner", "999999-00000000-0000-0000-000000000000");
        Files.writeString(stateFile, MAPPER.writeValueAsString(state));

        assertThat(store.getActive(SESSION, "main")).as("no live worker answers for the approval").isEmpty();
    }

    /** Approves a skill and activates it; @return the generation the approval was bound to. */
    private long approve(SkillManifest manifest, GrantDecision decision) {
        long generation = store.getAuthorizationGeneration(SESSION);
        store.createPendingGrant(new SkillGrantStore.ScopeKey(SESSION, "main"), manifest, decision, "call-1", generation);
        store.activatePending(SESSION, "main", "demo", manifest, "call-1");
        assertThat(store.getActive(SESSION, "main")).isPresent();
        return generation;
    }

    private Map<String, Object> state() throws IOException {
        return MAPPER.readValue(
                Files.readString(sessions.resolve(SESSION).resolve(".skill_authorization").resolve("state.json")),
                new TypeReference<Map<String, Object>>() {
                });
    }

    private static SkillManifest manifest(String name, String permissionsHash, String skillMdHash,
            Map<String, Object> overlay) {
        return SkillManifest.builder()
                .skillName(name)
                .source("test")
                .version("1")
                .trust(SkillTrustLevel.OTHER)
                .permissionsHash(permissionsHash)
                .skillMdHash(skillMdHash)
                .overlay(new LinkedHashMap<>(overlay))
                .build();
    }
}
