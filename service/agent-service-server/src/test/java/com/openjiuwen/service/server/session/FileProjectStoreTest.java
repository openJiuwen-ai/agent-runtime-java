/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the project registry against the rules of design section 5.12: the Python-compatible file shape,
 * the three write guarantees, name and identifier validation, pin compaction and the soft-delete cycle.
 *
 * @since 2026-12-21
 */
class FileProjectStoreTest {

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    @TempDir
    Path temporaryDirectory;

    private FileProjectStore store() {
        return new FileProjectStore(temporaryDirectory.resolve("projects.json"),
                temporaryDirectory.resolve("workspace"));
    }

    @Test
    @DisplayName("a project survives create, rename, hide and restore across instances")
    void persistsCreateRenameHideAndRestoreAcrossInstances() {
        FileProjectStore store = store();

        ProjectCreateResult created = store.createOrRestore("Alpha", "", "work");
        assertThat(created.isRestored()).isFalse();
        assertThat(created.project().projectId()).matches("proj_[0-9a-f]{8}");
        assertThat(Path.of(created.project().projectDir())).isDirectory();
        assertThat(store.rename(created.project().projectId(), "Beta"))
                .get().extracting(ProjectMetadata::name).isEqualTo("Beta");
        assertThat(store.hide(created.project().projectId()))
                .get().extracting(ProjectMetadata::isHidden).isEqualTo(true);
        assertThat(store.list(false)).isEmpty();
        assertThat(store.list(true)).hasSize(1);

        FileProjectStore restarted = store();
        assertThat(restarted.list(false)).isEmpty();
        assertThat(restarted.get(created.project().projectId())).get()
                .extracting(ProjectMetadata::isHidden).isEqualTo(true);
        assertThat(restarted.restore(created.project().projectId())).get().satisfies(project -> {
            assertThat(project.isHidden()).isFalse();
            assertThat(project.name()).isEqualTo("Beta");
        });
        assertThat(Files.exists(temporaryDirectory.resolve("projects.json.lock"))).isTrue();
    }

    @Test
    @DisplayName("a hidden project is restored by path instead of created twice")
    void restoresHiddenProjectByPathAndRejectsDuplicatesAndInvalidNames() throws Exception {
        FileProjectStore store = store();
        Path explicit = Files.createDirectories(temporaryDirectory.resolve("external"));
        ProjectMetadata original = store.createOrRestore("External", explicit.toString(), "code").project();
        store.hide(original.projectId());

        ProjectCreateResult restored = store.createOrRestore("Restored", explicit.toString(), "code");
        assertThat(restored.isRestored()).isTrue();
        assertThat(restored.project().projectId()).isEqualTo(original.projectId());
        assertThat(restored.project().name()).isEqualTo("Restored");
        assertThat(store.list(true)).hasSize(1);

        assertThatThrownBy(() -> store.createOrRestore("Restored", "", "code"))
                .isInstanceOf(ProjectStoreException.class)
                .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("CONFLICT");
        assertThatThrownBy(() -> store.createOrRestore("../escape", "", "work"))
                .isInstanceOf(ProjectStoreException.class)
                .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("BAD_REQUEST");
        assertThatThrownBy(() -> store.createOrRestore("CON", "", "work"))
                .isInstanceOf(ProjectStoreException.class);
        assertThatThrownBy(() -> store.createOrRestore("Visible", "", "chat"))
                .isInstanceOf(ProjectStoreException.class)
                .hasMessageContaining("work_mode");
    }

    @Test
    @DisplayName("a visible project with the same path is a conflict")
    void rejectsVisibleProjectAtTheSamePath() throws Exception {
        FileProjectStore store = store();
        Path explicit = Files.createDirectories(temporaryDirectory.resolve("external"));
        store.createOrRestore("First", explicit.toString(), "work");

        assertThatThrownBy(() -> store.createOrRestore("Second", explicit.toString(), "work"))
                .isInstanceOf(ProjectStoreException.class)
                .hasMessageContaining("project_dir");
        assertThat(((ProjectStoreException) catchThrowable(
                () -> store.createOrRestore("Second", explicit.toString(), "work"))).code()).isEqualTo("CONFLICT");
    }

    @Test
    @DisplayName("pinning moves the newest project first and compacts the orders")
    void pinningMovesNewestProjectFirstAndCompactsOrders() {
        FileProjectStore store = store();
        String first = store.createOrRestore("One", "", "work").project().projectId();
        String second = store.createOrRestore("Two", "", "work").project().projectId();
        String third = store.createOrRestore("Three", "", "work").project().projectId();

        store.pin(first, true);
        store.pin(second, true);
        assertThat(store.get(second)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(1);
        assertThat(store.get(first)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(2);

        store.pin(third, true);
        assertThat(store.list(false)).extracting(ProjectMetadata::projectId).containsExactly(third, second, first);

        store.pin(second, false);
        assertThat(store.get(first)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(2);
        assertThat(store.get(third)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(1);
        assertThat(store.get(second)).get().extracting(ProjectMetadata::isPinned).isEqualTo(false);
        assertThat(store.get(second)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(0);

        store.pin(third, false);
        store.pin(first, false);
        assertThat(store.list(false)).extracting(ProjectMetadata::isPinned).containsOnly(false);
    }

    @Test
    @DisplayName("removing a pinned project compacts the remaining pins")
    void hidingAPinnedProjectCompactsTheRemainingPins() {
        FileProjectStore store = store();
        String first = store.createOrRestore("One", "", "work").project().projectId();
        String second = store.createOrRestore("Two", "", "work").project().projectId();
        store.pin(first, true);
        store.pin(second, true);

        ProjectMetadata hidden = store.hide(first).orElseThrow();
        assertThat(hidden.isPinned()).isFalse();
        assertThat(hidden.pinOrder()).isZero();
        assertThat(store.get(second)).get().extracting(ProjectMetadata::pinOrder).isEqualTo(1);
    }

    @Test
    @DisplayName("the default projects cannot be renamed, pinned, removed or restored")
    void defaultProjectsAreRejected() {
        FileProjectStore store = store();

        for (String action : List.of("rename", "pin", "hide", "restore")) {
            for (String id : WorkMode.DEFAULT_PROJECT_IDS) {
                assertThatThrownBy(() -> {
                    switch (action) {
                        case "rename" -> store.rename(id, "x");
                        case "pin" -> store.pin(id, true);
                        case "hide" -> store.hide(id);
                        default -> store.restore(id);
                    }
                }).as(action + " " + id)
                        .isInstanceOf(ProjectStoreException.class)
                        .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("FORBIDDEN");
            }
        }
    }

    @Test
    @DisplayName("malformed identifiers and invalid names are rejected")
    void rejectsMalformedIdentifiersAndInvalidNames() {
        FileProjectStore store = store();

        assertThatThrownBy(() -> store.get("proj_1234"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("invalid project_id");
        assertThatThrownBy(() -> store.rename("not-a-project", "x"))
                .isInstanceOf(ProjectStoreException.class);
        assertThatThrownBy(() -> store.createOrRestore("   ", "", "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("required");
        assertThatThrownBy(() -> store.createOrRestore("a/b", "", "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("illegal characters");
        assertThatThrownBy(() -> store.createOrRestore("x".repeat(201), "", "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("too long");
        assertThatThrownBy(() -> store.createOrRestore("COM1", "", "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("reserved");
    }

    @Test
    @DisplayName("a hidden project cannot be renamed or pinned and an unknown project answers empty")
    void hiddenAndUnknownProjectsAnswerEmpty() {
        FileProjectStore store = store();
        String id = store.createOrRestore("Alpha", "", "work").project().projectId();
        store.hide(id);

        assertThat(store.rename(id, "Beta")).isEmpty();
        assertThat(store.pin(id, true)).isEmpty();
        assertThat(store.rename("proj_00000000", "Beta")).isEmpty();
        assertThat(store.pin("proj_00000000", true)).isEmpty();
        assertThat(store.hide("proj_00000000")).isEmpty();
        assertThat(store.restore("proj_00000000")).isEmpty();
        assertThatThrownBy(() -> store.restore(store.createOrRestore("Beta", "", "work").project().projectId()))
                .isInstanceOf(ProjectStoreException.class)
                .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("CONFLICT");
    }

    @Test
    @DisplayName("restoring is refused when a visible project has taken the name")
    void restoreRefusesANameThatIsNowVisible() {
        FileProjectStore store = store();
        String original = store.createOrRestore("Alpha", "", "work").project().projectId();
        store.hide(original);
        store.createOrRestore("Alpha", "", "work");

        assertThatThrownBy(() -> store.restore(original))
                .isInstanceOf(ProjectStoreException.class)
                .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("CONFLICT");
    }

    @Test
    @DisplayName("relative, missing and symbolic-link directories are refused")
    void rejectsRelativeMissingAndSymlinkProjectDirectories() throws Exception {
        FileProjectStore store = store();
        assertThatThrownBy(() -> store.createOrRestore("Relative", "relative", "work"))
                .isInstanceOf(ProjectStoreException.class).hasMessageContaining("absolute");
        assertThatThrownBy(() -> store.createOrRestore("Missing",
                temporaryDirectory.resolve("missing").toString(), "work"))
                .isInstanceOf(ProjectStoreException.class)
                .extracting(error -> ((ProjectStoreException) error).code()).isEqualTo("PROJECT_DIR_MISSING");
        assertThat(store.list(true)).isEmpty();

        Path target = Files.createDirectories(temporaryDirectory.resolve("target"));
        Path link = temporaryDirectory.resolve("linked");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) {
            return;
        }
        assertThatThrownBy(() -> store.createOrRestore("Linked", link.toString(), "work"))
                .isInstanceOf(ProjectStoreException.class);
    }

    @Test
    @DisplayName("a field this instance does not interpret survives a write unchanged")
    void unknownFieldsSurviveAWrite() throws Exception {
        Path registry = temporaryDirectory.resolve("projects.json");
        Files.createDirectories(registry.getParent());
        ObjectMapper mapper = new ObjectMapper();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("project_id", "proj_0123abcd");
        entry.put("name", "Legacy");
        entry.put("project_dir", "");
        entry.put("pinned", false);
        entry.put("pin_order", 0);
        entry.put("hidden", false);
        entry.put("created_at", 1_700_000_000.0);
        entry.put("updated_at", 1_700_000_000.0);
        entry.put("work_mode", "code");
        entry.put("git", Map.of("available", false));
        entry.put("additional_dirs", List.of("C:/extra"));
        entry.put("future_field", "kept");
        Files.writeString(registry, mapper.writeValueAsString(Map.of("version", 1, "projects", List.of(entry))));

        FileProjectStore store = new FileProjectStore(registry, temporaryDirectory.resolve("workspace"));
        ProjectMetadata renamed = store.rename("proj_0123abcd", "Renamed").orElseThrow();
        assertThat(renamed.extras()).containsEntry("additional_dirs", List.of("C:/extra"))
                .containsEntry("future_field", "kept");
        assertThat(renamed.git()).containsEntry("available", false);

        LinkedHashMap<String, Object> saved = mapper.readValue(Files.readString(registry), MAP_TYPE);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) ((List<?>) saved.get("projects")).get(0);
        assertThat(first).containsEntry("name", "Renamed")
                .containsEntry("additional_dirs", List.of("C:/extra"))
                .containsEntry("future_field", "kept");
        assertThat(saved.get("version")).isEqualTo(1);
    }

    @Test
    @DisplayName("a corrupt registry is reported and never replaced")
    void reportsCorruptRegistryInsteadOfReplacingIt() throws Exception {
        Path registry = temporaryDirectory.resolve("projects.json");
        Files.writeString(registry, "{not-json");
        FileProjectStore store = new FileProjectStore(registry, temporaryDirectory.resolve("workspace"));

        assertThatThrownBy(() -> store.list(true)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> store.createOrRestore("Alpha", "", "work")).isInstanceOf(RuntimeException.class);
        assertThat(Files.readString(registry)).isEqualTo("{not-json");
        assertThat(temporaryDirectory.resolve("workspace").resolve("work")).doesNotExist();
    }

    @Test
    @DisplayName("a file without a projects array is refused")
    void refusesAFileWithoutAProjectsArray() throws Exception {
        Path registry = temporaryDirectory.resolve("projects.json");
        Files.writeString(registry, "{\"version\":1}");
        FileProjectStore store = new FileProjectStore(registry, temporaryDirectory.resolve("workspace"));

        assertThatThrownBy(() -> store.list(true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("projects must be an array");
        assertThat(Files.readString(registry)).isEqualTo("{\"version\":1}");
    }

    @Test
    @DisplayName("the Python pretty-print shape is reproduced")
    void writesThePythonShape() throws Exception {
        FileProjectStore store = store();
        String id = store.createOrRestore("Alpha", "", "work").project().projectId();

        String content = Files.readString(temporaryDirectory.resolve("projects.json"));
        assertThat(content).startsWith("{").endsWith("}\n");
        assertThat(content).contains("\"project_id\" : \"" + id + "\"")
                .contains("\"git\" : { }")
                .contains("\"pinned\" : false");
        assertThat(temporaryDirectory.resolve("workspace").resolve("work").resolve("Alpha")).isDirectory();
    }
}
