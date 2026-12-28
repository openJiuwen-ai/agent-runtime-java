/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import java.util.Map;

/**
 * Texts of failed {@code skills.*} calls, word for word as the Python kernel returns them.
 *
 * <p>The WebUI translates a failure by its {@code detail_key} and falls back to these texts. The exceptions themselves
 * carry an English text, which the model sees when {@code package_skill} refuses a package.
 *
 * <p>Source: {@code jiuwenswarm/server/runtime/skill/skill_manager.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @since 2026-12-28
 */
public final class SkillMessages {

    private static final String PREFIX = "skills.errors.";
    private static final long MAX_PACKED_BYTES = 50L * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;

    /** Refusal to delete a skill that comes with the product. */
    static final String BUILTIN_NOT_REMOVABLE = "内置技能不允许删除";

    /** Refusal to delete a skill the administrator installed. */
    static final String PREBUILT_NOT_REMOVABLE = "企业预置技能由管理员统一管理，不允许卸载。";

    /** A download token that is forged, expired or issued for another session. */
    static final String INVALID_TOKEN = "download_token 无效、已过期或会话不匹配";

    /** A valid download token of a file that is no skill package. */
    static final String TOKEN_OF_NO_PACKAGE = "令牌文件不是可识别的 .skill 或 Skill zip 包";

    private SkillMessages() {
    }

    /**
     * Returns the text for an unknown skill.
     *
     * @param name requested name
     * @return the text
     */
    static String notFound(String name) {
        return "未找到 skill: " + name;
    }

    /**
     * Returns the text of a failure.
     *
     * @param error the failure
     * @return the text of the Python kernel, or that of the exception when Python has no such failure
     */
    public static String of(SkillPackageException error) {
        if (error.detailKey() == null) {
            return "SKILL_OPERATION_UNSUPPORTED".equals(error.code()) ? "暂不支持导入 SkillPack" : error.getMessage();
        }
        Map<String, Object> params = error.detailParams();
        String key = error.detailKey().startsWith(PREFIX) ? error.detailKey().substring(PREFIX.length())
                : error.detailKey();
        return switch (key) {
            case "uploadMissingPath" -> "缺少上传文件路径";
            case "uploadFileMissing" -> "上传文件不存在: " + params.get("path");
            case "uploadMustBeFile" -> "上传内容不是文件";
            case "uploadSkillZipRejected", "uploadZipOnly" -> "仅接受 .zip 文件";
            case "uploadUnpackFailed" -> "不是有效的 Skill zip/.skill 包";
            case "uploadMissingSkillMd" -> "包内未找到 SKILL.md，不是有效 Skill 包";
            case "uploadUnsafePath" -> switch (String.valueOf(params.get("reason"))) {
                case "file_name" -> "ZIP 包含非法文件名";
                case "place" -> "上传文件不在临时上传目录内";
                default -> "ZIP 包含非法路径";
            };
            case "skillPackageTooLarge" -> "上传包超过限制（" + MAX_PACKED_BYTES + " 字节）";
            case "uploadZipDepthExceeded" -> "ZIP 目录深度超过限制（" + params.get("limit") + "）";
            case "uploadZipFileCountExceeded" -> "ZIP 文件数量超过限制（" + params.get("limit") + "）";
            case "skillPackageSingleFileTooLarge", "skillPackageSingleFileTooLargeStreaming" ->
                    "ZIP 单文件超过限制（" + MAX_FILE_BYTES + " 字节）";
            case "skillPackageUncompressedTooLarge" -> "ZIP 解包总大小超过限制（" + MAX_TOTAL_BYTES + " 字节）";
            case "reservedArchivePath" -> "Skill 包不得包含根级 .archive/";
            case "frontmatterMissingHeader" -> "SKILL.md 开头必须是 --- frontmatter（仅允许前置空行）";
            case "frontmatterInvalidYaml" -> "SKILL.md frontmatter YAML 无效";
            case "frontmatterNotObject" -> "SKILL.md frontmatter 必须是 YAML 对象";
            case "invalidMetadataName" -> "SKILL.md YAML 须明确包含非空字符串 name";
            case "invalidMetadataDescription" -> "SKILL.md YAML 须明确包含非空字符串 description";
            case "builtinCapability" -> "技能 " + params.get("name") + " 是内置总目录，不可覆盖";
            case "builtinReadOnly" -> "内置 Skill 不可覆盖: " + params.get("name");
            case "prebuiltReadOnly" -> "skill `" + params.get("name") + "` is prebuilt and cannot be overwritten";
            case "importOverwriteRequired" -> "skill " + params.get("name") + " 已存在，需确认覆盖";
            default -> error.getMessage();
        };
    }
}
