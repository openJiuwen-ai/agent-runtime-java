import { safeStringify } from '../../utils/format';
import { jsonContentForValidation } from '../../utils/jsonExample';

/**
 * React 模板 body 的结构化表单状态（前端维护的 schema）。
 *
 * 分组：基础 / 子Agent / 上下文引擎 / 自定义 JSON。
 * 每组结构化其已知的键，其余键落入该组的 extraJson（或顶层 extraJson），
 * 保底不丢数据。新建模板的模型配置由模型槽位（default_model）统一掌管；
 * 已存模板 body 中的历史模型三键（model_name 等）经顶层 extraJson 原样透传，
 * 编辑保存时不静默丢弃。
 *
 * 参数集按企业版整理裁剪：仅保留《react配置参数总结》E 列为空的字段；
 * evolution / ttse / a2x_registry 整组不结构化，已存模板中的旧键经顶层
 * extraJson 透传。数字字段分两类：有运行时出厂默认值的（见 RUNTIME_DEFAULTS，
 * 取自 jiuwenswarm resources/config.yaml::react）为必填——预填默认值，清空后由
 * firstMissingRequiredNumeric 在保存时拦截，写回时以出厂默认兜底；
 * 其余数字字段（completion_timeout / max_iterations / 子Agent轮次 /
 * context_window_tokens）留空 = 省略键，由运行时自身默认值兜底。
 * 布尔开关为两态（开 = true，关 = false），新建模板默认关并显式写入 body
 * （上下文引擎总开关 enabled 例外，默认开）。
 */

export interface ReactSubagentEntry {
  key: string;
  name: string;
  /** 两态开关：开 = true，关 = false；body 中缺省/空值按关处理 */
  enabled: boolean;
  maxIterations: number | null;
  /** 该 subagent 的其余键 */
  extraJson: string;
}

export interface CompressionRecallFormState {
  /** 两态开关：开 = true，关 = false；body 中缺省/空值按关处理 */
  enabled: boolean;
  /** 必填（清空保存拦截），默认 3000（config.yaml::react 出厂值） */
  chunkSizeTokens: number | null;
  /** 必填（清空保存拦截），默认 500（config.yaml::react 出厂值） */
  chunkOverlapTokens: number | null;
  extraJson: string;
}

export interface MessageSummaryOffloaderFormState {
  /** list[string] 的逗号分隔文本；空 = 省略 */
  protectedToolNames: string;
  /** 必填（清空保存拦截），默认 0.1（config.yaml::react 出厂值） */
  addMessageThresholdRatio: number | null;
  /** 必填（清空保存拦截），默认 300（config.yaml::react 出厂值） */
  ttlSeconds: number | null;
  /** 必填（清空保存拦截），默认 0.5（config.yaml::react 出厂值） */
  ttlContextOccupancyRatio: number | null;
  /** 必填（清空保存拦截），默认 0.05（config.yaml::react 出厂值） */
  ttlMessageThresholdRatio: number | null;
  extraJson: string;
}

export interface SessionMemoryCompressorFormState {
  /** 两态开关：开 = true，关 = false；body 中缺省/空值按关处理 */
  enabled: boolean;
  /** 必填（清空保存拦截），默认 0.8（config.yaml::react 出厂值） */
  triggerContextRatio: number | null;
  /** 必填（清空保存拦截），默认 0.1（config.yaml::react 出厂值） */
  memoryUpdateTriggerContextRatio: number | null;
  /** memory 子对象的其余键 */
  memoryExtraJson: string;
  /** 本组其余键 */
  extraJson: string;
}

export interface DialogueCompressorFormState {
  /** 必填（清空保存拦截），默认 0.8（config.yaml::react 出厂值） */
  triggerContextRatio: number | null;
  /** 必填（清空保存拦截），默认 0.1（config.yaml::react 出厂值） */
  minTargetContextRatio: number | null;
  /** 引用模型模板的 template_id；空 = 继承主 Agent 模型 */
  modelTemplateId: string;
  extraJson: string;
}

export interface RoundCompressorFormState {
  /** 必填（清空保存拦截），默认 0.8（config.yaml::react 出厂值） */
  triggerContextRatio: number | null;
  /** 必填（清空保存拦截），默认 0.1（config.yaml::react 出厂值） */
  minTargetContextRatio: number | null;
  /** 必填（清空保存拦截），默认 current_round 4 / round_level 0（config.yaml::react 出厂值） */
  keepRecentMessages: number | null;
  /** 引用模型模板的 template_id；空 = 继承主 Agent 模型 */
  modelTemplateId: string;
  extraJson: string;
}

export interface ContextEngineFormState {
  /** 总开关两态：开 = true，关 = false；body 中缺省/空值按开（true）处理 */
  enabled: boolean;
  /** 上下文窗口上限；null = 省略（运行时按模型配置或 256K 默认兜底） */
  contextWindowTokens: number | null;
  /** 两态开关：开 = true，关 = false；body 中缺省/空值按关处理 */
  enableReload: boolean;
  compressionRecall: CompressionRecallFormState;
  messageSummaryOffloader: MessageSummaryOffloaderFormState;
  sessionMemory: SessionMemoryCompressorFormState;
  dialogueCompressor: DialogueCompressorFormState;
  currentRoundCompressor: RoundCompressorFormState;
  roundLevelCompressor: RoundCompressorFormState;
  /** 上述键之外的其余键（如调试落盘、OpenRouter 窗口开关等） */
  extraJson: string;
}

/** skill_mode 受支持的取值；管理面仅开放这两项（下拉选择）。 */
export const REACT_SKILL_MODES = ['all', 'auto_list'] as const;
export type ReactSkillMode = (typeof REACT_SKILL_MODES)[number];

function isReactSkillMode(value: unknown): value is ReactSkillMode {
  return typeof value === 'string' && (REACT_SKILL_MODES as readonly string[]).includes(value);
}

export interface ReactFormState {
  // 基础
  agentName: string;
  skillMode: ReactSkillMode;
  /** 单轮任务循环等待上限（秒）；null 表示未配置 */
  completionTimeout: number | null;
  /** 主 Agent 内层 ReAct 轮次上限；null 表示未配置 */
  maxIterations: number | null;
  // 子Agent
  /** 常驻子Agent运行时开关：开 = true，关 = false；body 中缺省/空值按关处理 */
  subagentRuntimeEnabled: boolean;
  /** subagent_runtime 中 enabled 之外的其余键（保底透传，不丢数据） */
  subagentRuntimeExtraJson: string;
  subagents: ReactSubagentEntry[];
  // 上下文引擎
  contextEngine: ContextEngineFormState;
  /** 自定义 JSON 空间：除以上分组外的全部 react 键 */
  extraJson: string;
}

/** 「基础」分组显式建模的顶层键。 */
const STRUCTURED_KEYS = new Set([
  'agent_name',
  'skill_mode',
  'completion_timeout',
  'max_iterations',
]);

/** 其中数值形态的键：非数字形态的原值需保留透传，避免保存时静默丢弃。 */
const NUMBER_STRUCTURED_KEYS = new Set(['completion_timeout', 'max_iterations']);

const SUBAGENT_KEYS = new Set(['subagents', 'subagent_runtime']);
const CONTEXT_ENGINE_KEY = 'context_engine_config';

/** 结构化表单拥有的顶层键，不应出现在自定义 JSON 空间（否则会被表单静默覆盖）。 */
const RESERVED_EXTRA_KEYS = new Set([
  ...STRUCTURED_KEYS,
  ...SUBAGENT_KEYS,
  CONTEXT_ENGINE_KEY,
]);

/**
 * 必填数字字段登记表：预填出厂默认值，允许暂空（null），保存时经
 * firstMissingRequiredNumeric 定位留空项并拦截（对齐 Swarmflow 策略保存校验模式）。
 * labelKey/parentKey 为 reactTemplates 命名空间 i18n 键，供调用方拼接提示文案；
 * 三组压缩器共用字段文案键，以 parentKey（子组标题）区分。
 */
const REQUIRED_NUMERIC_FIELDS: Array<{
  labelKey: string;
  parentKey?: string;
  get: (form: ReactFormState) => number | null;
}> = [
  { labelKey: 'compressionRecallChunkSize', get: (f) => f.contextEngine.compressionRecall.chunkSizeTokens },
  { labelKey: 'compressionRecallChunkOverlap', get: (f) => f.contextEngine.compressionRecall.chunkOverlapTokens },
  { labelKey: 'msgSummaryAddThresholdRatio', get: (f) => f.contextEngine.messageSummaryOffloader.addMessageThresholdRatio },
  { labelKey: 'msgSummaryTtlSeconds', get: (f) => f.contextEngine.messageSummaryOffloader.ttlSeconds },
  { labelKey: 'msgSummaryTtlContextRatio', get: (f) => f.contextEngine.messageSummaryOffloader.ttlContextOccupancyRatio },
  { labelKey: 'msgSummaryTtlMessageRatio', get: (f) => f.contextEngine.messageSummaryOffloader.ttlMessageThresholdRatio },
  { labelKey: 'sessionMemoryTriggerRatio', get: (f) => f.contextEngine.sessionMemory.triggerContextRatio },
  { labelKey: 'sessionMemoryUpdateTriggerRatio', get: (f) => f.contextEngine.sessionMemory.memoryUpdateTriggerContextRatio },
  { labelKey: 'compressorTriggerRatio', parentKey: 'compressorDialogue', get: (f) => f.contextEngine.dialogueCompressor.triggerContextRatio },
  { labelKey: 'compressorMinTargetRatio', parentKey: 'compressorDialogue', get: (f) => f.contextEngine.dialogueCompressor.minTargetContextRatio },
  { labelKey: 'compressorTriggerRatio', parentKey: 'compressorCurrentRound', get: (f) => f.contextEngine.currentRoundCompressor.triggerContextRatio },
  { labelKey: 'compressorMinTargetRatio', parentKey: 'compressorCurrentRound', get: (f) => f.contextEngine.currentRoundCompressor.minTargetContextRatio },
  { labelKey: 'compressorKeepRecent', parentKey: 'compressorCurrentRound', get: (f) => f.contextEngine.currentRoundCompressor.keepRecentMessages },
  { labelKey: 'compressorTriggerRatio', parentKey: 'compressorRoundLevel', get: (f) => f.contextEngine.roundLevelCompressor.triggerContextRatio },
  { labelKey: 'compressorMinTargetRatio', parentKey: 'compressorRoundLevel', get: (f) => f.contextEngine.roundLevelCompressor.minTargetContextRatio },
  { labelKey: 'compressorKeepRecent', parentKey: 'compressorRoundLevel', get: (f) => f.contextEngine.roundLevelCompressor.keepRecentMessages },
];

/** 保存校验：任一必填数字字段被清空（null）时返回其定位（不含 getter），供调用方提示并拦截保存。 */
export function firstMissingRequiredNumeric(
  form: ReactFormState,
): { labelKey: string; parentKey?: string } | null {
  const found = REQUIRED_NUMERIC_FIELDS.find(({ get }) => get(form) === null);
  if (!found) return null;
  const { labelKey, parentKey } = found;
  return parentKey ? { labelKey, parentKey } : { labelKey };
}

// ---------------------------------------------------------------------------
// 通用小工具
// ---------------------------------------------------------------------------

let _rowKey = 0;
function nextKey(prefix: string): string {
  _rowKey += 1;
  return `${prefix}-${_rowKey}`;
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isStringArray(value: unknown): value is string[] {
  return Array.isArray(value) && value.every((x) => typeof x === 'string');
}

function asRecord(value: unknown): Record<string, unknown> {
  return isPlainRecord(value) ? value : {};
}

function asString(value: unknown, fallback: string): string {
  return typeof value === 'string' && value.trim() ? value : fallback;
}

function asNumberOrNull(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

function asTriBool(value: unknown): boolean | null {
  // 严格解析：仅接受布尔与 "true"/"false" 字符串；其它形态返回 null，
  // 避免 Boolean("false") 把字符串形态判成 true 固化进 body。
  // 布尔开关为两态：调用方对 null（缺省/空值）按关（false）处理。
  if (value === true || value === 'true') return true;
  if (value === false || value === 'false') return false;
  return null;
}

function splitKnown(
  record: Record<string, unknown>,
  knownKeys: Set<string>,
): { known: Record<string, unknown>; rest: Record<string, unknown> } {
  const known: Record<string, unknown> = {};
  const rest: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(record)) {
    if (knownKeys.has(key)) known[key] = value;
    else rest[key] = value;
  }
  return { known, rest };
}

function stringifyOrEmpty(record: Record<string, unknown>): string {
  return Object.keys(record).length ? safeStringify(record, 2) : '';
}

/** number|null → 输入框文本（空串表示未配置）。 */
export function numberOrEmpty(value: number | null): string {
  return value === null ? '' : String(value);
}

/** 输入框文本 → number|null（空串/非法输入为 null）。 */
export function parseNumberOrNull(text: string): number | null {
  const trimmed = text.trim();
  if (!trimmed) return null;
  const n = Number(trimmed);
  return Number.isFinite(n) ? n : null;
}

/** 解析一段 JSON 文本为对象；空/非法/非对象一律返回 {}。 */
function parseJsonObject(raw: string): Record<string, unknown> {
  const content = jsonContentForValidation(raw);
  if (!content) return {};
  try {
    const value: unknown = JSON.parse(content);
    if (!isPlainRecord(value)) return {};
    return value;
  } catch {
    return {};
  }
}

/** 解析自定义 JSON 空间内容；空→{}，非法或非对象→undefined（对齐 MCP parseMcpCustomConfig）。 */
export function parseReactExtraJson(raw: string): Record<string, unknown> | undefined {
  const content = jsonContentForValidation(raw);
  if (!content) return {};
  try {
    const value: unknown = JSON.parse(content);
    if (!isPlainRecord(value)) return undefined;
    return value;
  } catch {
    return undefined;
  }
}

/** 结构化表单拥有的顶层键，不应出现在自定义 JSON 空间。 */
export function reservedReactExtraFields(custom: Record<string, unknown>): string[] {
  return Object.keys(custom).filter((key) => {
    if (!RESERVED_EXTRA_KEYS.has(key)) return false;
    // 分组键仅在值为 object 时与结构化表单冲突；非 object 形态无法结构化编辑，原样透传。
    if (SUBAGENT_KEYS.has(key) || key === CONTEXT_ENGINE_KEY) {
      return isPlainRecord(custom[key]);
    }
    // 已知数值标量键：非数字形态无法被表单接管，原样透传不算冲突
    // （否则保留到 extraJson 的非标准形态值会导致模板无法保存）。
    if (NUMBER_STRUCTURED_KEYS.has(key)) {
      return asNumberOrNull(custom[key]) !== null;
    }
    // skill_mode 仅在值为受支持枚举时与下拉冲突；其它形态无法被表单接管，原样透传不算冲突。
    if (key === 'skill_mode') {
      return isReactSkillMode(custom[key]);
    }
    return true;
  });
}

// ---------------------------------------------------------------------------
// 默认值
// ---------------------------------------------------------------------------

/**
 * 必填数字字段的默认值，取自 jiuwenswarm 运行时 resources/config.yaml::react 的出厂配置；
 * 表单预填这些值，清空后由 firstMissingRequiredNumeric 在保存时拦截，
 * 写回时亦以出厂默认兜底。固化进模板可避免运行时版本升级带来的默认值漂移。
 */
export const RUNTIME_DEFAULTS = {
  chunkSizeTokens: 3000,
  chunkOverlapTokens: 500,
  addMessageThresholdRatio: 0.1,
  ttlSeconds: 300,
  ttlContextOccupancyRatio: 0.5,
  ttlMessageThresholdRatio: 0.05,
  sessionMemoryTriggerRatio: 0.8,
  memoryUpdateTriggerRatio: 0.1,
  compressorTriggerRatio: 0.8,
  compressorMinTargetRatio: 0.1,
  currentRoundKeepRecentMessages: 4,
  roundLevelKeepRecentMessages: 0,
} as const;

const DEFAULT_SUBAGENTS: Array<Omit<ReactSubagentEntry, 'key'>> = [
  { name: 'general_agent', enabled: false, maxIterations: null, extraJson: '' },
  { name: 'code_agent', enabled: false, maxIterations: null, extraJson: '' },
  { name: 'research_agent', enabled: false, maxIterations: null, extraJson: '' },
];

function defaultContextEngine(): ContextEngineFormState {
  return {
    // 总开关默认开（true，显式写入 body）；其余布尔开关默认关；必填数字字段预填
    // 运行时出厂值（RUNTIME_DEFAULTS），可选数字字段默认「未配置」（null/空）省略键。
    enabled: true,
    contextWindowTokens: null,
    enableReload: false,
    compressionRecall: {
      enabled: false,
      chunkSizeTokens: RUNTIME_DEFAULTS.chunkSizeTokens,
      chunkOverlapTokens: RUNTIME_DEFAULTS.chunkOverlapTokens,
      extraJson: '',
    },
    messageSummaryOffloader: {
      protectedToolNames: '',
      addMessageThresholdRatio: RUNTIME_DEFAULTS.addMessageThresholdRatio,
      ttlSeconds: RUNTIME_DEFAULTS.ttlSeconds,
      ttlContextOccupancyRatio: RUNTIME_DEFAULTS.ttlContextOccupancyRatio,
      ttlMessageThresholdRatio: RUNTIME_DEFAULTS.ttlMessageThresholdRatio,
      extraJson: '',
    },
    sessionMemory: {
      enabled: false,
      triggerContextRatio: RUNTIME_DEFAULTS.sessionMemoryTriggerRatio,
      memoryUpdateTriggerContextRatio: RUNTIME_DEFAULTS.memoryUpdateTriggerRatio,
      memoryExtraJson: '',
      extraJson: '',
    },
    dialogueCompressor: {
      triggerContextRatio: RUNTIME_DEFAULTS.compressorTriggerRatio,
      minTargetContextRatio: RUNTIME_DEFAULTS.compressorMinTargetRatio,
      modelTemplateId: '',
      extraJson: '',
    },
    currentRoundCompressor: {
      triggerContextRatio: RUNTIME_DEFAULTS.compressorTriggerRatio,
      minTargetContextRatio: RUNTIME_DEFAULTS.compressorMinTargetRatio,
      keepRecentMessages: RUNTIME_DEFAULTS.currentRoundKeepRecentMessages,
      modelTemplateId: '',
      extraJson: '',
    },
    roundLevelCompressor: {
      triggerContextRatio: RUNTIME_DEFAULTS.compressorTriggerRatio,
      minTargetContextRatio: RUNTIME_DEFAULTS.compressorMinTargetRatio,
      keepRecentMessages: RUNTIME_DEFAULTS.roundLevelKeepRecentMessages,
      modelTemplateId: '',
      extraJson: '',
    },
    extraJson: '',
  };
}

export function createDefaultReactFormState(): ReactFormState {
  return {
    agentName: 'main_agent',
    skillMode: 'all',
    completionTimeout: null,
    maxIterations: null,
    subagentRuntimeEnabled: false,
    subagentRuntimeExtraJson: '',
    subagents: DEFAULT_SUBAGENTS.map((s) => ({ ...s, key: nextKey('subagent') })),
    contextEngine: defaultContextEngine(),
    extraJson: '',
  };
}

// ---------------------------------------------------------------------------
// 上下文引擎：压缩器子组 body ↔ form 转换
// ---------------------------------------------------------------------------

/** 子组所有字段均未配置时返回 null（整组省略），否则返回 body 对象。 */
function nonEmptyOrNull(record: Record<string, unknown>): Record<string, unknown> | null {
  return Object.keys(record).length ? record : null;
}

/** 已知键的值不符合预期形态时原样透传到 rest，避免保存时静默丢弃。 */
function preserveNonConforming(
  rest: Record<string, unknown>,
  known: Record<string, unknown>,
  key: string,
  conforms: (v: unknown) => boolean,
): void {
  const raw = known[key];
  if (raw !== undefined && !conforms(raw)) rest[key] = raw;
}

/**
 * 结构化写回守卫：目标对象已含同键（解析侧经 preserve 保留进 rest/extraJson 的
 * 非接管形态历史值，随展开先落入目标）时不覆盖，使写回路径与保留路径对称，
 * 避免保存时静默丢弃。
 */
function writeIfAbsent(record: Record<string, unknown>, key: string, value: unknown): void {
  if (!Object.prototype.hasOwnProperty.call(record, key)) record[key] = value;
}

const COMPRESSION_RECALL_FLAT_KEYS = new Set(['enabled', 'chunk_size_tokens', 'chunk_overlap_tokens']);

function compressionRecallBodyToForm(value: unknown): CompressionRecallFormState {
  const v = asRecord(value);
  const { known, rest } = splitKnown(v, COMPRESSION_RECALL_FLAT_KEYS);
  preserveNonConforming(rest, known, 'enabled', (x) => asTriBool(x) !== null);
  preserveNonConforming(rest, known, 'chunk_size_tokens', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(rest, known, 'chunk_overlap_tokens', (x) => asNumberOrNull(x) !== null);
  return {
    enabled: asTriBool(known.enabled) ?? false,
    // 必填数字字段：缺省/空值回退运行时出厂默认；非数字形态原值仍经 preserve 透传。
    chunkSizeTokens: asNumberOrNull(known.chunk_size_tokens) ?? RUNTIME_DEFAULTS.chunkSizeTokens,
    chunkOverlapTokens: asNumberOrNull(known.chunk_overlap_tokens) ?? RUNTIME_DEFAULTS.chunkOverlapTokens,
    extraJson: stringifyOrEmpty(rest),
  };
}

function compressionRecallFormToBody(form: CompressionRecallFormState): Record<string, unknown> | null {
  const out: Record<string, unknown> = { ...parseJsonObject(form.extraJson) };
  // 必填数字字段：显式写入（留空经保存校验拦截，此处以出厂默认兜底）；
  // extraJson 已保留非数字历史值时不覆盖。
  writeIfAbsent(out, 'chunk_size_tokens', form.chunkSizeTokens ?? RUNTIME_DEFAULTS.chunkSizeTokens);
  writeIfAbsent(out, 'chunk_overlap_tokens', form.chunkOverlapTokens ?? RUNTIME_DEFAULTS.chunkOverlapTokens);
  // enabled 两态开关：开/关均显式写入；extraJson 已保留非布尔历史值时不覆盖。
  writeIfAbsent(out, 'enabled', form.enabled);
  return nonEmptyOrNull(out);
}

const MESSAGE_SUMMARY_FLAT_KEYS = new Set([
  'protected_tool_names',
  'add_message_threshold_ratio',
  'ttl_seconds',
  'ttl_context_occupancy_ratio',
  'ttl_message_threshold_ratio',
]);

function messageSummaryOffloaderBodyToForm(value: unknown): MessageSummaryOffloaderFormState {
  const v = asRecord(value);
  const { known, rest } = splitKnown(v, MESSAGE_SUMMARY_FLAT_KEYS);
  // protected_tool_names 仅接受 string 数组；其它形态留在 extraJson 原样透传
  const restAll: Record<string, unknown> = { ...rest };
  if (!isStringArray(known.protected_tool_names) && 'protected_tool_names' in known) {
    restAll.protected_tool_names = known.protected_tool_names;
  }
  preserveNonConforming(restAll, known, 'add_message_threshold_ratio', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(restAll, known, 'ttl_seconds', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(
    restAll,
    known,
    'ttl_context_occupancy_ratio',
    (x) => asNumberOrNull(x) !== null,
  );
  preserveNonConforming(
    restAll,
    known,
    'ttl_message_threshold_ratio',
    (x) => asNumberOrNull(x) !== null,
  );
  return {
    protectedToolNames: isStringArray(known.protected_tool_names) ? known.protected_tool_names.join(', ') : '',
    addMessageThresholdRatio:
      asNumberOrNull(known.add_message_threshold_ratio) ?? RUNTIME_DEFAULTS.addMessageThresholdRatio,
    ttlSeconds: asNumberOrNull(known.ttl_seconds) ?? RUNTIME_DEFAULTS.ttlSeconds,
    ttlContextOccupancyRatio:
      asNumberOrNull(known.ttl_context_occupancy_ratio) ?? RUNTIME_DEFAULTS.ttlContextOccupancyRatio,
    ttlMessageThresholdRatio:
      asNumberOrNull(known.ttl_message_threshold_ratio) ?? RUNTIME_DEFAULTS.ttlMessageThresholdRatio,
    extraJson: stringifyOrEmpty(restAll),
  };
}

function messageSummaryOffloaderFormToBody(form: MessageSummaryOffloaderFormState): Record<string, unknown> | null {
  const out: Record<string, unknown> = { ...parseJsonObject(form.extraJson) };
  const names = form.protectedToolNames
    .split(/[,，]/)
    .map((s) => s.trim())
    .filter(Boolean);
  if (names.length) out.protected_tool_names = names;
  // 必填数字字段：显式写入（留空经保存校验拦截，此处以出厂默认兜底）；
  // extraJson 已保留非数字历史值时不覆盖。
  writeIfAbsent(out, 'add_message_threshold_ratio', form.addMessageThresholdRatio ?? RUNTIME_DEFAULTS.addMessageThresholdRatio);
  writeIfAbsent(out, 'ttl_seconds', form.ttlSeconds ?? RUNTIME_DEFAULTS.ttlSeconds);
  writeIfAbsent(out, 'ttl_context_occupancy_ratio', form.ttlContextOccupancyRatio ?? RUNTIME_DEFAULTS.ttlContextOccupancyRatio);
  writeIfAbsent(out, 'ttl_message_threshold_ratio', form.ttlMessageThresholdRatio ?? RUNTIME_DEFAULTS.ttlMessageThresholdRatio);
  return nonEmptyOrNull(out);
}

const SESSION_MEMORY_FLAT_KEYS = new Set([
  'enabled',
  'trigger_context_ratio',
  'memory',
]);

const MEMORY_FLAT_KEYS = new Set(['update_trigger_context_ratio']);

function sessionMemoryBodyToForm(value: unknown): SessionMemoryCompressorFormState {
  const v = asRecord(value);
  const { known, rest } = splitKnown(v, SESSION_MEMORY_FLAT_KEYS);
  let memoryUpdateTriggerContextRatio: number = RUNTIME_DEFAULTS.memoryUpdateTriggerRatio;
  let memoryExtraJson = '';
  const restAll: Record<string, unknown> = { ...rest };
  preserveNonConforming(restAll, known, 'enabled', (x) => asTriBool(x) !== null);
  preserveNonConforming(restAll, known, 'trigger_context_ratio', (x) => asNumberOrNull(x) !== null);
  if (isPlainRecord(known.memory)) {
    const memory = splitKnown(known.memory, MEMORY_FLAT_KEYS);
    preserveNonConforming(
      memory.rest,
      memory.known,
      'update_trigger_context_ratio',
      (x) => asNumberOrNull(x) !== null,
    );
    memoryUpdateTriggerContextRatio =
      asNumberOrNull(memory.known.update_trigger_context_ratio) ?? RUNTIME_DEFAULTS.memoryUpdateTriggerRatio;
    memoryExtraJson = stringifyOrEmpty(memory.rest);
  } else if ('memory' in known) {
    // 非 record 的 memory 值无法结构化编辑，原样透传
    restAll.memory = known.memory;
  }
  return {
    enabled: asTriBool(known.enabled) ?? false,
    triggerContextRatio: asNumberOrNull(known.trigger_context_ratio) ?? RUNTIME_DEFAULTS.sessionMemoryTriggerRatio,
    memoryUpdateTriggerContextRatio,
    memoryExtraJson,
    extraJson: stringifyOrEmpty(restAll),
  };
}

function sessionMemoryFormToBody(form: SessionMemoryCompressorFormState): Record<string, unknown> | null {
  const out: Record<string, unknown> = { ...parseJsonObject(form.extraJson) };
  // 必填数字字段：显式写入（留空经保存校验拦截，此处以出厂默认兜底）；
  // extraJson 已保留非数字历史值时不覆盖。
  writeIfAbsent(out, 'trigger_context_ratio', form.triggerContextRatio ?? RUNTIME_DEFAULTS.sessionMemoryTriggerRatio);
  const memory: Record<string, unknown> = { ...parseJsonObject(form.memoryExtraJson) };
  // memory 其余键 JSON 已保留非数字历史值时不覆盖。
  writeIfAbsent(memory, 'update_trigger_context_ratio', form.memoryUpdateTriggerContextRatio ?? RUNTIME_DEFAULTS.memoryUpdateTriggerRatio);
  // extraJson 已保留非 record 形态的 memory 历史值时不覆盖。
  if (Object.keys(memory).length) writeIfAbsent(out, 'memory', memory);
  // enabled 两态开关：开/关均显式写入；extraJson 已保留非布尔历史值时不覆盖。
  writeIfAbsent(out, 'enabled', form.enabled);
  return nonEmptyOrNull(out);
}

const DIALOGUE_FLAT_KEYS = new Set([
  'trigger_context_ratio',
  'min_target_context_ratio',
  'model_template_id',
]);

function dialogueCompressorBodyToForm(value: unknown): DialogueCompressorFormState {
  const v = asRecord(value);
  const { known, rest } = splitKnown(v, DIALOGUE_FLAT_KEYS);
  preserveNonConforming(rest, known, 'trigger_context_ratio', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(rest, known, 'min_target_context_ratio', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(rest, known, 'model_template_id', (x) => typeof x === 'string');
  return {
    triggerContextRatio: asNumberOrNull(known.trigger_context_ratio) ?? RUNTIME_DEFAULTS.compressorTriggerRatio,
    minTargetContextRatio:
      asNumberOrNull(known.min_target_context_ratio) ?? RUNTIME_DEFAULTS.compressorMinTargetRatio,
    modelTemplateId: asString(known.model_template_id, ''),
    extraJson: stringifyOrEmpty(rest),
  };
}

function dialogueCompressorFormToBody(form: DialogueCompressorFormState): Record<string, unknown> | null {
  const out: Record<string, unknown> = { ...parseJsonObject(form.extraJson) };
  // 必填数字字段：显式写入（留空经保存校验拦截，此处以出厂默认兜底）；
  // extraJson 已保留非数字历史值时不覆盖。
  writeIfAbsent(out, 'trigger_context_ratio', form.triggerContextRatio ?? RUNTIME_DEFAULTS.compressorTriggerRatio);
  writeIfAbsent(out, 'min_target_context_ratio', form.minTargetContextRatio ?? RUNTIME_DEFAULTS.compressorMinTargetRatio);
  if (form.modelTemplateId.trim()) out.model_template_id = form.modelTemplateId.trim();
  return nonEmptyOrNull(out);
}

const ROUND_FLAT_KEYS = new Set([
  'trigger_context_ratio',
  'min_target_context_ratio',
  'keep_recent_messages',
  'model_template_id',
]);

function roundCompressorBodyToForm(value: unknown, keepRecentDefault: number): RoundCompressorFormState {
  const v = asRecord(value);
  const { known, rest } = splitKnown(v, ROUND_FLAT_KEYS);
  preserveNonConforming(rest, known, 'trigger_context_ratio', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(rest, known, 'min_target_context_ratio', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(rest, known, 'keep_recent_messages', (x) => asNumberOrNull(x) !== null);
  preserveNonConforming(rest, known, 'model_template_id', (x) => typeof x === 'string');
  return {
    triggerContextRatio: asNumberOrNull(known.trigger_context_ratio) ?? RUNTIME_DEFAULTS.compressorTriggerRatio,
    minTargetContextRatio:
      asNumberOrNull(known.min_target_context_ratio) ?? RUNTIME_DEFAULTS.compressorMinTargetRatio,
    // current_round 与 round_level 的出厂默认不同（4 / 0），由调用方传入。
    keepRecentMessages: asNumberOrNull(known.keep_recent_messages) ?? keepRecentDefault,
    modelTemplateId: asString(known.model_template_id, ''),
    extraJson: stringifyOrEmpty(rest),
  };
}

function roundCompressorFormToBody(
  form: RoundCompressorFormState,
  keepRecentDefault: number,
): Record<string, unknown> | null {
  const out: Record<string, unknown> = { ...parseJsonObject(form.extraJson) };
  // 必填数字字段：显式写入（留空经保存校验拦截，此处以出厂默认兜底）；
  // extraJson 已保留非数字历史值时不覆盖。
  writeIfAbsent(out, 'trigger_context_ratio', form.triggerContextRatio ?? RUNTIME_DEFAULTS.compressorTriggerRatio);
  writeIfAbsent(out, 'min_target_context_ratio', form.minTargetContextRatio ?? RUNTIME_DEFAULTS.compressorMinTargetRatio);
  // current_round 与 round_level 的出厂默认不同（4 / 0），由调用方传入。
  writeIfAbsent(out, 'keep_recent_messages', form.keepRecentMessages ?? keepRecentDefault);
  if (form.modelTemplateId.trim()) out.model_template_id = form.modelTemplateId.trim();
  return nonEmptyOrNull(out);
}

// ---------------------------------------------------------------------------
// 上下文引擎 body ↔ form 转换
// ---------------------------------------------------------------------------

const CONTEXT_ENGINE_FLAT_KEYS = new Set([
  'enabled',
  'context_window_tokens',
  'enable_reload',
]);

const CONTEXT_ENGINE_GROUP_KEYS = new Set([
  'compression_recall_config',
  'message_summary_offloader_config',
  'session_memory_compressor_config',
  'dialogue_compressor_config',
  'current_round_compressor_config',
  'round_level_compressor_config',
]);

function contextEngineBodyToForm(value: unknown): ContextEngineFormState {
  const v = asRecord(value);
  const flat = splitKnown(v, CONTEXT_ENGINE_FLAT_KEYS);
  const groups = splitKnown(flat.rest, CONTEXT_ENGINE_GROUP_KEYS);
  // 已知键的值不符合预期形态时原样透传到 extraJson（与 protected_tool_names / memory 一致），
  // 避免历史非标准类型值（数组/字符串/标量错位等）在保存时被静默丢弃。
  const restAll: Record<string, unknown> = { ...groups.rest };
  const preserve = (key: string, raw: unknown, conforms: (v: unknown) => boolean) => {
    if (raw !== undefined && !conforms(raw)) restAll[key] = raw;
  };
  preserve('enabled', flat.known.enabled, (v) => asTriBool(v) !== null);
  preserve('enable_reload', flat.known.enable_reload, (v) => asTriBool(v) !== null);
  preserve(
    'context_window_tokens',
    flat.known.context_window_tokens,
    (v) => asNumberOrNull(v) !== null,
  );
  for (const key of CONTEXT_ENGINE_GROUP_KEYS) {
    preserve(key, groups.known[key], isPlainRecord);
  }
  return {
    enabled: asTriBool(flat.known.enabled) ?? true,
    contextWindowTokens: asNumberOrNull(flat.known.context_window_tokens),
    enableReload: asTriBool(flat.known.enable_reload) ?? false,
    compressionRecall: compressionRecallBodyToForm(groups.known.compression_recall_config),
    messageSummaryOffloader: messageSummaryOffloaderBodyToForm(groups.known.message_summary_offloader_config),
    sessionMemory: sessionMemoryBodyToForm(groups.known.session_memory_compressor_config),
    dialogueCompressor: dialogueCompressorBodyToForm(groups.known.dialogue_compressor_config),
    currentRoundCompressor: roundCompressorBodyToForm(
      groups.known.current_round_compressor_config,
      RUNTIME_DEFAULTS.currentRoundKeepRecentMessages,
    ),
    roundLevelCompressor: roundCompressorBodyToForm(
      groups.known.round_level_compressor_config,
      RUNTIME_DEFAULTS.roundLevelKeepRecentMessages,
    ),
    extraJson: stringifyOrEmpty(restAll),
  };
}

function contextEngineFormToBody(form: ContextEngineFormState): Record<string, unknown> {
  const out: Record<string, unknown> = { ...parseJsonObject(form.extraJson) };
  // 布尔键两态开关：开/关均显式写入；extraJson 已保留非布尔历史值时不覆盖。
  // context_window_tokens 可选，留空省略。
  writeIfAbsent(out, 'enabled', form.enabled);
  writeIfAbsent(out, 'enable_reload', form.enableReload);
  if (form.contextWindowTokens !== null) out.context_window_tokens = form.contextWindowTokens;
  // 压缩器子组：结构化重建；extraJson 已保留非 record 历史值时不覆盖（避免静默丢弃）。
  const recall = compressionRecallFormToBody(form.compressionRecall);
  if (recall) writeIfAbsent(out, 'compression_recall_config', recall);
  const offloader = messageSummaryOffloaderFormToBody(form.messageSummaryOffloader);
  if (offloader) writeIfAbsent(out, 'message_summary_offloader_config', offloader);
  const sessionMemory = sessionMemoryFormToBody(form.sessionMemory);
  if (sessionMemory) writeIfAbsent(out, 'session_memory_compressor_config', sessionMemory);
  const dialogue = dialogueCompressorFormToBody(form.dialogueCompressor);
  if (dialogue) writeIfAbsent(out, 'dialogue_compressor_config', dialogue);
  const currentRound = roundCompressorFormToBody(
    form.currentRoundCompressor,
    RUNTIME_DEFAULTS.currentRoundKeepRecentMessages,
  );
  if (currentRound) writeIfAbsent(out, 'current_round_compressor_config', currentRound);
  const roundLevel = roundCompressorFormToBody(
    form.roundLevelCompressor,
    RUNTIME_DEFAULTS.roundLevelKeepRecentMessages,
  );
  if (roundLevel) writeIfAbsent(out, 'round_level_compressor_config', roundLevel);
  return out;
}

// ---------------------------------------------------------------------------
// 子Agent 转换
// ---------------------------------------------------------------------------

function subagentEntryFromBody(
  def: Omit<ReactSubagentEntry, 'key'>,
  value: unknown,
): ReactSubagentEntry {
  const v = asRecord(value);
  const rest: Record<string, unknown> = {};
  for (const [key, val] of Object.entries(v)) {
    if (key === 'enabled' || key === 'max_iterations') {
      // 与其它转换器一致：形态不可结构化接管时原样透传，避免保存时静默丢弃。
      const conforms = key === 'enabled' ? asTriBool(val) !== null : asNumberOrNull(val) !== null;
      if (!conforms && val !== null) rest[key] = val;
      continue;
    }
    rest[key] = val;
  }
  return {
    key: nextKey('subagent'),
    name: def.name,
    enabled: asTriBool(v.enabled) ?? false,
    maxIterations: asNumberOrNull(v.max_iterations),
    extraJson: stringifyOrEmpty(rest),
  };
}

// ---------------------------------------------------------------------------
// 顶层 body ↔ form 转换
// ---------------------------------------------------------------------------

export function reactBodyToFormState(body: Record<string, unknown>): ReactFormState {
  const b = asRecord(body);
  const rest: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(b)) {
    // 模型三键等历史遗留键一并落入 rest（自定义 JSON）原样透传，
    // 编辑已有模板时不再静默丢弃；新建模板由模型槽位机制天然不会产生这些键。
    if (RESERVED_EXTRA_KEYS.has(key)) {
      // 分组键（subagents/subagent_runtime/context_engine_config）非 object 形态时保留到
      // rest 原样透传，避免保存时静默丢弃；标量结构化键仍由表单字段接管。
      if ((SUBAGENT_KEYS.has(key) || key === CONTEXT_ENGINE_KEY) && !isPlainRecord(value)) {
        rest[key] = value;
      }
      // 已知数值标量键的非数字形态同样保留到 rest，避免保存时静默丢弃；
      // 用户在表单显式设置该字段时，结构化值覆盖原值。
      if (
        value !== undefined &&
        value !== null &&
        NUMBER_STRUCTURED_KEYS.has(key) &&
        asNumberOrNull(value) === null
      ) {
        rest[key] = value;
      }
      // skill_mode 仅支持枚举值；其它历史值保留到 rest 原样透传（写回时同键已存在则不覆盖）。
      if (key === 'skill_mode' && !isReactSkillMode(value)) {
        rest[key] = value;
      }
      continue;
    }
    rest[key] = value;
  }

  const subagentRuntime = asRecord(b.subagent_runtime);
  const subagentRuntimeRest: Record<string, unknown> = {};
  for (const [key, val] of Object.entries(subagentRuntime)) {
    if (key === 'enabled') continue;
    subagentRuntimeRest[key] = val;
  }

  const subagentsRaw = asRecord(b.subagents);
  const knownNames = new Set(DEFAULT_SUBAGENTS.map((s) => s.name));
  const subagents = DEFAULT_SUBAGENTS.map((def) => subagentEntryFromBody(def, subagentsRaw[def.name]));
  // 保留 body 里非默认的子 Agent 名称，避免编辑保存后丢失。
  for (const [name, val] of Object.entries(subagentsRaw)) {
    if (knownNames.has(name)) continue;
    subagents.push(
      subagentEntryFromBody({ name, enabled: false, maxIterations: null, extraJson: '' }, val),
    );
  }

  return {
    agentName: asString(b.agent_name, ''),
    skillMode: isReactSkillMode(b.skill_mode) ? b.skill_mode : 'all',
    completionTimeout: asNumberOrNull(b.completion_timeout),
    maxIterations: asNumberOrNull(b.max_iterations),
    subagentRuntimeEnabled: asTriBool(subagentRuntime.enabled) ?? false,
    subagentRuntimeExtraJson: stringifyOrEmpty(subagentRuntimeRest),
    subagents,
    contextEngine: contextEngineBodyToForm(b.context_engine_config),
    extraJson: stringifyOrEmpty(rest),
  };
}

export function reactFormStateToBody(form: ReactFormState): Record<string, unknown> {
  const rest = parseReactExtraJson(form.extraJson) ?? {};

  const body: Record<string, unknown> = { ...rest };

  if (form.agentName.trim()) body.agent_name = form.agentName.trim();
  // skill_mode 下拉两值之一，始终显式写入；rest 已保留非枚举历史值时不覆盖。
  writeIfAbsent(body, 'skill_mode', form.skillMode);
  if (form.completionTimeout !== null) body.completion_timeout = form.completionTimeout;
  if (form.maxIterations !== null) body.max_iterations = form.maxIterations;

  const subagentRuntimeBody: Record<string, unknown> = {
    ...parseJsonObject(form.subagentRuntimeExtraJson),
  };
  // enabled 两态开关：开/关均显式写入。
  subagentRuntimeBody.enabled = form.subagentRuntimeEnabled;
  // rest 已保留非对象形态的 subagent_runtime 历史值时不覆盖（表单无法接管该形态）。
  writeIfAbsent(body, 'subagent_runtime', subagentRuntimeBody);

  const subagents: Record<string, unknown> = {};
  for (const entry of form.subagents) {
    const name = entry.name.trim();
    if (!name) continue;
    const sub: Record<string, unknown> = { ...parseJsonObject(entry.extraJson) };
    // enabled 两态开关：开/关均显式写入；该子Agent其余键 JSON 已保留非布尔历史值时不覆盖。
    writeIfAbsent(sub, 'enabled', entry.enabled);
    if (entry.maxIterations !== null) sub.max_iterations = entry.maxIterations;
    if (Object.keys(sub).length) subagents[name] = sub;
  }
  // rest 已保留非对象形态的 subagents 历史值时不覆盖。
  if (Object.keys(subagents).length) writeIfAbsent(body, 'subagents', subagents);

  const contextEngineBody = contextEngineFormToBody(form.contextEngine);
  // rest 已保留非对象形态的 context_engine_config 历史值时不覆盖。
  writeIfAbsent(body, 'context_engine_config', contextEngineBody);

  return body;
}
