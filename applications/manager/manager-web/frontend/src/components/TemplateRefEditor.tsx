import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { HintTooltip } from './HintTooltip';
import { GuideLink } from './GuideLink';
import { useEditorPresentation, useInlineEditor } from './InlineEditorContext';
import { ReadOnlyEditorActions } from './Modal';
import { TemplateResourceEditor } from './TemplateResourceEditor';
import { bumpGuideRevision } from '../stores/guideStore';
import './AgentCapabilityCards.css';
import {
  TEMPLATE_REF_EDITOR_SLOTS,
  isMultiValueTemplateRefSlot,
  isTemplateRefEditorSlot,
  parseRefChain,
  type TemplateRefEditorSlot,
  type TemplateRefMap,
} from '../utils/templateRef';

import { loadTemplateOptions, type TemplateOption } from '../services/templateOptions';
export { loadTemplateOptions } from '../services/templateOptions';

/** 槽位 → 对应资源管理页路径（用于「前往 xxx 页添加配置」引导跳转） */
const SLOT_CONFIG_PATH: Record<string, string> = {
  default_model: '/model-templates',
  video_model: '/model-templates',
  audio_model: '/model-templates',
  vision_model: '/model-templates',
  image_gen_model: '/model-templates',
  embedding_model: '/embedding-templates',
  skill_prebuilt: '/skill-prebuilt-templates',
  expert_package: '/expert-package-templates',
  extension_config: '/extension-config-templates',
  mcp: '/mcp-templates',
  source_config: '/skill-prebuilt-templates?tab=sources',
  permissions: '/safety-guardrails',
  execution_guard: '/execution-guard-templates',
  advanced_config: '/advanced-config-templates',
  a2ui: '/a2ui-templates',
  recommendation: '/recommendation-templates',
  react: '/react-templates',
  // A2A 管理页暂隐藏：不展示「前往 A2A 管理」死链
};

/** 槽位 → 引导页面名称（用于「前往 {页面} 页面 →」链接文案） */
const SLOT_HINT_PAGE_KEY: Record<string, string> = {
  default_model: 'modelTemplate.title',
  video_model: 'modelTemplate.title',
  audio_model: 'modelTemplate.title',
  vision_model: 'modelTemplate.title',
  image_gen_model: 'modelTemplate.title',
  embedding_model: 'embeddingTemplate.title',
  skill_prebuilt: 'skillWhitelistTemplate.title',
  expert_package: 'expertPackageTemplate.title',
  extension_config: 'extensionTemplate.title',
  mcp: 'mcpTemplate.title',
  source_config: 'skillsHub.tabSources',
  permissions: 'safetyGuardrails.title',
  execution_guard: 'executionGuardrails.title',
  advanced_config: 'advancedConfigTemplates.title',
  a2ui: 'a2uiTemplates.title',
  recommendation: 'recommendationTemplates.title',
  react: 'reactTemplates.title',
};

function SelectChevron({ open = false }: { open?: boolean }) {
  return (
    <svg
      className={`h-4 w-4 shrink-0 text-muted transition-transform ${open ? 'rotate-180' : ''}`}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={2}
      aria-hidden
    >
      <path strokeLinecap="round" strokeLinejoin="round" d="M6 9l6 6 6-6" />
    </svg>
  );
}

interface TemplateRefEditorProps {
  label?: string;
  resourceLinksInNewTab?: boolean;
  collapseOptional?: boolean;
  optionalContent?: ReactNode;
  optionalSelectedCount?: number;
  expandOptional?: boolean;
  hint?: string;
  required?: boolean;
  /** 星号标注在指定槽位标签右侧（如 default_model），而非整体标题 */
  requiredSlots?: readonly string[];
  value: TemplateRefMap;
  onChange: (value: TemplateRefMap) => void;
}

function extractTemplateIds(refs: string[] | undefined): string[] {
  if (!refs?.length) return [];
  const seen = new Set<string>();
  const out: string[] = [];
  for (const ref of refs) {
    for (const segment of parseRefChain(ref).segments) {
      const id = segment.mode === 'template' ? segment.templateId.trim() : '';
      if (!id || seen.has(id)) continue;
      seen.add(id);
      out.push(id);
    }
  }
  return out;
}

function editorValueFromMap(value: TemplateRefMap): Record<TemplateRefEditorSlot, string[]> {
  const out = {} as Record<TemplateRefEditorSlot, string[]>;
  for (const slot of TEMPLATE_REF_EDITOR_SLOTS) {
    const ids = extractTemplateIds(value[slot]);
    out[slot] = isMultiValueTemplateRefSlot(slot) ? ids : ids.slice(0, 1);
  }
  return out;
}

function extraSlotsFromMap(value: TemplateRefMap): TemplateRefMap {
  const extra: TemplateRefMap = {};
  for (const [slot, refs] of Object.entries(value)) {
    if (slot === 'service_config') continue;
    if (!isTemplateRefEditorSlot(slot) && refs?.length) extra[slot] = refs;
  }
  return extra;
}

function serializeEditorValue(
  editor: Record<TemplateRefEditorSlot, string[]>,
  extra: TemplateRefMap,
): TemplateRefMap {
  const out: TemplateRefMap = { ...extra };
  for (const slot of TEMPLATE_REF_EDITOR_SLOTS) {
    const ids = editor[slot].map((id) => id.trim()).filter(Boolean);
    if (ids.length) out[slot] = ids;
    else delete out[slot];
  }
  return out;
}

function CheckboxSelect({
  options,
  selected,
  onChange,
  label,
  emptyMessage,
}: {
  label: string;
  emptyMessage: string;
  options: TemplateOption[];
  selected: string[];
  onChange: (ids: string[]) => void;
}) {
  const { t } = useTranslation();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const [popoverEl, setPopoverEl] = useState<HTMLDivElement | null>(null);
  const [open, setOpen] = useState(false);
  const optionIds = useMemo(() => new Set(options.map((o) => o.template_id)), [options]);
  const orphanIds = selected.filter((id) => !optionIds.has(id));
  const labelById = useMemo(() => {
    const map = new Map(options.map((o) => [o.template_id, o.label]));
    for (const id of orphanIds) map.set(id, id);
    return map;
  }, [options, orphanIds]);

  const positionPopover = useCallback(() => {
    const trigger = triggerRef.current;
    const el = popoverEl;
    if (!trigger || !el) return;
    const r = trigger.getBoundingClientRect();
    const maxH = 224;
    const spaceBelow = window.innerHeight - r.bottom;
    const openUp = spaceBelow < Math.min(maxH, 160) && r.top > spaceBelow;
    // 与触发器同宽，并限制不超过视口，避免长模型名把菜单撑出对话框
    const width = Math.max(0, Math.min(r.width, window.innerWidth - r.left - 16));
    el.style.inset = 'auto';
    el.style.margin = '0';
    el.style.left = `${r.left}px`;
    el.style.width = `${width}px`;
    el.style.maxWidth = `${width}px`;
    el.style.maxHeight = `${maxH}px`;
    if (openUp) {
      el.style.bottom = `${window.innerHeight - r.top + 4}px`;
      el.style.top = 'auto';
    } else {
      el.style.top = `${r.bottom + 4}px`;
      el.style.bottom = 'auto';
    }
  }, [popoverEl]);

  const close = useCallback(() => {
    const el = popoverEl;
    if (el && 'hidePopover' in el) {
      try {
        (el as HTMLElement).hidePopover();
      } catch {
        /* already closed */
      }
    }
    setOpen(false);
  }, [popoverEl]);

  const toggleOpen = () => {
    const el = popoverEl;
    if (el && 'showPopover' in el) {
      if (open) close();
      else {
        positionPopover();
        (el as HTMLElement).showPopover();
        setOpen(true);
      }
      return;
    }
    setOpen((v) => !v);
  };

  useEffect(() => {
    if (popoverEl && 'showPopover' in popoverEl) {
      popoverEl.setAttribute('popover', 'manual');
    }
  }, [popoverEl]);

  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (triggerRef.current?.contains(target) || popoverEl?.contains(target)) return;
      close();
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') close();
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    window.addEventListener('resize', positionPopover);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
      window.removeEventListener('resize', positionPopover);
    };
  }, [open, close, positionPopover, popoverEl]);

  const toggle = (id: string) => {
    if (options.some((option) => option.template_id === id && option.readOnly)) return;
    onChange(selected.includes(id) ? selected.filter((x) => x !== id) : [...selected, id]);
  };

  const display = selected.length
    ? selected.map((id) => labelById.get(id) ?? id).join(', ')
    : options.length ? t('policies.templateRef.none') : emptyMessage;
  const selectable = options.filter((option) => !option.readOnly || selected.includes(option.template_id));
  const items = [...orphanIds.map((id) => ({ template_id: id, label: id, readOnly: false })), ...selectable];

  return (
    <div className="relative w-full min-w-0 max-w-full">
      <button
        ref={triggerRef}
        type="button"
        className="select flex h-10 w-full min-w-0 max-w-full cursor-pointer items-center justify-between gap-2 overflow-hidden pr-3 text-left"
        onClick={toggleOpen}
        aria-expanded={open}
        aria-label={label}
      >
        <span className={`min-w-0 flex-1 overflow-hidden text-ellipsis whitespace-nowrap ${selected.length ? '' : 'text-muted'}`} title={selected.length ? display : undefined}>{display}</span>
        <SelectChevron open={open} />
      </button>
      <div
        ref={setPopoverEl}
        className="dropdown-menu-surface fixed z-[80] max-h-56 w-full min-w-0 overflow-x-hidden overflow-y-auto"
      >
        {items.length === 0 ? (
          <div className="px-3 py-2 text-xs text-muted">{emptyMessage}</div>
        ) : (
          items.map((opt) => (
            <label
              key={opt.template_id}
              className="dropdown-menu-option flex min-w-0 max-w-full items-center gap-2 overflow-hidden"
            >
              <input
                type="checkbox"
                className="shrink-0"
                checked={selected.includes(opt.template_id)}
                disabled={opt.readOnly}
                onChange={() => toggle(opt.template_id)}
              />
              <span className="min-w-0 flex-1 overflow-hidden text-ellipsis whitespace-nowrap" title={opt.label}>{opt.label}</span>
            </label>
          ))
        )}
      </div>
    </div>
  );
}

export function TemplateRefEditor({
  label,
  resourceLinksInNewTab = false,
  collapseOptional = false,
  optionalContent,
  optionalSelectedCount = 0,
  expandOptional = false,
  hint,
  required,
  requiredSlots,
  value,
  onChange,
}: TemplateRefEditorProps) {
  const { t, i18n } = useTranslation();
  const inline = useInlineEditor();
  const presentation = useEditorPresentation();
  const tr = (cn: string, en: string) => i18n.language.startsWith('zh') ? cn : en;
  const [editor, setEditor] = useState(() => editorValueFromMap(value));
  const extraSlotsRef = useRef<TemplateRefMap>(extraSlotsFromMap(value));
  const [templateOptions, setTemplateOptions] = useState<Record<string, TemplateOption[]>>({});
  const [loadingTemplates, setLoadingTemplates] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [revision, setRevision] = useState(0);
  const [optionalOpen, setOptionalOpen] = useState(false);
  const [resourceEditor, setResourceEditor] = useState<{ slot: TemplateRefEditorSlot; templateId?: string } | null>(null);
  useEffect(() => { if (expandOptional) setOptionalOpen(true); }, [expandOptional]);

  const emit = useCallback(
    (next: Record<TemplateRefEditorSlot, string[]>, changedSlot: TemplateRefEditorSlot) => {
      setEditor(next);
      // A selection edits only its own slot. Preserve imported fallback/dynamic
      // references in other slots instead of flattening them as a side effect.
      const serialized = serializeEditorValue(next, extraSlotsRef.current);
      const updated = { ...value };
      if (serialized[changedSlot]?.length) updated[changedSlot] = serialized[changedSlot];
      else delete updated[changedSlot];
      onChange(updated);
    },
    [onChange, value],
  );

  useEffect(() => {
    extraSlotsRef.current = extraSlotsFromMap(value);
    setEditor((current) => {
      const next = editorValueFromMap(value);
      return JSON.stringify(current) === JSON.stringify(next) ? current : next;
    });
  }, [value]);

  useEffect(() => {
    let cancelled = false;
    setLoadingTemplates(true);
    setLoadError(null);
    void loadTemplateOptions()
      .then((opts) => {
        if (!cancelled) setTemplateOptions(opts);
      })
      .catch((error: Error) => { if (!cancelled) setLoadError(error.message); })
      .finally(() => {
        if (!cancelled) setLoadingTemplates(false);
      });
    return () => {
      cancelled = true;
    };
  }, [revision]);

  const setSlotIds = (slot: TemplateRefEditorSlot, ids: string[]) => {
    emit({ ...editor, [slot]: ids }, slot);
  };
  const emptyMessage = loadingTemplates
    ? t('policies.templateRef.loadingTemplates')
    : loadError ? tr('模版加载失败，请刷新重试', 'Templates failed to load. Refresh to retry.')
      : tr('暂无可用模版', 'No templates available');
  const optionalHint = tr('按需添加模型、技能、工具与扩展能力。', 'Add models, skills, tools and extensions as needed.');

  const slotDescription: Record<TemplateRefEditorSlot, string> = {
    default_model: tr('选择 Agent 对话和推理可用的模型，可多选；用户面可在这些模型间切换，列表第一项为启动默认。', 'Select one or more models for Agent conversations and reasoning. Users can switch among them; the first item is the startup default.'),
    video_model: tr('为视频理解任务选择模型。', 'Choose a model for video understanding.'),
    audio_model: tr('为音频理解任务选择模型。', 'Choose a model for audio understanding.'),
    vision_model: tr('为图像理解任务选择模型。', 'Choose a model for image understanding.'),
    image_gen_model: tr('为图片生成任务选择模型。', 'Choose a model for image generation.'),
    skill_prebuilt: tr('选择 Agent 可使用的预置技能，可选择多个。', 'Select one or more prebuilt skills for this Agent.'),
    source_config: tr('选择技能源、连接器源等 SPI 源配置，可选择多个。已绑定的插件源仅保留显示。', 'Select skill and connector SPI source configs; multiple allowed. Bound plugin sources stay visible only.'),
    mcp: tr('选择 Agent 可调用的预置连接器，可选择多个。', 'Select one or more preset connectors for this Agent.'),
    permissions: tr('设置 Agent 调用工具时遵循的工具安全策略。', 'Set the tool safety policy for Agent tool calls.'),
    execution_guard: tr('设置模型输出打转、瞬时失败重试和工具循环断路。', 'Set repeat detection, transient retries, and the tool-loop circuit breaker.'),
    advanced_config: tr('启用渐进式工具、A4P、KV 亲和等运行时高级能力。', 'Enable progressive tools, A4P, KV affinity, and other advanced runtime options.'),
    a2ui: tr('选择一份 A2UI 配方，决定这个 Agent 是否向用户展示可交互界面。', 'Choose an A2UI recipe that decides whether this Agent shows an interactive UI.'),
    recommendation: tr('选择一份推荐配方，控制话题推荐与提示词等行为。', 'Choose a recommendation recipe for topic suggestions, prompts, and related behavior.'),
    react: tr('选择 Agent 使用的 React 运行策略模板（主 Agent、子 Agent、上下文引擎等）。', 'Choose the React runtime policy template (main agent, sub-agents, context engine, etc.) for this Agent.'),
    embedding_model: tr('选择文本向量化使用的模型。', 'Choose a model for text embeddings.'),
    expert_package: tr('选择随 Agent 一起发布的专家与专家团组合。', 'Choose the experts and groups published with this Agent.'),
    extension_config: tr('组合可复用的扩展配置，可选择多个。', 'Combine one or more reusable extension configurations.'),
  };
  const renderSlot = (slot: TemplateRefEditorSlot) => {
    const options = templateOptions[slot] ?? [];
    const selected = editor[slot] ?? [];
    const multi = isMultiValueTemplateRefSlot(slot);
    const configPath = SLOT_CONFIG_PATH[slot];
    const hintPageKey = SLOT_HINT_PAGE_KEY[slot];
    const title = t(`policies.templateRef.slots.${slot}`, { defaultValue: slot });
    const isRequired = requiredSlots?.includes(slot);
    return <section key={slot} className="agent-capability-card" aria-label={title}>
      <div className="agent-capability-card__header">
        <div className="agent-capability-card__heading"><strong>{title}{isRequired ? <span className="text-danger ml-1" aria-hidden="true">*</span> : ` · ${tr('可选', 'Optional')}`}</strong><p>{slotDescription[slot]}</p></div>
        {inline ? <button type="button" className="btn sm agent-capability-card__link" onClick={() => setResourceEditor({ slot })}>+ {tr('新建', 'New')}</button> : configPath && hintPageKey && (resourceLinksInNewTab
          ? <a href={`/manager${configPath}`} target="_blank" rel="noopener noreferrer" className="btn sm agent-capability-card__link">{t('guide.gotoPageLink', { page: t(hintPageKey) })} ↗</a>
          : <HintTooltip text={t('guide.gotoPageLink', { page: t(hintPageKey) })}><GuideLink page={t(hintPageKey)} to={configPath} className="btn sm agent-capability-card__link" /></HintTooltip>)}
      </div>
      {multi ? <CheckboxSelect label={title} emptyMessage={emptyMessage} options={options} selected={selected} onChange={(ids) => setSlotIds(slot, ids)} /> : <select
        className="select h-10 w-full" aria-label={title} value={selected[0] ?? ''}
        onChange={(e) => setSlotIds(slot, e.target.value ? [e.target.value] : [])}>
        <option value="" disabled={!options.length && !selected.length}>{options.length || selected.length ? t('policies.templateRef.none') : emptyMessage}</option>
        {selected[0] && !options.some((option) => option.template_id === selected[0]) && <option value={selected[0]}>{selected[0]}</option>}
        {options.map(option => <option key={option.template_id} value={option.template_id}>{option.label}</option>)}
      </select>}
      {inline && selected.length > 0 && <div className="mt-2 flex flex-wrap gap-2">
        {selected.map(id => <button key={id} type="button" className="btn ghost sm" onClick={() => setResourceEditor({ slot, templateId: id })}>
          {tr('查看详情', 'View details')}{multi ? ` · ${options.find(item => item.template_id === id)?.label ?? id}` : ''}
        </button>)}
      </div>}
    </section>;
  };
  const optionalCount = TEMPLATE_REF_EDITOR_SLOTS.filter(slot => !requiredSlots?.includes(slot) && value[slot]?.length).length + optionalSelectedCount;

  return (
    <div className="agent-capabilities">
      <div className="agent-capabilities__heading">
        <div><strong className="text-sm">{label ?? t('policies.templateRef.title')}{required && <span className="text-danger ml-0.5" aria-hidden="true">*</span>}</strong>{hint && <p className="text-xs text-muted mt-1">{hint}</p>}</div>
        <button type="button" className="btn sm" disabled={loadingTemplates} onClick={() => setRevision(v => v + 1)}>{t('common.refresh')}</button>
      </div>
      {resourceLinksInNewTab && !inline && <p className="text-xs text-muted">{t('agentTemplate.resourceTabHint')}</p>}
      {loadError && <div role="alert" className="text-danger text-sm">{t('errors.loadFailed', { detail: loadError })}</div>}
      {loadingTemplates && <div className="text-xs text-muted">{t('policies.templateRef.loadingTemplates')}</div>}
      {(collapseOptional ? TEMPLATE_REF_EDITOR_SLOTS.filter(slot => requiredSlots?.includes(slot)) : TEMPLATE_REF_EDITOR_SLOTS).map(renderSlot)}
      {collapseOptional ? <>
        <button type="button" className="agent-capabilities__toggle" aria-expanded={optionalOpen} onClick={() => setOptionalOpen(value => !value)}>
          <span className="agent-capabilities__toggle-copy"><strong>{t('agentTemplate.optionalResources')}</strong><small title={optionalHint}>{optionalHint}</small></span>
          <span className="agent-capabilities__toggle-state">{optionalCount > 0 && <span className="tag">{tr(`已配置 ${optionalCount} 项`, `${optionalCount} configured`)}</span>}<SelectChevron open={optionalOpen} /></span>
        </button>
        <div className="agent-capabilities__optional" hidden={!optionalOpen}>
          {TEMPLATE_REF_EDITOR_SLOTS.filter(slot => !requiredSlots?.includes(slot)).map(renderSlot)}
          {optionalContent}
        </div>
      </> : optionalContent}
      {inline && presentation.readOnly && <ReadOnlyEditorActions>
        {TEMPLATE_REF_EDITOR_SLOTS.filter(slot => editor[slot]?.length).map(slot => <div key={slot} className="inline-editor-linked-resources">
          <strong>{t(`policies.templateRef.slots.${slot}`, { defaultValue: slot })}</strong>
          {(editor[slot] ?? []).map(id => <button type="button" className="btn sm" key={id} onClick={() => setResourceEditor({ slot, templateId: id })}>{tr('查看详情', 'View details')} · {templateOptions[slot]?.find(item => item.template_id === id)?.label ?? id}</button>)}
        </div>)}
      </ReadOnlyEditorActions>}
      {resourceEditor && <TemplateResourceEditor key={`${resourceEditor.slot}:${resourceEditor.templateId ?? 'new'}`} {...resourceEditor}
        onClose={() => setResourceEditor(null)}
        onSaved={(id, name) => {
          const slot = resourceEditor.slot;
          setTemplateOptions(current => ({ ...current, [slot]: [...(current[slot] ?? []).filter(item => item.template_id !== id), { template_id: id, label: `${name} (${id})` }] }));
          setSlotIds(slot, isMultiValueTemplateRefSlot(slot) ? [...new Set([...(editor[slot] ?? []), id])] : [id]);
          setResourceEditor(null);
          setRevision(current => current + 1);
          bumpGuideRevision();
        }} />}
    </div>
  );
}
