/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillManifest;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.skill.FileTrees;
import com.openjiuwen.service.server.skill.SkillInstall;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.ZipException;

/**
 * Installs a skill of the hub.
 *
 * <p>An installed skill is never replaced, whatever {@code force} says: the user deletes it first. Failures have two
 * forms, as in Python. A decision, for example a name conflict, is an RPC error with a code. A technical failure is a
 * successful answer with {@code success: false}.
 *
 * @since 2026-12-28
 */
final class HubInstaller {
    private static final Logger log = LoggerFactory.getLogger(HubInstaller.class);
    private static final String SOURCE = "teamskillshub";
    private static final String KEY_FAILED = "skills.teamskillshub.errors.installFailed";
    private static final String CODE_FAILED = "SKILLHUB_INSTALL_FAILED";
    private static final String CODE_CONFLICT = "SKILL_NAME_CONFLICT";
    private static final String CODE_UNSUPPORTED = "SKILL_OPERATION_UNSUPPORTED";
    private static final String NO_SKILL_PACKS = "SkillPack 安装尚未启用";
    private static final String SKILL_PACK = "skillpack";
    private static final String ASSET_ID = "asset_id";
    private static final String VERSION = "version";
    private static final String DISPLAY_NAME = "display_name";

    private final HubApi hub;

    /**
     * Creates the installer.
     *
     * @param hub the configured hub
     */
    HubInstaller(HubApi hub) {
        this.hub = hub;
    }

    /**
     * Answers {@code skills.teamskillshub.install}.
     *
     * @param params parameters of the request
     * @param store the skills of the user
     * @return the answer
     * @throws SkillPackageException when the package breaks a rule for skills or its name belongs to a builtin skill
     */
    HandlerResult install(Map<String, Object> params, SkillStore store) {
        String assetId = HubValues.text(params, ASSET_ID);
        if (assetId.isEmpty()) {
            return HandlerResult.ok(HubValues.failure("缺少参数: asset_id", null, null));
        }
        if (!HubValues.text(params, "plan_id").isEmpty()) {
            return HandlerResult.ok(HubValues.failure("SkillPack 安装需要用户确认且功能已启用", null, null));
        }
        if (!HubValues.text(params, "output").isEmpty()) {
            // Python writes to any directory the request names, which would leave the directories of the tenant.
            return refused(CODE_UNSUPPORTED, "不支持自定义安装目录: output");
        }
        String version = HubValues.text(params, VERSION);
        Optional<Path> installed = HubVersionArchive.find(store.searchDirectories(), assetId)
                .filter(skill -> !isSkillPack(skill));
        if (installed.isPresent() && version.equals(versionOf(installed.get()))) {
            return present(installed.get(), assetId);
        }
        try {
            HubApi market = hub.at(HubValues.text(params, "market_url"));
            Map<String, Object> artifact = market.get("/api/v1/artifacts/" + HubValues.segment(assetId),
                    version.isEmpty() ? Map.of("is_cli_download", "true")
                            : Map.of(VERSION, version, "is_cli_download", "true"));
            if (installed.isPresent()) {
                return keep(installed.get(), assetId, HubValues.text(artifact, VERSION));
            }
            Path directory = Files.createTempDirectory("hub-skill-");
            try {
                return install(params, store, new Package(market, assetId, artifact, directory));
            } finally {
                FileTrees.delete(directory);
            }
        } catch (HubFailure failure) {
            log.warn("A hub skill was not installed, code={} status={}", failure.code(), failure.status());
            return failed(failure.getMessage());
        } catch (ZipException error) {
            log.warn("The package of a hub skill is no zip archive", error);
            return failed("下载内容不是有效 ZIP 文件");
        } catch (IOException error) {
            log.warn("A hub skill was not installed", error);
            return failed("安装包读写失败");
        }
    }

    /**
     * Compares the versions only: the installed skill may have another name than the asset has now.
     *
     * @param skill directory of the installed skill
     * @param assetId the asset it was installed from
     * @param marketVersion version the hub offers, empty when the hub does not name it
     * @return success when both versions are equal, else the refusal to replace the skill
     */
    private static HandlerResult keep(Path skill, String assetId, String marketVersion) {
        String version = versionOf(skill);
        if (version.equals(marketVersion)) {
            return present(skill, assetId);
        }
        return refused(CODE_CONFLICT, "本地已安装 Skill: " + skill.getFileName() + "（本地版本 v" + version + "，"
                + (marketVersion.isEmpty() ? "市场版本未知" : "市场版本 v" + marketVersion) + "），请先卸载后重新安装以升级");
    }

    private HandlerResult install(Map<String, Object> params, SkillStore store, Package source) throws IOException {
        String address = HubValues.text(source.artifact(), "download_url");
        if (address.isEmpty()) {
            return refused(CODE_FAILED, "marketplace 未返回 download_url");
        }
        String checksum = HubValues.text(source.artifact(), "checksum_sha256");
        Path archive = source.hub().download(address, checksum, source.directory());
        if (SKILL_PACK.equals(source.artifact().get("plugin_type")) || HubPackage.isSkillPack(archive)) {
            return refused(CODE_UNSUPPORTED, NO_SKILL_PACKS);
        }
        Path skill;
        try {
            skill = SkillPackages.unpack(archive, Files.createDirectory(source.directory().resolve("package")));
        } catch (SkillPackageException error) {
            return unusable(error);
        }
        if (Files.exists(skill.resolve("skillpack.lock.json")) || isSkillPack(skill)) {
            return refused(CODE_UNSUPPORTED, NO_SKILL_PACKS);
        }
        if (SKILL_PACK.equals(params.get("expected_skill_type"))) {
            return HandlerResult.ok(HubValues.failure("技能包校验失败，请重新下载并检查成员状态。",
                    "skillPackInstall.validationFailed", "SKILLPACK_VALIDATION_FAILED"));
        }
        SkillManifest manifest = SkillPackages.readManifest(skill);
        String version = HubValues.text(source.artifact(), VERSION);
        if (version.isEmpty()) {
            version = HubValues.text(manifest.frontMatter(), VERSION);
        }
        if (version.isEmpty()) {
            return refused(CODE_FAILED, "marketplace 未返回可用版本号");
        }
        HubVersionArchive origin = new HubVersionArchive(source.assetId(), version);
        origin.write(skill, source.directory().resolve("copy"), source.hub().baseUrl(), checksum);
        return commit(store, skill, manifest.name(), origin, HubValues.text(params, DISPLAY_NAME));
    }

    private static HandlerResult commit(SkillStore store, Path skill, String name, HubVersionArchive origin,
            String displayName) {
        String shown = displayName.isEmpty() ? name : displayName;
        String now = HubVersionArchive.now();
        Map<String, Object> local = Map.of(DISPLAY_NAME, shown, "origin", SOURCE + ":" + origin.assetId(), "source",
                SOURCE, "installed_at", now);
        Map<String, Object> installation = Map.of(DISPLAY_NAME, shown, "marketplace", SOURCE, "commit", "", "source",
                SOURCE, "installed_at", now, "enabled", true);
        Map<String, Object> installed;
        try {
            installed = store.install(new SkillInstall(skill, archive -> true, local, installation, null, false,
                    CODE_CONFLICT));
        } catch (SkillPackageException error) {
            if (CODE_CONFLICT.equals(error.code()) || "SKILL_BUILTIN_READ_ONLY".equals(error.code())) {
                log.info("A hub skill was not installed because its name is taken, skill={}", name);
                return conflict(store, name, origin);
            }
            throw error;
        }
        log.info("Hub skill installed, skill={} version={}", name, HubValues.segment(origin.version()));
        return HandlerResult.ok(Map.of("success", true, "skill", describe(installed.get("name").toString(), shown,
                origin.assetId(), installed.get("workspace_path").toString())));
    }

    /**
     * Asked after the refusal, so the answer is right also when another request installed the skill meanwhile.
     *
     * @param store the skills of the user
     * @param name name the refused package declares
     * @param wanted asset and version of the refused package
     * @return success when the same version of the same asset is installed, else the name conflict
     */
    private static HandlerResult conflict(SkillStore store, String name, HubVersionArchive wanted) {
        Path skill;
        try {
            skill = store.directoryOf(name);
        } catch (SkillPackageException ignored) {
            // The directory exists but holds no skill.
            return refused(CODE_CONFLICT, "本地已存在同名 Skill: " + name);
        }
        Optional<HubVersionArchive> found = HubVersionArchive.read(skill)
                .filter(archive -> archive.assetId().equals(wanted.assetId()));
        if (found.isEmpty()) {
            return refused(CODE_CONFLICT, "本地已存在同名 Skill: " + name);
        }
        return found.get().equals(wanted) ? present(skill, wanted.assetId())
                : refused(CODE_CONFLICT, "本地已安装同名 Skill: " + name + "（本地版本 v" + found.get().version()
                        + "，市场版本 v" + wanted.version() + "），请先卸载后重新安装以升级");
    }

    /**
     * Python reports a damaged archive and an unsafe path as technical failures, a broken limit as a decision.
     *
     * @param error reason why the package was not unpacked
     * @return the answer for the user; any other reason, such as a broken limit, is thrown again
     */
    private static HandlerResult unusable(SkillPackageException error) {
        String key = Objects.requireNonNullElse(error.detailKey(), "");
        if (key.endsWith(".uploadMissingSkillMd")) {
            return refused(error.code(), "下载内容不完整，未找到 SKILL.md");
        }
        if (key.endsWith(".uploadUnpackFailed")) {
            log.warn("The package of a hub skill cannot be used", error);
            return failed(error.getMessage());
        }
        if (key.endsWith(".uploadUnsafePath") && error.detailParams().isEmpty()) {
            log.warn("The package of a hub skill has an unsafe path", error);
            return failed("ZIP 包含非法路径");
        }
        throw error;
    }

    private static boolean isSkillPack(Path skill) {
        try {
            SkillPackages.readManifest(skill);
            return false;
        } catch (SkillPackageException error) {
            return CODE_UNSUPPORTED.equals(error.code());
        }
    }

    private static String versionOf(Path skill) {
        return HubVersionArchive.read(skill).map(HubVersionArchive::version).orElse("");
    }

    /**
     * The answer for a skill that is installed already has no display name, as in Python.
     *
     * @param skill directory of the installed skill
     * @param assetId the asset it was installed from
     * @return a successful answer that describes the installed skill
     */
    private static HandlerResult present(Path skill, String assetId) {
        return HandlerResult.ok(Map.of("success", true, "skill", describe(skill.getFileName().toString(), null,
                assetId, skill.toAbsolutePath().toString())));
    }

    private static Map<String, Object> describe(String name, String displayName, String assetId, String path) {
        Map<String, Object> skill = new LinkedHashMap<>();
        skill.put("name", name);
        if (displayName != null) {
            skill.put(DISPLAY_NAME, displayName);
        }
        skill.put("source", SOURCE);
        skill.put(ASSET_ID, assetId);
        skill.put("path", path);
        return skill;
    }

    private static HandlerResult failed(String detail) {
        return HandlerResult.ok(HubValues.failure(detail, KEY_FAILED, CODE_FAILED));
    }

    private static HandlerResult refused(String code, String message) {
        return HandlerResult.fail(code, message, Map.of("message", message));
    }

    /**
     * One package on its way from the hub to the user.
     *
     * @param hub the hub that has it
     * @param assetId its asset
     * @param artifact what the hub says about it
     * @param directory temporary directory for this installation
     */
    private record Package(HubApi hub, String assetId, Map<String, Object> artifact, Path directory) {
    }
}
