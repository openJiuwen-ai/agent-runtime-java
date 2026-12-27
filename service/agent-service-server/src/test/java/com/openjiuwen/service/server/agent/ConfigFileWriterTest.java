/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers the line-level edit of {@code models.defaults} in {@code config.yaml}: lines outside the sequence
 * stay as they are, comments inside it survive every kind of edit, values are quoted only when YAML needs
 * it, and files that cannot be edited safely are refused without being touched. The sample text is the
 * {@code models} section of the default {@code config.yaml}, with the lines that follow it.
 *
 * @since 2026-12-21
 */
class ConfigFileWriterTest {
    /** The "defaults:" line, 0-based, in {@link #SAMPLE}. */
    private static final int DEFAULTS_LINE = 7;

    /** The first line after the defaults sequence, 0-based, in {@link #SAMPLE}. */
    private static final int SEQUENCE_END = 46;

    private static final String SAMPLE = ""
        + "multimodal: null\n"
        + "\n"
        + "models:\n"
        + "  # 单 Agent 的全局流式超时（秒），适用于所有未单独配置的模型；模型单独配置优先。\n"
        + "  # null 关闭对应超时；Team 模型组使用下方独立的 group_stream_* 配置。\n"
        + "  stream_first_chunk_timeout: 300\n"
        + "  stream_idle_timeout: 180\n"
        + "  defaults:\n"
        + "    - model_id: mdl_default_primary\n"
        + "      model_client_config:\n"
        + "        api_base: ${API_BASE}\n"
        + "        # api_key 支持三种写法：明文、${VAR}（环境变量）、exec: 引用式声明（详见\n"
        + "        # docs/配置信息.md「引用式密钥声明」）。\n"
        + "        api_key: ${API_KEY}\n"
        + "        model_name: ${MODEL_NAME}\n"
        + "        client_provider: ${MODEL_PROVIDER}\n"
        + "        # vendor_key：供应商方言标识，对应 .env 的 VENDOR_KEY；只有特定网关需要\n"
        + "        # （例如 OpenCode Go 填 opencode-go），一般留空即\"不声明\"。\n"
        + "        vendor_key: ${VENDOR_KEY:-}\n"
        + "        # HTTP 请求超时（秒）。需严格 > stream_first_chunk_timeout\n"
        + "        timeout: 360\n"
        + "        verify_ssl: true\n"
        + "        custom_headers: {}\n"
        + "        # 该模型是否接受图片输入（原生多模态）。可选键，默认不填。\n"
        + "        #   true： 直接按「支持」处理。\n"
        + "        #   false：不向该模型发送原生图片输入。\n"
        + "        # 优先级：supports_vision > react.enable_read_image_multimodal > 探测缓存。\n"
        + "        # 这里写成注释而非实体键：不填即「未声明」，填 null 同理。\n"
        + "        # supports_vision: false\n"
        + "      model_config_obj: {}\n"
        + "        # 模型支持的上下文总长度（tokens）。每个模型条目均可配。\n"
        + "        # 经 _build_model_from_entry 放进 core 的 ModelRequestConfig。\n"
        + "        # 未显式填写时，JiuwenSwarm 使用固定的 256K 上下文默认值。\n"
        + "        # 如需覆盖默认值，可在 model_config_obj 下配置 context_window。\n"
        + "      is_default: true\n"
        + "    # OpenCode Go（可选，默认不启用）：client_provider 固定 OpenAI，\n"
        + "    # vendor_key 标识供应商方言；api_base 必填且无默认地址，模型名手填。\n"
        + "    # - model_client_config:\n"
        + "    #     api_base: https://opencode.ai/zen/go/v1\n"
        + "    #     api_key: ${OPENCODE_GO_API_KEY}\n"
        + "    #     model_name: <model-name>\n"
        + "    #     client_provider: OpenAI\n"
        + "    #     vendor_key: opencode-go\n"
        + "    #   model_config_obj: {}\n"
        + "  # 备份模型条目，与 defaults 同构、同等可选可切换，但 is_default 恒为 false，\n"
        + "  # 绝不抢启动主对话默认；前端置灰只读展示。get_agentos_models 读取本字段。\n"
        + "  agentos:\n"
        + "  video:\n"
        + "      model_client_config:\n"
        + "        api_base: ${VIDEO_API_BASE}\n"
        + "        model_name: ${VIDEO_MODEL_NAME}\n"
        + "        client_provider: ${VIDEO_PROVIDER}\n"
        + "        timeout: 1800\n"
        + "        verify_ssl: true\n"
        + "      model_config_obj: {}\n"
        + "\n"
        + "preferred_language: zh\n";

    @TempDir
    Path directory;

    // ---------------------------------------------------------------- edits that leave other lines alone

    @Test
    void rewriteWithoutChangesReturnsTheSameText() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            unchanged(0)));

        assertThat(result).isEqualTo(SAMPLE);
    }

    @Test
    void linesOutsideTheSequenceAreByteForByteTheSame() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, Map.of("api_key", "sk-new"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        String[] before = SAMPLE.split("\n", -1);
        String[] after = result.split("\n", -1);
        assertThat(after).hasSameSizeAs(before);
        assertThat(Arrays.copyOfRange(after, 0, DEFAULTS_LINE + 1))
            .containsExactly(Arrays.copyOfRange(before, 0, DEFAULTS_LINE + 1));
        assertThat(Arrays.copyOfRange(after, SEQUENCE_END, after.length))
            .containsExactly(Arrays.copyOfRange(before, SEQUENCE_END, before.length));
        assertThat(after[13]).isEqualTo("        api_key: sk-new");
    }

    @Test
    void untouchedFieldsKeepTheirCommentsAndPlaceholders() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, Map.of("model_name", "renamed"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        Map<String, Object> client = clientOf(result, 0);
        assertThat(client.get("model_name")).isEqualTo("renamed");
        assertThat(client.get("api_key")).isEqualTo("${API_KEY}");
        assertThat(client.get("api_base")).isEqualTo("${API_BASE}");
        assertThat(client.get("client_provider")).isEqualTo("${MODEL_PROVIDER}");
        assertThat(client.get("custom_headers")).isInstanceOf(Map.class);
        assertThat(entryOf(result, 0).get("model_id")).isEqualTo("mdl_default_primary");
        assertThat(result).contains("        # api_key 支持三种写法：明文、${VAR}（环境变量）、exec: 引用式声明（详见\n")
            .contains("        # supports_vision: false\n");
    }

    @Test
    void trailingCommentOnAnEditedLineIsKept() {
        String sample = SAMPLE.replace("        api_key: ${API_KEY}\n", "        api_key: ${API_KEY}   # the key\n");

        String result = ConfigFileWriter.rewrite(sample, List.of(
            edit(0, Map.of("api_key", "sk-comment"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        assertThat(result).contains("        api_key: sk-comment   # the key\n");
    }

    @Test
    void removingAFieldRemovesTheCommentsAboveItAtTheSameIndentation() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, remove("vendor_key"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        assertThat(result).doesNotContain("vendor_key: ${VENDOR_KEY:-}")
            .doesNotContain("# vendor_key：供应商方言标识")
            .doesNotContain("（例如 OpenCode Go 填 opencode-go）");
        // The comment block that is indented deeper than the key below it stays where it was.
        assertThat(result).contains("        # 该模型是否接受图片输入（原生多模态）。可选键，默认不填。\n")
            .contains("        # supports_vision: false\n      model_config_obj: {}\n");
        assertThat(clientOf(result, 0)).doesNotContainKey("vendor_key");
    }

    @Test
    void aMissingFieldGoesAfterTheLastDataLineOfItsMapping() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, Map.of("plan", "pro"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        assertThat(result).contains("        custom_headers: {}\n        plan: pro\n        # 该模型是否接受图片输入")
            .contains("      is_default: true\n");
        assertThat(clientOf(result, 0).get("plan")).isEqualTo("pro");
    }

    @Test
    void aliasIsAddedAfterIsDefault() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, Map.of(), Map.of(), Boolean.FALSE, "my-alias")));

        assertThat(result).contains("      is_default: false\n      alias: my-alias\n    # OpenCode Go");
        Map<String, Object> entry = entryOf(result, 0);
        assertThat(entry.get("alias")).isEqualTo("my-alias");
        assertThat(entry.get("is_default")).isEqualTo(false);
    }

    // ---------------------------------------------------------------- entries added, removed, reordered

    @Test
    void aNewEntryHasTheStructureOfTheReferenceImplementationAndTheIndentationOfItsNeighbour() {
        ConfigFileWriter.Entry fresh = newEntry("new-model", "sk-new", 128000);

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(unchanged(0), fresh));

        List<?> defaults = defaultsOf(result);
        assertThat(defaults).hasSize(2);
        Map<String, Object> client = clientOf(result, 1);
        assertThat(client).containsExactlyInAnyOrderEntriesOf(Map.of(
            "api_base", "https://api.example.com/v1",
            "api_key", "sk-new",
            "model_name", "new-model",
            "client_provider", "OpenAI",
            "timeout", 1800,
            "verify_ssl", false));
        Map<String, Object> request = requestOf(result, 1);
        assertThat(request).containsExactlyInAnyOrderEntriesOf(Map.of("context_window", 128000));
        Map<String, Object> entry = entryOf(result, 1);
        assertThat(entry.get("is_default")).isEqualTo(false);
        assertThat(entry.get("alias")).isEqualTo("alias-new");
        assertThat(result).contains("\n    - model_client_config:\n        api_base: https://api.example.com/v1\n")
            .contains("\n      model_config_obj:\n        context_window: 128000\n"
                    + "      is_default: false\n      alias: alias-new\n");
        // The comments that belong to no entry stay at the end of the sequence.
        assertThat(result).contains("      alias: alias-new\n    # OpenCode Go（可选，默认不启用）");
    }

    @Test
    void aNewEntryWithoutOptionalFieldsWritesBothMappings() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("model_name", "bare");
        ConfigFileWriter.Entry fresh = entry(null, client, null, Boolean.TRUE, null, ConfigFileWriter.UNCHANGED);

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(fresh));

        assertThat(result).contains("\n    - model_client_config:\n        model_name: bare\n"
                + "      model_config_obj: {}\n")
            .contains("      is_default: true\n");
        assertThat(result).doesNotContain("alias:");
        assertThat(defaultsOf(result)).hasSize(1);
        assertThat(entryOf(result, 0).get("model_config_obj")).isInstanceOf(Map.class);
    }

    @Test
    void aNewEntryWithAModelIdWritesItFirstAndMovesTheDash() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("model_name", "bare");
        ConfigFileWriter.Entry fresh = entry(null, client, null, Boolean.TRUE, null, "mdl_fresh");

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(fresh));

        assertThat(result).contains("\n    - model_id: mdl_fresh\n      model_client_config:\n"
                + "        model_name: bare\n")
            .contains("      is_default: true\n");
        assertThat(entryOf(result, 0)).containsEntry("model_id", "mdl_fresh")
                .containsEntry("model_client_config", Map.of("model_name", "bare"));
    }

    @Test
    void anEditedModelIdReplacesTheValueOnItsLineAndKeepsTheComment() {
        String sample = SAMPLE.replace("    - model_id: mdl_default_primary\n", "    - model_id: mdl_old # kept\n");
        ConfigFileWriter.Entry edit = entry(0, Map.of(), Map.of(), ConfigFileWriter.UNCHANGED,
                ConfigFileWriter.UNCHANGED, "mdl_new");

        String result = ConfigFileWriter.rewrite(sample, List.of(edit));

        assertThat(result).contains("    - model_id: mdl_new # kept\n").doesNotContain("mdl_old");
        // The line after the identifier still belongs to the same entry.
        assertThat(result).contains("    - model_id: mdl_new # kept\n      model_client_config:\n");
        assertThat(entryOf(result, 0)).containsEntry("model_id", "mdl_new");
    }

    @Test
    void aModelIdAddedToAnEntryGoesAfterItsLastDataLine() {
        // The sample entry's model_id is removed for this case, so the identifier is a missing field.
        String sample = SAMPLE.replace("    - model_id: mdl_default_primary\n      model_client_config:\n",
                "    - model_client_config:\n");
        ConfigFileWriter.Entry edit = entry(0, Map.of(), Map.of(), ConfigFileWriter.UNCHANGED,
                ConfigFileWriter.UNCHANGED, "mdl_added");

        String result = ConfigFileWriter.rewrite(sample, List.of(edit));

        assertThat(result).contains("      is_default: true\n      model_id: mdl_added\n");
        assertThat(entryOf(result, 0)).containsEntry("model_id", "mdl_added");
    }

    @Test
    void anUnchangedEntryKeepsItsModelIdAndDefaultLine() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(ConfigFileWriter.unchanged(0)));

        assertThat(result).isEqualTo(SAMPLE);
    }

    @Test
    void entriesAreWrittenInSubmittedOrder() {
        ConfigFileWriter.Entry fresh = newEntry("new-model", "sk-new", 128000);

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(fresh, unchanged(0)));

        assertThat(clientOf(result, 0).get("model_name")).isEqualTo("new-model");
        assertThat(clientOf(result, 1).get("model_name")).isEqualTo("${MODEL_NAME}");
        assertThat(result.indexOf("new-model")).isLessThan(result.indexOf("mdl_default_primary"));
    }

    @Test
    void removingAnEntryKeepsTheCommentsAboveTheNextOne() {
        String sample = SAMPLE.replace("    # OpenCode Go（可选，默认不启用）：client_provider 固定 OpenAI，\n",
            "    - model_client_config:\n        api_key: ${SECOND_KEY}\n        model_name: second\n"
                + "        client_provider: OpenAI\n      is_default: false\n      alias: second\n"
                + "    # describes the third entry\n    # OpenCode Go（可选，默认不启用）：client_provider 固定 OpenAI，\n");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("api_key", "${SECOND_KEY}");
        second.put("model_name", "second");
        second.put("client_provider", "OpenAI");
        ConfigFileWriter.Entry keepSecond = entry(1, second, Map.of(), Boolean.FALSE, "second",
            ConfigFileWriter.UNCHANGED);

        String result = ConfigFileWriter.rewrite(sample, List.of(keepSecond));

        List<?> defaults = defaultsOf(result);
        assertThat(defaults).hasSize(1);
        assertThat(clientOf(result, 0).get("model_name")).isEqualTo("second");
        assertThat(result).contains("      alias: second\n    # describes the third entry\n    # OpenCode Go")
            .doesNotContain("mdl_default_primary");
    }

    @Test
    void anEmptyListWritesDefaultsAsAnEmptySequenceAndKeepsTheTailComments() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of());

        assertThat(result).contains("  defaults: []\n    # OpenCode Go（可选，默认不启用）");
        Map<?, ?> root = new Yaml().load(result);
        Map<?, ?> models = (Map<?, ?>) root.get("models");
        assertThat(models.get("defaults")).isEqualTo(List.of());
        String[] before = SAMPLE.split("\n", -1);
        String[] after = result.split("\n", -1);
        // Only the entry lines are gone; the lines from agentos on are the same.
        int tailLength = before.length - SEQUENCE_END;
        assertThat(Arrays.copyOfRange(after, after.length - tailLength, after.length))
            .containsExactly(Arrays.copyOfRange(before, SEQUENCE_END, before.length));
    }

    // ---------------------------------------------------------------- flow-style mappings

    @Test
    void aFlowStyleMappingBecomesBlockStyleWithContextWindowFirst() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("temperature", 0.3);
        request.put("context_window", 131072);

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, Map.of(), request, Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        assertThat(result).contains("      model_config_obj:\n        context_window: 131072\n"
                + "        temperature: 0.3\n")
            .contains("        temperature: 0.3\n        # 模型支持的上下文总长度（tokens）。每个模型条目均可配。\n")
            .contains("        # 如需覆盖默认值，可在 model_config_obj 下配置 context_window。\n      is_default: true\n");
        Map<String, Object> written = requestOf(result, 0);
        assertThat(written.get("context_window")).isEqualTo(131072);
        assertThat(written.get("temperature")).isEqualTo(0.3);
    }

    @Test
    void aFlowStyleMappingRefusesAFieldOtherThanContextWindow() {
        assertThatThrownBy(() -> ConfigFileWriter.rewrite(SAMPLE, List.of(
            edit(0, Map.of(), Map.of("temperature", 0.3), Boolean.TRUE, ConfigFileWriter.UNCHANGED))))
            .isInstanceOf(ConfigWriteException.class)
            .hasMessageContaining("flow style");
    }

    @Test
    void aFlowStyleMappingRefusesContextWindowWhenNoDeeperCommentFollows() {
        String sample = SAMPLE.replace("      model_config_obj: {}\n        # 模型支持的上下文总长度（tokens）。每个模型条目均可配。\n"
            + "        # 经 _build_model_from_entry 放进 core 的 ModelRequestConfig。\n"
            + "        # 未显式填写时，JiuwenSwarm 使用固定的 256K 上下文默认值。\n"
            + "        # 如需覆盖默认值，可在 model_config_obj 下配置 context_window。\n",
            "      model_config_obj: {}\n");

        assertThatThrownBy(() -> ConfigFileWriter.rewrite(sample, List.of(
            edit(0, Map.of(), Map.of("context_window", 1000), Boolean.TRUE, ConfigFileWriter.UNCHANGED))))
            .isInstanceOf(ConfigWriteException.class)
            .hasMessageContaining("flow style");
    }

    @Test
    void removingAFieldFromABlockStyleMappingKeepsTheOthers() {
        String sample = SAMPLE.replace("      model_config_obj: {}\n",
            "      model_config_obj:\n        context_window: 100000\n        temperature: 0.7\n");
        Map<String, Object> request = new HashMap<>();
        request.put("temperature", null);
        request.put("context_window", ConfigFileWriter.UNCHANGED);

        String result = ConfigFileWriter.rewrite(sample, List.of(
            edit(0, Map.of(), request, Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        Map<String, Object> written = requestOf(result, 0);
        assertThat(written).containsOnlyKeys("context_window").containsEntry("context_window", 100000);
    }

    // ---------------------------------------------------------------- files without models or defaults

    @Test
    void aFileWithoutADefaultsKeyGetsOneInsideModels() {
        String sample = "preferred_language: zh\nmodels:\n  stream_idle_timeout: 180\nagentos:\n";

        String result = ConfigFileWriter.rewrite(sample, List.of(newEntry("new-model", "sk-new", 128000)));

        assertThat(result).startsWith("preferred_language: zh\nmodels:\n  stream_idle_timeout: 180\n"
                + "  defaults:\n    - model_client_config:\n")
            .endsWith("\nagentos:\n");
        assertThat(defaultsOf(result)).hasSize(1);
    }

    @Test
    void aFileWithoutAModelsKeyGetsOneAtTheEnd() {
        String sample = "preferred_language: zh\nlogging:\n  level: INFO\n";

        String result = ConfigFileWriter.rewrite(sample, List.of(newEntry("new-model", "sk-new", 128000)));

        assertThat(result).startsWith(sample).contains("\nmodels:\n  defaults:\n    - model_client_config:\n")
                .endsWith("\n");
        assertThat(defaultsOf(result)).hasSize(1);
    }

    @Test
    void anEmptyFileAndAFileOfCommentsOnlyGetAModelsBlock() {
        ConfigFileWriter.Entry fresh = newEntry("new-model", "sk-new", 128000);

        String fromEmpty = ConfigFileWriter.rewrite("", List.of(fresh));
        String fromComments = ConfigFileWriter.rewrite("# hello\n# world\n", List.of(fresh));

        assertThat(fromEmpty).startsWith("models:\n  defaults:\n");
        assertThat(fromComments).startsWith("# hello\n# world\n\nmodels:\n  defaults:\n");
        assertThat(defaultsOf(fromEmpty)).hasSize(1);
        assertThat(defaultsOf(fromComments)).hasSize(1);
    }

    @Test
    void aModelsKeyInFlowStyleWithoutDefaultsIsRefused() {
        assertThatThrownBy(() -> ConfigFileWriter.rewrite("models: {}\n", List.of(newEntry("m", "k", 1))))
            .isInstanceOf(ConfigWriteException.class)
            .hasMessageContaining("flow style");
    }

    // ---------------------------------------------------------------- refusals leave the file alone

    @Test
    void invalidYamlIsRefused() {
        assertRefused("models:\n  defaults: [\n", "not valid YAML");
    }

    @Test
    void aRootThatIsNotAMappingIsRefused() {
        assertRefused("- a\n- b\n", "not a YAML mapping");
    }

    @Test
    void aModelsValueThatIsNotAMappingIsRefused() {
        assertRefused("models: 5\n", "models must be a mapping");
    }

    @Test
    void aDefaultsValueThatIsNotASequenceIsRefused() {
        assertRefused("models:\n  defaults: x\n", "must be a sequence");
    }

    @Test
    void aFlowStyleDefaultsSequenceIsRefused() {
        assertRefused("models:\n  defaults: []\n", "flow style");
    }

    @Test
    void anEntryThatIsNotAMappingIsRefused() {
        assertRefused("models:\n  defaults:\n    - scalar\n", "must be a mapping");
    }

    @Test
    void anAnchorIsRefused() {
        assertRefused("models:\n  defaults:\n    - &e\n      model_client_config:\n"
                + "        api_key: x\n      is_default: true\n",
            "anchors");
    }

    @Test
    void aDuplicateKeyIsRefused() {
        assertRefused("models:\n  defaults:\n    - is_default: true\n      is_default: false\n", "duplicate key");
    }

    @Test
    void aRefusedRewriteLeavesTheFileUntouched() throws IOException {
        Path file = write("models:\n  defaults: [\n");
        byte[] before = Files.readAllBytes(file);

        assertThatThrownBy(() -> ConfigFileWriter.replace(file, List.of(unchanged(0))))
            .isInstanceOf(ConfigWriteException.class);

        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(temporaryFiles()).isEmpty();
    }

    // ---------------------------------------------------------------- quoting

    @Test
    void valuesAreQuotedOnlyWhenYamlWouldReadThemDifferently() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_base", "https://api.example.com/v1");
        client.put("api_key", "${API_KEY}");
        client.put("model_name", "deepseek-chat");
        ConfigFileWriter.Entry plain = edit(0, client, Map.of(), Boolean.TRUE, "my-alias");

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(plain));

        assertThat(result).contains("        api_base: https://api.example.com/v1\n")
            .contains("        api_key: ${API_KEY}\n")
            .contains("        model_name: deepseek-chat\n")
            .contains("      alias: my-alias\n");
    }

    @Test
    void valuesYamlWouldReadAsAnotherTypeAreSingleQuoted() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("model_name", "on");
        client.put("api_base", "007");
        client.put("api_key", "1.5");
        ConfigFileWriter.Entry tricky = edit(0, client, Map.of(), Boolean.TRUE, "2026-12-21");

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(tricky));

        assertThat(result).contains("        api_base: '007'\n").contains("        api_key: '1.5'\n")
            .contains("        model_name: 'on'\n").contains("      alias: '2026-12-21'\n");
        Map<String, Object> written = clientOf(result, 0);
        assertThat(written.get("api_base")).isEqualTo("007");
        assertThat(written.get("api_key")).isEqualTo("1.5");
        assertThat(written.get("model_name")).isEqualTo("on");
        assertThat(entryOf(result, 0).get("alias")).isEqualTo("2026-12-21");
    }

    @Test
    void valuesWithACommentMarkerOrASpaceAreQuoted() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_key", "sk: x #y");
        client.put("api_base", " leading");
        client.put("model_name", "trailing ");
        ConfigFileWriter.Entry tricky = edit(0, client, Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED);

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(tricky));

        Map<String, Object> written = clientOf(result, 0);
        assertThat(written.get("api_key")).isEqualTo("sk: x #y");
        assertThat(written.get("api_base")).isEqualTo(" leading");
        assertThat(written.get("model_name")).isEqualTo("trailing ");
        assertThat(result).contains("api_key: 'sk: x #y'\n").contains("api_base: ' leading'\n")
            .contains("model_name: 'trailing '\n");
    }

    @Test
    void aQuoteInsideAValueIsDoubled() {
        Map<String, Object> client = new LinkedHashMap<>();
        // The value needs quotes because of the leading space; the quote inside it is doubled.
        client.put("model_name", " it's");
        ConfigFileWriter.Entry tricky = edit(0, client, Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED);

        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(tricky));

        assertThat(result).contains("model_name: ' it''s'\n");
        assertThat(clientOf(result, 0).get("model_name")).isEqualTo(" it's");
    }

    @Test
    void aNewEntryKeepsTheTypeOfNumbersAndBooleans() {
        String result = ConfigFileWriter.rewrite(SAMPLE, List.of(newEntry("new-model", "sk-new", 128000)));

        Map<String, Object> client = clientOf(result, 0);
        assertThat(client.get("timeout")).isInstanceOf(Integer.class).isEqualTo(1800);
        assertThat(client.get("verify_ssl")).isEqualTo(false);
        assertThat(requestOf(result, 0).get("context_window")).isEqualTo(128000);
    }

    // ---------------------------------------------------------------- line breaks and the file write

    @Test
    void aFileWithCarriageReturnsKeepsThem() {
        String sample = SAMPLE.replace("\n", "\r\n");

        String result = ConfigFileWriter.rewrite(sample, List.of(
            edit(0, Map.of("api_key", "sk-crlf"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        assertThat(result.replace("\r\n", "")).doesNotContain("\n");
        assertThat(result).startsWith("multimodal: null\r\n").endsWith("preferred_language: zh\r\n");
        assertThat(clientOf(result, 0).get("api_key")).isEqualTo("sk-crlf");
    }

    @Test
    void aFileWithoutAFinalLineBreakStaysWithoutOne() {
        String sample = SAMPLE.substring(0, SAMPLE.length() - 1);

        String result = ConfigFileWriter.rewrite(sample, List.of(
            edit(0, Map.of("api_key", "sk-x"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        assertThat(result).doesNotEndWith("\n").endsWith("preferred_language: zh");
    }

    @Test
    void replaceWritesTheNewTextAndLeavesNoTemporaryFile() throws IOException {
        Path file = write(SAMPLE);

        ConfigFileWriter.replace(file, List.of(
            edit(0, Map.of("api_key", "sk-written"), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED)));

        String written = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(clientOf(written, 0).get("api_key")).isEqualTo("sk-written");
        assertThat(temporaryFiles()).isEmpty();
    }

    @Test
    void aFailedWriteLeavesTheFileAsItWasAndNoTemporaryFile() throws IOException {
        Path file = write(SAMPLE);
        byte[] before = Files.readAllBytes(file);
        // A directory in the place of the file makes the move that replaces the file fail.
        Path blocked = directory.resolve("blocked.yaml");
        Files.createDirectory(blocked);

        assertThatThrownBy(() -> ConfigFileWriter.replace(blocked, List.of(unchanged(0))))
            .isInstanceOf(ConfigWriteException.class);

        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(temporaryFiles()).isEmpty();
        assertThat(blocked).isDirectory();
    }

    @Test
    void anUnsupportedValueTypeIsRefused() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_key", List.of("not", "a", "scalar"));
        ConfigFileWriter.Entry bad = edit(0, client, Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED);

        assertThatThrownBy(() -> ConfigFileWriter.rewrite(SAMPLE, List.of(bad)))
            .isInstanceOf(ConfigWriteException.class)
            .hasMessageContaining("api_key");
        assertThatThrownBy(() -> ConfigFileWriter.rewrite(SAMPLE, List.of(bad)))
            .isInstanceOf(ConfigWriteException.class);
    }

    // ---------------------------------------------------------------- helpers

    private static ConfigFileWriter.Entry unchanged(int index) {
        return edit(index, Map.of(), Map.of(), Boolean.TRUE, ConfigFileWriter.UNCHANGED);
    }

    private static ConfigFileWriter.Entry edit(int index, Map<String, Object> client, Map<String, Object> request,
        Boolean isDefault, Object alias) {
        return entry(index, client, request, isDefault, alias, ConfigFileWriter.UNCHANGED);
    }

    /**
     * An entry whose model_id is left as it is in the file, or left out of a new entry.
     *
     * @param index the position of the entry in the file, or {@code null} for an entry that is not in the file yet
     * @param client the fields of the {@code client} section of the entry
     * @param request the fields of the {@code request} section of the entry
     * @param isDefault whether the entry is the default model, or {@code null} to leave the file as it is
     * @param alias the alias of the entry, or {@code null} to remove it
     * @param modelId the model id to write, or {@code ConfigFileWriter.UNCHANGED} to leave the file as it is
     * @return the entry
     */
    private static ConfigFileWriter.Entry entry(Integer index, Map<String, Object> client, Map<String, Object> request,
        Object isDefault, Object alias, Object modelId) {
        return new ConfigFileWriter.Entry(index, client, request, isDefault, alias, modelId);
    }

    private static Map<String, Object> remove(String key) {
        Map<String, Object> fields = new HashMap<>();
        fields.put(key, null);
        return fields;
    }

    private static ConfigFileWriter.Entry newEntry(String modelName, String apiKey, int contextWindow) {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_base", "https://api.example.com/v1");
        client.put("api_key", apiKey);
        client.put("model_name", modelName);
        client.put("client_provider", "OpenAI");
        client.put("timeout", 1800);
        client.put("verify_ssl", false);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("context_window", contextWindow);
        return entry(null, client, request, Boolean.FALSE, "alias-new", ConfigFileWriter.UNCHANGED);
    }

    private static List<?> defaultsOf(String text) {
        Map<?, ?> root = new Yaml().load(text);
        Object defaults = ((Map<?, ?>) root.get("models")).get("defaults");
        assertThat(defaults).as("models.defaults of the written text").isNotNull();
        return (List<?>) defaults;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entryOf(String text, int index) {
        return (Map<String, Object>) defaultsOf(text).get(index);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> clientOf(String text, int index) {
        return (Map<String, Object>) entryOf(text, index).get("model_client_config");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requestOf(String text, int index) {
        return (Map<String, Object>) entryOf(text, index).get("model_config_obj");
    }

    private Path write(String content) throws IOException {
        Path file = directory.resolve("config.yaml");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private List<Path> temporaryFiles() throws IOException {
        List<Path> found = new ArrayList<>();
        try (var stream = Files.list(directory)) {
            stream.filter(path -> path.getFileName().toString().endsWith(".tmp")).forEach(found::add);
        }
        return found;
    }

    private void assertRefused(String sample, String messagePart) {
        assertThatThrownBy(() -> ConfigFileWriter.rewrite(sample, List.of(unchanged(0))))
            .isInstanceOf(ConfigWriteException.class)
            .hasMessageContaining(messagePart);
    }
}
