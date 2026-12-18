import assert from 'node:assert/strict';
import { after, test } from 'node:test';
import { createServer } from 'vite';

// reactForm.ts 经 utils/format 间接加载 i18n（i18next 浏览器检测触碰 document），
// 与其它加载 i18n 的测试一致，先放置最小 document stub。
globalThis.document = { cookie: '', documentElement: { lang: '' } };

const server = await createServer({
  appType: 'custom', configFile: false, server: { middlewareMode: true, ws: false },
});
after(() => server.close());
const {
  createDefaultReactFormState,
  firstMissingRequiredNumeric,
  reactBodyToFormState,
  reactFormStateToBody,
} = await server.ssrLoadModule('/src/pages/templates/reactForm.ts');

test('新建模板默认 body：布尔与必填数字键显式写入，可选键省略', () => {
  const body = reactFormStateToBody(createDefaultReactFormState());
  assert.equal(body.agent_name, 'main_agent');
  assert.equal(body.skill_mode, 'all');
  assert.deepEqual(body.subagent_runtime, { enabled: false });
  assert.deepEqual(body.subagents, {
    general_agent: { enabled: false },
    code_agent: { enabled: false },
    research_agent: { enabled: false },
  });
  const ce = body.context_engine_config;
  assert.equal(ce.enabled, true);
  assert.equal(ce.enable_reload, false);
  assert.equal('context_window_tokens' in ce, false);
  assert.deepEqual(ce.compression_recall_config, {
    enabled: false, chunk_size_tokens: 3000, chunk_overlap_tokens: 500,
  });
  assert.deepEqual(ce.message_summary_offloader_config, {
    add_message_threshold_ratio: 0.1, ttl_seconds: 300,
    ttl_context_occupancy_ratio: 0.5, ttl_message_threshold_ratio: 0.05,
  });
  const sm = ce.session_memory_compressor_config;
  assert.equal(sm.enabled, false);
  assert.equal(sm.trigger_context_ratio, 0.8);
  assert.deepEqual(sm.memory, { update_trigger_context_ratio: 0.1 });
  assert.equal('max_notes_chars' in sm, false);
  assert.deepEqual(ce.dialogue_compressor_config, {
    trigger_context_ratio: 0.8, min_target_context_ratio: 0.1,
  });
  assert.equal(ce.current_round_compressor_config.keep_recent_messages, 4);
  assert.equal(ce.round_level_compressor_config.keep_recent_messages, 0);
  assert.equal('completion_timeout' in body, false);
  assert.equal('max_iterations' in body, false);
});

test('历史 body 的非对象分组值经 extraJson 透传，保存时不被覆盖', () => {
  const legacy = {
    agent_name: 'main_agent',
    skill_mode: 'disabled',
    subagent_runtime: 123,
    subagents: [1, 2],
    context_engine_config: 'legacy',
  };
  const body = reactFormStateToBody(reactBodyToFormState(legacy));
  assert.equal(body.skill_mode, 'disabled');
  assert.equal(body.subagent_runtime, 123);
  assert.deepEqual(body.subagents, [1, 2]);
  assert.equal(body.context_engine_config, 'legacy');
});

test('必填数字字段清空（null）由 firstMissingRequiredNumeric 定位，写回以出厂默认兜底', () => {
  const form = reactBodyToFormState({
    context_engine_config: {
      compression_recall_config: { enabled: true, chunk_size_tokens: 3000, chunk_overlap_tokens: 500 },
    },
  });
  assert.equal(firstMissingRequiredNumeric(form), null);
  // 用户清空（如逐字退格删除 500）后表单状态为 null，不再残留截断值
  form.contextEngine.compressionRecall.chunkOverlapTokens = null;
  assert.deepEqual(firstMissingRequiredNumeric(form), { labelKey: 'compressionRecallChunkOverlap' });
  // 三组压缩器共用字段文案键，留空项以 parentKey（子组标题）区分
  form.contextEngine.compressionRecall.chunkOverlapTokens = 500;
  form.contextEngine.roundLevelCompressor.keepRecentMessages = null;
  assert.deepEqual(firstMissingRequiredNumeric(form), {
    labelKey: 'compressorKeepRecent', parentKey: 'compressorRoundLevel',
  });
  // 绕过校验强行写回时以出厂默认兜底，不写 null
  const body = reactFormStateToBody(form);
  assert.equal(
    body.context_engine_config.round_level_compressor_config.keep_recent_messages,
    0,
  );
});

test('分组内非接管形态值（非 record 子组 / 非布尔 enabled / 非数字比例 / 非 record memory）保存时不被覆盖', () => {
  const legacy = {
    context_engine_config: {
      enabled: 'yes',
      enable_reload: 'nope',
      compression_recall_config: 'x',
      message_summary_offloader_config: {
        ttl_seconds: 'soon', add_message_threshold_ratio: 'high',
      },
      session_memory_compressor_config: {
        memory: 'legacy', trigger_context_ratio: 'bad', enabled: 'on',
      },
      dialogue_compressor_config: {
        trigger_context_ratio: 'late', min_target_context_ratio: 'low',
      },
      current_round_compressor_config: { keep_recent_messages: 'few' },
      round_level_compressor_config: { keep_recent_messages: 'none' },
    },
    subagents: { general_agent: { enabled: 'yes', max_iterations: 'many' } },
  };
  const body = reactFormStateToBody(reactBodyToFormState(legacy));
  const ce = body.context_engine_config;
  assert.equal(ce.enabled, 'yes');
  assert.equal(ce.enable_reload, 'nope');
  assert.equal(ce.compression_recall_config, 'x');
  assert.equal(ce.message_summary_offloader_config.ttl_seconds, 'soon');
  assert.equal(ce.message_summary_offloader_config.add_message_threshold_ratio, 'high');
  const sm = ce.session_memory_compressor_config;
  assert.equal(sm.memory, 'legacy');
  assert.equal(sm.trigger_context_ratio, 'bad');
  assert.equal(sm.enabled, 'on');
  assert.equal(ce.dialogue_compressor_config.trigger_context_ratio, 'late');
  assert.equal(ce.dialogue_compressor_config.min_target_context_ratio, 'low');
  assert.equal(ce.current_round_compressor_config.keep_recent_messages, 'few');
  assert.equal(ce.round_level_compressor_config.keep_recent_messages, 'none');
  assert.equal(body.subagents.general_agent.enabled, 'yes');
  assert.equal(body.subagents.general_agent.max_iterations, 'many');
});

test('合规值 body 完整往返保持不变（结构化写回正常覆盖同键）', () => {
  const populated = {
    agent_name: 'main_agent',
    skill_mode: 'auto_list',
    completion_timeout: 600,
    max_iterations: 50,
    subagent_runtime: { enabled: true, extra_key: 1 },
    subagents: {
      general_agent: { enabled: true, max_iterations: 20 },
      custom_agent: { enabled: false },
    },
    // 注意：body 未配置的默认子Agent（code_agent/research_agent）会在保存时补齐
    // enabled: false（默认子Agent始终显式写入），预期见下方断言。
    context_engine_config: {
      enabled: false,
      enable_reload: true,
      context_window_tokens: 131072,
      compression_recall_config: {
        enabled: true, chunk_size_tokens: 2000, chunk_overlap_tokens: 300,
      },
      message_summary_offloader_config: {
        protected_tool_names: ['read_file'], add_message_threshold_ratio: 0.2,
        ttl_seconds: 600, ttl_context_occupancy_ratio: 0.6, ttl_message_threshold_ratio: 0.06,
      },
      session_memory_compressor_config: {
        enabled: true, trigger_context_ratio: 0.9, max_notes_chars: 5000,
        memory: { update_trigger_context_ratio: 0.2, extra: 1 },
      },
      dialogue_compressor_config: {
        trigger_context_ratio: 0.7, min_target_context_ratio: 0.2,
      },
      current_round_compressor_config: {
        trigger_context_ratio: 0.7, min_target_context_ratio: 0.2, keep_recent_messages: 6,
      },
      round_level_compressor_config: {
        trigger_context_ratio: 0.7, min_target_context_ratio: 0.2, keep_recent_messages: 2,
      },
    },
  };
  const roundTripped = reactFormStateToBody(reactBodyToFormState(structuredClone(populated)));
  assert.deepEqual(roundTripped, {
    ...populated,
    subagents: {
      general_agent: { enabled: true, max_iterations: 20 },
      custom_agent: { enabled: false },
      code_agent: { enabled: false },
      research_agent: { enabled: false },
    },
  });
});
