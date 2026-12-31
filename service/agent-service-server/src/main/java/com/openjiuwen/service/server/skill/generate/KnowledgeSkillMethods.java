/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.agent.SilentAgentRun;
import com.openjiuwen.service.server.skill.FileTrees;
import com.openjiuwen.service.server.skill.SkillInstall;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Creates a skill from a document or a link: a silent agent run drafts it, then it is installed.
 *
 * <p>A link is read by the agent itself with {@code web_fetch_webpage}, which refuses addresses of the internal
 * network, also after a redirect.
 *
 * @since 2026-12-28
 */
public final class KnowledgeSkillMethods implements SkillMethods {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeSkillMethods.class);
    private static final Set<String> METHODS = Set.of("skills.create_from_knowledge");
    private static final String BUILTIN_SKILL = "workswarm-builtin";
    private static final String INVALID = "SKILL_INVALID_PACKAGE";
    private static final String EXISTS = "SKILL_ALREADY_EXISTS";
    private static final String NAME = "name";

    private final SilentAgentRun agent;
    private final KnowledgeUploads uploads;

    /**
     * Creates the group.
     *
     * @param agent runs the agent without a conversation
     */
    public KnowledgeSkillMethods(SilentAgentRun agent) {
        this(agent, KnowledgeUploads.of(System::getenv));
    }

    /**
     * Creates the group from its parts.
     *
     * @param agent runs the agent without a conversation
     * @param uploads checks the documents
     */
    KnowledgeSkillMethods(SilentAgentRun agent, KnowledgeUploads uploads) {
        this.agent = agent;
        this.uploads = uploads;
    }

    @Override
    public Set<String> methods() {
        return METHODS;
    }

    @Override
    public HandlerResult answer(E2ARequestContext request, SkillStore store) throws IOException {
        String link = text(request, "link");
        String path = text(request, "file_path");
        if (link.isEmpty() == path.isEmpty()) {
            throw new SkillPackageException("SKILL_KNOWLEDGE_INPUT_CONFLICT", "link 与 file 必须且只能提供一个", null, null);
        }
        Path document = path.isEmpty() ? null : uploads.accept(path);
        String wanted = text(request, "skill_name");
        String derived = document == null ? lastSegment(link) : document.getFileName().toString();
        Set<String> taken = new TreeSet<>(store.names());
        Optional<String> existing = Stream.of(wanted, stem(derived)).filter(taken::contains).findFirst();
        if (existing.isPresent()) {
            return exists(existing.get());
        }
        KnowledgePrompt.Source source = new KnowledgePrompt.Source(link, document, wanted,
                text(request, "skill_description"));
        if (document == null) {
            return create(request, store, source, "", taken);
        }
        String content = uploads.read(document);
        try {
            return create(request, store, source, content, taken);
        } finally {
            uploads.discard(document);
        }
    }

    private HandlerResult create(E2ARequestContext request, SkillStore store, KnowledgePrompt.Source source,
            String content, Set<String> taken) throws IOException {
        KnowledgePrompt texts = "zh".equals(store.language()) ? KnowledgePrompt.ZH : KnowledgePrompt.EN;
        Path directory = Files.createTempDirectory("jiuwenswarm_skill_from_knowledge_");
        try {
            Path output = Files.createDirectory(directory.resolve("output"));
            List<Path> shared = new ArrayList<>(List.of(output));
            KnowledgePrompt.Source readable = source;
            if (source.document() != null) {
                // A file of its own: the directory of an upload may hold uploads of others, and the tools of the agent
                // read UTF-8 only.
                Path input = Files.createDirectory(directory.resolve("source"));
                String name = source.document().getFileName().toString();
                Path copy = Files.writeString(input.resolve(name.toLowerCase(Locale.ROOT).endsWith(".docx")
                        ? name + ".md" : name), content);
                shared.add(input);
                readable = new KnowledgePrompt.Source("", copy, source.name(), source.description());
            }
            SilentAgentRun.Outcome outcome = agent.run(request, new SilentAgentRun.Task(
                    texts.text(readable, output, taken), List.of(BUILTIN_SKILL), shared));
            if (!outcome.isSuccess()) {
                throw new SkillPackageException(INVALID, texts.missing() + " (" + outcome.error() + ")", null, null);
            }
            return install(validated(output, directory, texts), store, taken);
        } finally {
            delete(directory);
        }
    }

    /**
     * Puts the generated files through the checks of an imported package: exactly one skill, no links, the size limits,
     * and a front matter agent-core can read.
     *
     * @param output directory the agent wrote into
     * @param directory work directory of this request, receives the archive and the unpacked skill
     * @param texts texts in the language of the user
     * @return directory of the unpacked skill
     * @throws IOException when the files cannot be read, packed or unpacked
     */
    private static Path validated(Path output, Path directory, KnowledgePrompt texts) throws IOException {
        Path archive = directory.resolve("skill.zip");
        try (Stream<Path> files = Files.walk(output);
                ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (Path file : files.filter(entry -> Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)).toList()) {
                zip.putNextEntry(new ZipEntry(output.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        try {
            return SkillPackages.unpack(archive, Files.createDirectory(directory.resolve("skill")));
        } catch (SkillPackageException error) {
            if (String.valueOf(error.detailKey()).endsWith(".uploadMissingSkillMd")) {
                throw new SkillPackageException(INVALID, texts.missing(), null, null);
            }
            if (String.valueOf(error.detailKey()).endsWith(".uploadUnpackFailed")) {
                // The text of this key speaks of a zip file the user never saw.
                throw new SkillPackageException(INVALID, texts.ambiguous() + error.detailParams().get("error"), null,
                        null);
            }
            throw error;
        }
    }

    private static HandlerResult install(Path skill, SkillStore store, Set<String> taken) throws IOException {
        String name = SkillPackages.readManifest(skill).name();
        if (taken.contains(name)) {
            return exists(name);
        }
        Map<String, Object> installed;
        try {
            installed = new LinkedHashMap<>(store.install(new SkillInstall(skill, copy -> true,
                    Map.of("origin", "file-api:create-from-knowledge"), null, null, false, EXISTS)));
        } catch (SkillPackageException error) {
            if (EXISTS.equals(error.code())) {
                // Installed by someone else while the agent worked.
                return exists(name);
            }
            throw error;
        }
        log.info("Skill created from knowledge, skill={}", installed.get(NAME));
        installed.put("content", Files.readString(Path.of(String.valueOf(installed.get("workspace_path")))
                .resolve("SKILL.md")));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("skill", installed);
        return HandlerResult.ok(result);
    }

    /**
     * The WebUI expects a successful RPC with this content and shows the name.
     *
     * @param name name of the skill that is installed already
     * @return the answer with {@code success} false and the business code
     */
    private static HandlerResult exists(String name) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("code", EXISTS);
        result.put("detail", "skill " + name + " 已存在");
        result.put("skill_name", name);
        return HandlerResult.ok(result);
    }

    /**
     * Checks a link and returns the last segment of its path. The agent would only report a wrong link after a model
     * call.
     *
     * @param link address the user gave
     * @return the last segment, still percent-encoded; empty for an address without a path
     */
    private static String lastSegment(String link) {
        try {
            URI uri = new URI(link.replace(" ", "%20"));
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null) {
                String path = uri.getRawPath().replaceAll("/+$", "");
                return path.substring(path.lastIndexOf('/') + 1);
            }
        } catch (URISyntaxException ignored) {
            log.debug("A link has no valid syntax");
        }
        throw new SkillPackageException(INVALID, "链接无效，仅支持公网 http(s) 地址", null, null);
    }

    /**
     * The file name without its last extension; a leading dot is part of the name.
     *
     * @param fileName name of the document or last segment of a link
     * @return the name without extension and surrounding blank space
     */
    private static String stem(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return (dot > 0 ? fileName.substring(0, dot) : fileName).strip();
    }

    private static void delete(Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException error) {
            log.warn("A temporary directory remains, directory={}", directory, error);
        }
    }

    private static String text(E2ARequestContext request, String key) {
        return request.params().get(key) instanceof String value ? value.strip() : "";
    }
}
