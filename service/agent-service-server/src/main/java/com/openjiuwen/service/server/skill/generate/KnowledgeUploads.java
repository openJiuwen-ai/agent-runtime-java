/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.server.skill.FileTrees;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The documents the upload endpoints of the Python WebUI stored.
 *
 * <p>The client names a path on this server. Python reads any file it names; here only an upload is accepted, as for a
 * skill package, because the content of the file ends up in a skill the user can read.
 *
 * @since 2026-12-28
 */
final class KnowledgeUploads {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeUploads.class);

    /** Directories of the endpoint for skill packages, which the WebUI uses for documents as well. */
    private static final String PACKAGE_PREFIX = "jiuwenswarm_skill_upload";
    private static final String DOCUMENT_PREFIX = "jiuwenswarm_knowledge_upload_";
    private static final long MAX_BYTES = 50L * 1024 * 1024;

    /** Largest file {@code read_file} of the agent reads. */
    private static final int MAX_TEXT_BYTES = 1024 * 1024;
    private static final String INVALID = "SKILL_INVALID_PACKAGE";
    private static final String TOO_LARGE = "SKILL_FILE_TOO_LARGE";

    private final Collection<Path> temporaryDirectories;

    /**
     * Creates the check.
     *
     * @param temporaryDirectories directories the endpoints may use as system temporary directory
     */
    KnowledgeUploads(Collection<Path> temporaryDirectories) {
        this.temporaryDirectories = List.copyOf(temporaryDirectories);
    }

    /**
     * Creates the check for this machine. Python and Node.js honour environment variables that Java ignores on Linux.
     *
     * @param environment environment lookup
     * @return the check
     */
    static KnowledgeUploads of(Function<String, String> environment) {
        List<Path> directories = new ArrayList<>(List.of(Path.of(System.getProperty("java.io.tmpdir"))));
        Stream.of("TMPDIR", "TEMP", "TMP").map(environment).filter(value -> value != null && !value.isBlank())
                .map(Path::of).filter(Path::isAbsolute).forEach(directories::add);
        return new KnowledgeUploads(directories);
    }

    /**
     * Checks an uploaded document.
     *
     * @param text path named by the client
     * @return the real path of the document
     * @throws IOException when the file cannot be read
     * @throws SkillPackageException when it is no upload or too large
     */
    Path accept(String text) throws IOException {
        Path requested;
        try {
            requested = Path.of(text).normalize();
        } catch (InvalidPathException ignored) {
            throw notAnUpload();
        }
        // The place is checked before the file, so that the answer does not tell whether an unrelated file exists.
        if (!isUploadPlace(requested)) {
            throw notAnUpload();
        }
        Path file;
        try {
            file = requested.toRealPath();
        } catch (IOException ignored) {
            throw failure(INVALID, "知识文档不存在: " + text);
        }
        if (!isUploadPlace(file)) {
            throw notAnUpload();
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw failure(INVALID, "知识文档不是文件");
        }
        requireSize(file, MAX_BYTES);
        return file;
    }

    /**
     * Reads the text of a document. A document without a readable text is refused here; otherwise the user would learn
     * it only after minutes, from a run that produced nothing.
     *
     * @param document an accepted document
     * @return the text
     * @throws IOException when the file cannot be read
     * @throws SkillPackageException when the format is not known or the text is too large for the tools of the agent
     */
    String read(Path document) throws IOException {
        String text = KnowledgeDocument.textOf(document).filter(content -> !content.isBlank())
                .orElseThrow(() -> failure(INVALID, "知识文档格式不受支持或没有文本内容，仅支持文本（如 .md、.txt、.html）和 Word（.docx），请先转换: "
                        + document.getFileName()));
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
            throw tooLarge(MAX_TEXT_BYTES);
        }
        return text;
    }

    /**
     * Deletes an accepted document with the directory of its upload. A directory shared by all uploads, as the
     * development server uses, is left to the server that made it.
     *
     * @param document the document
     */
    void discard(Path document) {
        Path directory = document.getParent();
        String name = directory.getFileName().toString();
        if (!name.startsWith(PACKAGE_PREFIX + "_") && !name.startsWith(DOCUMENT_PREFIX)) {
            return;
        }
        try {
            FileTrees.delete(directory);
        } catch (IOException error) {
            log.warn("An uploaded document remains, directory={}", directory, error);
        }
    }

    private static void requireSize(Path file, long limit) throws IOException {
        if (Files.size(file) > limit) {
            throw tooLarge(limit);
        }
    }

    private static SkillPackageException tooLarge(long limit) {
        return failure(TOO_LARGE, "知识文档超过限制（" + limit + " 字节）");
    }

    private boolean isUploadPlace(Path file) {
        Path directory = file.getParent();
        if (!file.isAbsolute() || directory == null || directory.getFileName() == null) {
            return false;
        }
        String name = directory.getFileName().toString();
        return (name.startsWith(PACKAGE_PREFIX) || name.startsWith(DOCUMENT_PREFIX)) && temporaryDirectories.stream()
                .anyMatch(temporary -> isSameDirectory(temporary, directory.getParent()));
    }

    private static boolean isSameDirectory(Path left, Path right) {
        try {
            return left.toRealPath().equals(right.toRealPath());
        } catch (IOException ignored) {
            // A directory that does not exist holds no upload.
            return false;
        }
    }

    private static SkillPackageException failure(String code, String message) {
        return new SkillPackageException(code, message, null, null);
    }

    private static SkillPackageException notAnUpload() {
        return new SkillPackageException("SKILL_UNSAFE_PATH", "The path is not an uploaded file",
                "skills.errors.uploadUnsafePath", Map.of("reason", "place"));
    }
}
