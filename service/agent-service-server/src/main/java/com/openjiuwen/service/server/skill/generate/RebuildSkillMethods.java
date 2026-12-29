/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.ingress.E2AExecutors;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.agent.SilentAgentRun;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillStore;
import com.openjiuwen.service.server.skill.SkillVersions;

import com.fasterxml.jackson.databind.node.TextNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/**
 * Rebuilds a skill with the experience collected for it: a silent agent run rewrites it in the background.
 *
 * @since 2026-12-28
 */
public final class RebuildSkillMethods implements SkillMethods, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RebuildSkillMethods.class);
    private static final String REBUILD = "skills.rebuild";
    private static final String STATUS = "skills.rebuild_status";
    private static final Set<String> METHODS = Set.of(REBUILD, STATUS);
    private static final int THREADS = 4;
    private static final int MAX_WAITING = 16;
    private static final String NAME = "name";
    private static final String VERSION = "version";

    private final SilentAgentRun agent;
    private final RebuildJobs jobs;
    private final RebuildRuns runs;

    /**
     * Creates the group.
     *
     * @param agent runs the agent without a conversation
     */
    public RebuildSkillMethods(SilentAgentRun agent) {
        this(agent, Clock.systemUTC(), E2AExecutors.fixedPool("skill-rebuild-", THREADS, MAX_WAITING));
    }

    /**
     * Creates the group from its parts.
     *
     * @param agent runs the agent without a conversation
     * @param clock time of heartbeats and archives
     * @param executor runs the rebuilds, shut down with the group
     */
    RebuildSkillMethods(SilentAgentRun agent, Clock clock, ExecutorService executor) {
        this.agent = agent;
        this.jobs = new RebuildJobs(clock);
        this.runs = new RebuildRuns(jobs, clock, executor);
    }

    @Override
    public Set<String> methods() {
        return METHODS;
    }

    @Override
    public HandlerResult answer(E2ARequestContext request, SkillStore store) throws IOException {
        // The gateway may not know the status method; the WebUI then sends the identifier to the other one.
        boolean isStatus = STATUS.equals(request.method()) || !text(request, "rebuild_id").isEmpty();
        return isStatus ? HandlerResult.ok(status(request, store)) : rebuild(request, store);
    }

    private Map<String, Object> status(E2ARequestContext request, SkillStore store) {
        String id = text(request, "rebuild_id");
        return jobs.find(id, directoryOf(store, text(request, NAME)), store.searchDirectories())
                .map(RebuildJob::describe).orElseGet(() -> RebuildJob.unknown(id));
    }

    private static Optional<Path> directoryOf(SkillStore store, String name) {
        try {
            return name.isEmpty() ? Optional.empty() : Optional.of(store.directoryOf(name));
        } catch (SkillPackageException error) {
            log.debug("The status of a rebuild was asked for an unknown skill, code={}", error.code());
            return Optional.empty();
        }
    }

    private HandlerResult rebuild(E2ARequestContext request, SkillStore store) {
        String name = text(request, NAME);
        requireVersion(request);
        if (name.isEmpty()) {
            throw invalid("缺少参数: name");
        }
        Map<String, Object> skill = store.get(name, "");
        Path directory = store.directoryOf(name);
        Optional<RebuildJob> active = jobs.active(directory);
        if (active.isPresent()) {
            return HandlerResult.ok(active.get().accepted());
        }
        if ("skillpack".equals(skill.get("skill_type"))) {
            // Answered here, because the text of an exception with this code speaks of an import.
            String message = "SkillPack 暂不支持 " + REBUILD + ": " + name;
            return HandlerResult.fail("SKILL_OPERATION_UNSUPPORTED", message, Map.of("message", message));
        }
        requireChangeable(skill, name);
        try {
            return HandlerResult.ok(start(request, store, skill, versionOf(request)).accepted());
        } catch (IOException error) {
            log.warn("A skill cannot be prepared for its rebuild, skill={}", name, error);
            throw RebuildJob.failure("rebuild 失败: 技能文件无法读取或写入");
        }
    }

    private static void requireVersion(E2ARequestContext request) {
        if (!request.params().containsKey(VERSION)) {
            throw invalid("缺少参数: version（本地无版本 Skill 请显式传 null）");
        }
        if (request.params().get(VERSION) != null && versionOf(request).isEmpty()) {
            throw invalid("version 为空时请传 null");
        }
    }

    private static String versionOf(E2ARequestContext request) {
        Object value = request.params().get(VERSION);
        return value == null ? "" : value.toString().strip();
    }

    /**
     * {@link SkillStore#install} would refuse these as well, but only after the agent has worked for minutes.
     *
     * @param skill description of the skill as {@link SkillStore#get} returns it
     * @param name name of the skill for the message
     */
    private static void requireChangeable(Map<String, Object> skill, String name) {
        if ("builtin".equals(skill.get("source_type"))) {
            throw new SkillPackageException("SKILL_BUILTIN_READ_ONLY", "内置 Skill 不可 rebuild: " + name, null, null);
        }
        if ("prebuilt".equals(skill.get("source_type"))) {
            throw new SkillPackageException("SKILL_NAME_CONFLICT", "A prebuilt skill cannot be replaced: " + name,
                    "skills.errors.prebuiltReadOnly", Map.of(NAME, name));
        }
        if (!Boolean.TRUE.equals(skill.get("removable"))) {
            throw new SkillPackageException("SKILL_NOT_MANAGED", "手工复制的 Skill 不可 rebuild: " + name, null, null);
        }
    }

    private RebuildJob start(E2ARequestContext request, SkillStore store, Map<String, Object> skill, String version)
            throws IOException {
        String name = text(request, NAME);
        Path directory = store.directoryOf(name);
        String state = SkillVersions.checksum(directory);
        RebuildExperience experience = RebuildExperience.read(directory);
        if (version.isEmpty() && SkillVersions.of(directory).current().isPresent()) {
            throw RebuildJob.failure("该 Skill 已有产品版本，请传入 version；本地无版本时才传 null");
        }
        RebuildWorkspace workspace = RebuildWorkspace.prepare(directory, version, state, experience);
        SilentAgentRun.Task task = taskOf(request, store, skill, experience, workspace.draft());
        RebuildJob job = new RebuildJob(UUID.randomUUID().toString().replace("-", ""), name, directory,
                RebuildJob.RUNNING, "", "", "");
        return runs.start(job, workspace, store, () -> agent.run(request, task));
    }

    private SilentAgentRun.Task taskOf(E2ARequestContext request, SkillStore store, Map<String, Object> skill,
            RebuildExperience experience, Path draft) {
        boolean isSwarmSkill = "swarm_skill".equals(skill.get("skill_type"));
        String creator = isSwarmSkill ? "swarmskill-creator" : "skill-creator";
        // The Python kernel ships the creator skills into the shared directory; a Java installation may lack them.
        boolean hasCreator = store.names().contains(creator) && !store.disabledNames().contains(creator);
        String intent = text(request, "user_intent");
        String prompt = "Please perform skill evolution operation `evolve_rebuild` for subject {\"kind\": \""
                + (isSwarmSkill ? "swarm-skill" : "skill") + "\", \"name\": "
                + TextNode.valueOf(text(request, NAME)) + "}.\n"
                + "Intent: " + (intent.isEmpty() ? "Rebuild the skill using the deterministic context." : intent) + "\n"
                + "Min score threshold: " + RebuildExperience.MIN_SCORE + "\n"
                + "Old version has been archived. Create the rebuilt skill body from the deterministic context below.\n"
                + experience.describe() + "\n"
                + (hasCreator ? "Use " + creator + " for the rebuild.\n" : "")
                + "A working copy of the skill is in the directory " + draft + ". Change files only there: it takes "
                + "the place of the installed skill when you have finished. Rewrite its SKILL.md with the experience "
                + "worked in and keep the front matter with its name.\n"
                + "Its evolutions.json holds all records. Read it only for overflow records that are not already "
                + "inlined, and do not change it.\n"
                + "Finish the work without asking questions.";
        return new SilentAgentRun.Task(prompt, hasCreator ? List.of(creator) : List.of(), List.of(draft));
    }

    private static SkillPackageException invalid(String message) {
        return new SkillPackageException(E2AConstants.CODE_BAD_REQUEST, message, null, null);
    }

    private static String text(E2ARequestContext request, String key) {
        return request.params().get(key) instanceof String value ? value.strip() : "";
    }

    /**
     * Ends the running rebuilds. Their skills stay as they were.
     */
    @Override
    public void close() {
        runs.close();
    }
}
