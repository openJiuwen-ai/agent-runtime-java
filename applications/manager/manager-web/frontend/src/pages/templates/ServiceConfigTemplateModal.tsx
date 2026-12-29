/**
 * 运行时模板新建/编辑弹窗：基本信息、容器绑定与可折叠的高级参数。
 * 保存时后端创建或更新模板；容器配置在容器模板目录维护。
 * 普通编辑保留现有绑定与元数据。
 */
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { LimitedTextInput } from '../../components/LimitedTextInput';
import { Modal, ModalCancelButton, ReadOnlyEditorActions } from '../../components/Modal';
import { EditorPresentationProvider, useEditorPresentation, useInlineEditor } from '../../components/InlineEditorContext';
import { useFormDirty } from '../../hooks/useFormDirty';
import { ContainerTemplateApi, ServiceConfigTemplateApi, ApiError } from '../../services/api';
import { toast } from '../../stores/uiStore';
import { bumpGuideRevision } from '../../stores/guideStore';
import { ContainerTemplateModal } from './ContainerTemplateModal';
import './ServiceConfigTemplateModal.css';
import { INT32_MAX } from '../../utils/intBounds';
import { isValidUnixAbsPath } from '../../utils/path';
import { findUnsafeTextField } from '../../utils/safeText';
import { collectPages } from '../../utils/overview';
import {
  COMMON_TIMEZONES,
  foldPodLabelRows,
  intFieldProblem,
  normalizePeriodicRefreshTimes,
  runtimeTemplateForm,
  runtimeTemplateData,
  type IntFieldProblem,
  type RuntimeTemplateForm as FormState,
} from '../../utils/runtimeTemplateForm';
import { templateValidationMessage } from '../../utils/templateValidation';
import type {
  ContainerTemplate,
  ServiceConfigContainerBrief,
  ServiceConfigTemplate,
  ServiceConfigTemplateCreateBody,
} from '../../types';

const DEFAULTS = runtimeTemplateForm();

/** 临时隐藏「定期重建 AgentServer」配置项；恢复时改为 true。表单/保存逻辑保留。 */
const SHOW_PERIODIC_REFRESH_UI = true;

/** Integer fields of the capacity section: [form key, label i18n key, lower bound]. */
const INT_FIELDS = [
  ['min_idle_pods', 'minIdlePods', 0],
  ['pod_concurrency', 'podConcurrency', 1],
  ['scope_concurrency', 'scopeConcurrency', 1],
  ['pod_ttl', 'podTtl', 1],
  ['session_ttl', 'sessionTtl', 1],
  ['message_timeout', 'messageTimeout', 1],
  ['ready_timeout', 'readyTimeout', 1],
  ['ready_poll_interval', 'readyPollInterval', 1],
] as const;

function parseJsonArray(text: string): { ok: true; value?: Record<string, unknown>[] } | { ok: false } {
  const trimmed = text.trim();
  if (!trimmed) return { ok: true, value: undefined };
  try {
    const parsed = JSON.parse(trimmed) as unknown;
    if (!Array.isArray(parsed)) return { ok: false };
    if (!parsed.every((item) => item != null && typeof item === 'object' && !Array.isArray(item))) {
      return { ok: false };
    }
    return { ok: true, value: parsed as Record<string, unknown>[] };
  } catch {
    return { ok: false };
  }
}

function FieldLabel({ children, required }: { children: ReactNode; required?: boolean }) {
  return (
    <label className="label">
      {children}
      {required && (
        <span className="text-danger ml-0.5" aria-hidden="true">
          *
        </span>
      )}
    </label>
  );
}

function FieldError({ id, children }: { id: string; children: ReactNode }) {
  return (
    <p id={id} className="runtime-template-field__error" role="alert">
      {children}
    </p>
  );
}

/** 字段含义 + 表单实际校验的取值范围 */
function IntFieldHint({ id, hint, range }: { id: string; hint: string; range: string }) {
  return (
    <p id={id} className="runtime-template-field__hint">
      {hint}
      <br />
      {range}
    </p>
  );
}

function GroupLabel({ children, hint }: { children: ReactNode; hint?: string }) {
  return (
    <div className="runtime-template-group-label">
      <h3>{children}</h3>
      {hint && <p>{hint}</p>}
    </div>
  );
}

/** 容器模板绑定选择器 + 摘要展示（主容器 / SideCar 共用） */
function ContainerBindingSelect({
  label,
  templates,
  value,
  onChange,
  onView,
  onCreate,
  invalid,
}: {
  label: string;
  templates: ServiceConfigContainerBrief[];
  value: string;
  onChange: (containerId: string) => void;
  onView?: () => void;
  onCreate?: () => void;
  invalid?: boolean;
}) {
  const { t } = useTranslation();
  const selected = templates.find((tpl) => tpl.container_id === value);
  return (
    <div className="runtime-template-binding">
      <select className="select" aria-label={label} aria-invalid={invalid || undefined} value={value} onChange={(e) => onChange(e.target.value)}>
        <option value="">{t('serviceConfigTemplate.bindingPlaceholder')}</option>
        {templates.map((tpl) => (
          <option key={tpl.container_id} value={tpl.container_id}>
            {tpl.template_name}（{tpl.container_id}）
          </option>
        ))}
      </select>
      {(onView || onCreate) && <div className="mt-2 flex flex-wrap gap-2">
        {onView && selected && <button type="button" className="btn ghost sm" onClick={onView}>{t('common.view', { defaultValue: '查看详情' })}</button>}
        {onCreate && <button type="button" className="btn sm" onClick={onCreate}>+ {t('containerTemplate.new')}</button>}
      </div>}
      {selected && (
        <div className="runtime-template-binding__summary">
          <div className="flex flex-wrap gap-x-6 gap-y-1">
            <span>
              <span className="text-muted">{t('serviceConfigTemplate.bindingSummaryContainerId')}：</span>
              <span className="mono">{selected.container_id}</span>
            </span>
            <span>
              <span className="text-muted">{t('serviceConfigTemplate.bindingSummaryImage')}：</span>
              <span className="mono break-all">{selected.image || '—'}</span>
            </span>
          </div>
        </div>
      )}
    </div>
  );
}

interface Props {
  open: boolean;
  /** 编辑目标；null = 新建 */
  template: ServiceConfigTemplate | null;
  copyFrom?: ServiceConfigTemplate;
  onClose: () => void;
  onSaved: (saved: ServiceConfigTemplate) => void;
}

export function ServiceConfigTemplateModal({ open, template, copyFrom, onClose, onSaved }: Props) {
  const { t, i18n } = useTranslation();
  const inline = useInlineEditor();
  const presentation = useEditorPresentation();
  const tr = (cn: string, en: string) => i18n.language.startsWith('zh') ? cn : en;
  const { markClean, isDirty } = useFormDirty(open);
  const [form, setForm] = useState<FormState>(() => runtimeTemplateForm());
  const [saving, setSaving] = useState(false);
  const [templateData, setTemplateData] = useState<Record<string, unknown>>();
  /** 容器模板目录（绑定选择器数据源） */
  const [catalogContainers, setCatalogContainers] = useState<ContainerTemplate[]>([]);
  const containerOptions = catalogContainers;
  const [containerModalOpen, setContainerModalOpen] = useState(false);
  const [containerSource, setContainerSource] = useState<ContainerTemplate | null>(null);
  const [containerMode, setContainerMode] = useState<'create' | 'view' | 'copy'>('create');
  const [containerTarget, setContainerTarget] = useState<number | null>(null);
  const fieldsRef = useRef<HTMLFieldSetElement>(null);
  const fieldId = useId();
  /** 必填字段的行内错误在首次保存失败后才出现，之后随输入实时更新 */
  const [attempted, setAttempted] = useState(false);

  const createContainer = (target: number | null = null) => {
    setContainerSource(null);
    setContainerTarget(target);
    setContainerMode('create');
    setContainerModalOpen(true);
  };
  const viewContainer = async (containerId: string, target: number | null = null) => {
    const selected = containerOptions.find(item => item.container_id === containerId);
    if (!selected?.template_id) return;
    try {
      const source = await ContainerTemplateApi.get(selected.template_id);
      setContainerSource(source);
      setContainerTarget(target);
      setContainerMode('view');
      setContainerModalOpen(true);
    } catch (failure) {
      toast('danger', t('errors.loadFailed', { detail: failure instanceof ApiError ? failure.detail : (failure as Error).message }));
    }
  };

  useEffect(() => { if (!open) setContainerModalOpen(false); }, [open]);

  useEffect(() => {
    if (!open) return;
    let cancelled = false;
    void collectPages((page, page_size) => ContainerTemplateApi.list({ page, page_size }))
      .then((r) => {
        if (!cancelled) setCatalogContainers(r);
      })
      .catch(() => {
        if (!cancelled) setCatalogContainers([]);
      });
    return () => {
      cancelled = true;
    };
  }, [open]);

  useEffect(() => {
    setAttempted(false);
    if (!open) return;
    const sourceTemplate = template ?? copyFrom;
    const next = runtimeTemplateForm(sourceTemplate);
    if (!template && copyFrom) next.template_name = `${next.template_name.slice(0, 117)} - copy`;
    setForm(next);
    setTemplateData(runtimeTemplateData(sourceTemplate?.data));
    markClean(next);
  }, [open, template, copyFrom, markClean]);

  const update = <K extends keyof FormState>(key: K, value: FormState[K]) =>
    setForm((current) => ({ ...current, [key]: value }));

  /** initContainer 有序子集（去空、去重，保持列表序 = 启动顺序） */
  const initOrder = [...new Set(form.init_sidecar_ids.map((id) => id.trim()).filter(Boolean))];
  const containerLabel = (containerId: string) =>
    containerOptions.find((tpl) => tpl.container_id === containerId)?.template_name ?? containerId;

  /** sidecar 行容器变更：联动改名/移除 init 标记（有序子集始终是 sidecars 的子集） */
  const setSidecarId = (index: number, containerId: string) => {
    setForm((current) => {
      const previous = (current.sidecar_ids[index] ?? '').trim();
      const nextKey = containerId.trim();
      let init_sidecar_ids = current.init_sidecar_ids;
      if (previous && init_sidecar_ids.includes(previous)) {
        init_sidecar_ids = nextKey
          ? init_sidecar_ids.map((value) => (value === previous ? nextKey : value))
          : init_sidecar_ids.filter((value) => value !== previous);
      }
      return { ...current, sidecar_ids: current.sidecar_ids.map((v, i) => (i === index ? containerId : v)), init_sidecar_ids };
    });
  };

  /** initContainer 勾选：选中追加到子集尾部（最低优先创建），取消即移除 */
  const toggleInit = (containerId: string, checked: boolean) => {
    const key = containerId.trim();
    if (!key) return;
    setForm((current) => {
      const rest = current.init_sidecar_ids.filter((value) => value.trim() !== key);
      return { ...current, init_sidecar_ids: checked ? [...rest, key] : rest };
    });
  };

  /** 优先创建顺序：把该容器移到目标位（其余 init 相对顺序不变） */
  const reorderInit = (containerId: string, position: number) => {
    setForm((current) => {
      const list = current.init_sidecar_ids.filter((value) => value.trim() !== containerId);
      const target = Math.max(0, Math.min(position, list.length));
      list.splice(target, 0, containerId);
      return { ...current, init_sidecar_ids: list };
    });
  };

  /** sidecar 行移除：同步移除其 init 标记 */
  const removeSidecar = (index: number) => {
    setForm((current) => {
      const key = (current.sidecar_ids[index] ?? '').trim();
      return {
        ...current,
        sidecar_ids: current.sidecar_ids.filter((_, i) => i !== index),
        init_sidecar_ids: key ? current.init_sidecar_ids.filter((value) => value.trim() !== key) : current.init_sidecar_ids,
      };
    });
  };

  const requiredText = (field: string) => t('serviceConfigTemplate.fieldRequired', { field });
  const outOfRangeText = (field: string, min: number) => t('serviceConfigTemplate.numberOutOfRange', { field, min, max: INT32_MAX });
  const intProblemText = (label: string, min: number, problem: IntFieldProblem) => {
    const field = t(`serviceConfigTemplate.${label}`);
    return problem === 'missing' ? requiredText(field) : outOfRangeText(field, min);
  };
  const mainMissingText = t('serviceConfigTemplate.bindingMissingWarn', { role: t('serviceConfigTemplate.mainContainerBinding') });

  /** 拦截保存：提示、展开所在折叠区并把焦点移到出错字段 */
  const reject = (key: string, message: string) => {
    setAttempted(true);
    const field = fieldsRef.current?.querySelector<HTMLElement>(`[data-field="${key}"]`);
    const control = field?.querySelector<HTMLElement>('input, select, textarea');
    control?.closest('details')?.setAttribute('open', '');
    control?.focus();
    toast('warn', message);
  };

  const submit = async () => {
    if (!form.template_name.trim()) {
      reject('template_name', requiredText(t('serviceConfigTemplate.templateName')));
      return;
    }
    if (!form.main_container_id.trim()) {
      reject('main_container_id', mainMissingText);
      return;
    }
    if (form.sidecar_ids.some((id) => !id.trim())) {
      toast('warn', t('serviceConfigTemplate.sidecarRowMissing'));
      return;
    }
    const mainId = form.main_container_id.trim();
    const sidecarIds = form.sidecar_ids.map((id) => id.trim());
    if (new Set(sidecarIds).size !== sidecarIds.length || sidecarIds.includes(mainId)) {
      toast('warn', t('serviceConfigTemplate.containerIdConflict'));
      return;
    }
    // initContainer 装配标记：提交前收敛为「已绑定 sidecar 的有序子集」
    // （行变更处理函数已同步，此处兜底过滤失效引用）
    const initSidecarIds = [...new Set(initOrder)].filter((id) => sidecarIds.includes(id));
    for (const [key, label, min] of INT_FIELDS) {
      const problem = intFieldProblem(form[key], min);
      if (problem) {
        reject(key, intProblemText(label, min, problem));
        return;
      }
    }
    if (form.sse_path.trim() && !isValidUnixAbsPath(form.sse_path.trim())) {
      reject('sse_path', t('serviceConfigTemplate.pathInvalid', { field: t('serviceConfigTemplate.ssePath') }));
      return;
    }
    const volumes = parseJsonArray(form.volumes_json);
    if (!volumes.ok) {
      reject('volumes_json', t('serviceConfigTemplate.jsonArrayInvalid', { field: t('serviceConfigTemplate.volumes') }));
      return;
    }
    const foldedLabels = foldPodLabelRows(form.pod_labels_rows);
    if (foldedLabels.error === 'duplicate') {
      reject('pod_labels', t('serviceConfigTemplate.podLabelDuplicate', { key: foldedLabels.badKey }));
      return;
    }
    if (foldedLabels.error === 'reserved') {
      reject('pod_labels', t('serviceConfigTemplate.podLabelReserved', { key: foldedLabels.badKey }));
      return;
    }
    if (foldedLabels.error === 'forbidden_prefix') {
      reject('pod_labels', t('serviceConfigTemplate.podLabelForbiddenPrefix', { key: foldedLabels.badKey }));
      return;
    }
    if (form.fs_group.trim() && intFieldProblem(form.fs_group, 0)) {
      reject('fs_group', outOfRangeText(t('serviceConfigTemplate.fsGroup'), 0));
      return;
    }
    const unsafe = findUnsafeTextField([
      { label: t('serviceConfigTemplate.templateName'), value: form.template_name },
      { label: t('serviceConfigTemplate.templateDescription'), value: form.description },
      { label: t('serviceConfigTemplate.podName'), value: form.pod_name },
    ]);
    if (unsafe) {
      toast('warn', t('serviceConfigTemplate.unsafeText', { field: unsafe }));
      return;
    }

    const refreshTimes = normalizePeriodicRefreshTimes(form.periodic_refresh_times);
    if (refreshTimes.invalid.length) {
      toast('warn', t('serviceConfigTemplate.periodicRefreshTimeInvalid', {
        value: refreshTimes.invalid[0],
      }));
      return;
    }
    if (form.periodic_refresh_enabled && refreshTimes.times.length === 0) {
      toast('warn', t('serviceConfigTemplate.periodicRefreshTimesRequired'));
      return;
    }
    const tz = form.periodic_refresh_timezone.trim() || 'Asia/Shanghai';
    if (form.periodic_refresh_enabled && !tz) {
      toast('warn', t('serviceConfigTemplate.periodicRefreshTimezoneRequired'));
      return;
    }

    const body: ServiceConfigTemplateCreateBody = {
      template_name: form.template_name.trim(),
      namespace: form.namespace,
      description: form.description.trim() || null,
      node_name: form.node_name.trim() || null,
      fs_group: form.fs_group.trim() ? Number(form.fs_group) : null,
      pod_name: form.pod_name.trim() || 'agentserver',
      sse_path: form.sse_path.trim() || '/api/v1/events/stream',
      kubeconfig: form.kubeconfig.trim() || null,
      ready_timeout: Number(form.ready_timeout),
      ready_poll_interval: Number(form.ready_poll_interval),
      main_container_id: mainId,
      sidecar_container_ids: sidecarIds,
      init_sidecar_container_ids: initSidecarIds.length ? initSidecarIds : null,
      volumes: volumes.value ?? [],
      pod_labels: foldedLabels.labels,
      min_idle_pods: Number(form.min_idle_pods),
      pod_concurrency: Number(form.pod_concurrency),
      pod_ttl: Number(form.pod_ttl),
      message_timeout: Number(form.message_timeout),
      scope_concurrency: Number(form.scope_concurrency),
      session_ttl: Number(form.session_ttl),
      periodic_refresh_enabled: form.periodic_refresh_enabled,
      periodic_refresh_times: refreshTimes.times,
      periodic_refresh_timezone: tz,
      enabled: template ? template.enabled : form.enabled,
      data: templateData,
    };

    setSaving(true);
    try {
      const saved = template
        ? await ServiceConfigTemplateApi.update(template.template_id, body)
        : await ServiceConfigTemplateApi.create(body);
      toast('success', t('success.saved'));
      onSaved(saved);
    } catch (e) {
      const localized = templateValidationMessage(e, t);
      toast(
        'danger',
        localized
          ?? t('errors.saveFailed', {
            detail: e instanceof ApiError ? e.detail : (e as Error).message,
          }),
      );
    } finally {
      setSaving(false);
    }
  };

  const nameMissing = attempted && !form.template_name.trim();
  const mainMissing = attempted && !form.main_container_id.trim();

  return (
    <>
      <Modal
        open={open && !containerModalOpen}
        title={template ? t('serviceConfigTemplate.edit') : t('serviceConfigTemplate.new')}
        onClose={onClose}
        dirty={isDirty(form)}
        size="lg"
        footer={
          <>
            <ModalCancelButton />
            <button className="btn primary" onClick={() => void submit()} disabled={saving}>
              {saving ? t('common.loading') : t('common.save')}
            </button>
          </>
        }
      >
        <div className="runtime-template-form">
          <fieldset ref={fieldsRef} className="runtime-template-form__fields" disabled={saving}>
            <section className="runtime-template-section">
              <GroupLabel>{t('serviceConfigTemplate.basicInfo')}</GroupLabel>
              <div className="runtime-template-grid">
                <div className="runtime-template-field" data-field="template_name">
                  <FieldLabel required>{t('serviceConfigTemplate.templateName')}</FieldLabel>
                  <LimitedTextInput
                    ariaLabel={t('serviceConfigTemplate.templateName')}
                    value={form.template_name}
                    maxLength={128}
                    required
                    ariaInvalid={nameMissing}
                    onChange={(v) => update('template_name', v)}
                  />
                  {nameMissing && (
                    <FieldError id={`${fieldId}-template_name`}>{requiredText(t('serviceConfigTemplate.templateName'))}</FieldError>
                  )}
                </div>
                <div className="runtime-template-field">
                  <FieldLabel>{t('serviceConfigTemplate.templateDescription')}</FieldLabel>
                  <LimitedTextInput
                    ariaLabel={t('serviceConfigTemplate.templateDescription')}
                    value={form.description}
                    maxLength={512}
                    onChange={(v) => update('description', v)}
                  />
                </div>
              </div>
            </section>

            <section className="runtime-template-section">
              <div className="runtime-template-section__heading">
                <GroupLabel hint={t('serviceConfigTemplate.containerSetupHint')}>
                  {t('serviceConfigTemplate.containerSetup')}
                </GroupLabel>
                {!inline && <button type="button" className="btn sm" onClick={() => createContainer()}>
                  + {t('containerTemplate.new')}
                </button>}
              </div>
              <div className="runtime-template-field" data-field="main_container_id">
                <FieldLabel required>{t('serviceConfigTemplate.mainContainerBinding')}</FieldLabel>
                <ContainerBindingSelect
                  label={t('serviceConfigTemplate.mainContainerBinding')}
                  templates={containerOptions}
                  value={form.main_container_id}
                  invalid={mainMissing}
                  onChange={(containerId) => update('main_container_id', containerId)}
                  onView={inline && catalogContainers.some(item => item.container_id === form.main_container_id) ? () => void viewContainer(form.main_container_id) : undefined}
                  onCreate={inline ? () => createContainer() : undefined}
                />
                {mainMissing && <FieldError id={`${fieldId}-main_container_id`}>{mainMissingText}</FieldError>}
                {form.main_container_id && !containerOptions.some((tpl) => tpl.container_id === form.main_container_id) && (
                  <p className="runtime-template-field__hint text-warning">
                    {t('serviceConfigTemplate.bindingNotFoundWarn', { id: form.main_container_id })}
                  </p>
                )}
              </div>
              <details className="runtime-template-disclosure runtime-template-disclosure--nested" open={form.sidecar_ids.length > 0 || undefined}>
                <summary>
                  <span className="runtime-template-disclosure__title">{t('serviceConfigTemplate.sidecarContainerBinding')}</span>
                  <span className="runtime-template-disclosure__meta">
                    {form.sidecar_ids.length ? t('serviceConfigTemplate.selectedContainers', { count: form.sidecar_ids.length }) : t('common.optional')}
                  </span>
                </summary>
                <div className="runtime-template-disclosure__body">
                  {form.sidecar_ids.length === 0 && <p className="runtime-template-field__hint">{t('serviceConfigTemplate.sidecarListEmpty')}</p>}
                  {form.sidecar_ids.map((id, index) => {
                    const key = id.trim();
                    const rowInit = Boolean(key && initOrder.includes(key));
                    return (
                    <div key={index} className="runtime-template-sidecar">
                      <div className="runtime-template-sidecar__selection">
                        <ContainerBindingSelect
                          label={`${t('serviceConfigTemplate.sidecarContainerBinding')} ${index + 1}`}
                          templates={containerOptions}
                          value={id}
                          onChange={(containerId) => setSidecarId(index, containerId)}
                          onView={inline && catalogContainers.some(item => item.container_id === id) ? () => void viewContainer(id, index) : undefined}
                          onCreate={inline ? () => createContainer(index) : undefined}
                        />
                        {id && !containerOptions.some((tpl) => tpl.container_id === id) && (
                          <p className="runtime-template-field__hint text-warning">{t('serviceConfigTemplate.bindingNotFoundWarn', { id })}</p>
                        )}
                        <div className="runtime-template-init-mark">
                          <label className="container-template-check" htmlFor={`${fieldId}-init-${index}`}>
                            <input
                              id={`${fieldId}-init-${index}`}
                              type="checkbox"
                              checked={rowInit}
                              disabled={!key}
                              onChange={(event) => toggleInit(key, event.target.checked)}
                            />
                            {t('serviceConfigTemplate.initContainerMark')}
                          </label>
                          <p className="runtime-template-field__hint">{t('serviceConfigTemplate.initContainerHint')}</p>
                        </div>
                        {rowInit && initOrder.length > 1 && (
                          <div className="runtime-template-init-order" data-field={`init_order_${index}`}>
                            <label className="label" htmlFor={`${fieldId}-init-order-${index}`}>{t('serviceConfigTemplate.initOrderLabel')}</label>
                            <select
                              id={`${fieldId}-init-order-${index}`}
                              className="select"
                              aria-label={t('serviceConfigTemplate.initOrderLabel')}
                              value={String(initOrder.indexOf(key))}
                              onChange={(event) => reorderInit(key, Number(event.target.value))}
                            >
                              {initOrder.map((initId, position) => (
                                <option key={initId} value={position}>{position + 1} · {containerLabel(initId)}</option>
                              ))}
                            </select>
                            <p className="runtime-template-field__hint">{t('serviceConfigTemplate.initOrderHint')}</p>
                          </div>
                        )}
                      </div>
                      <button type="button" className="btn sm danger" onClick={() => removeSidecar(index)}>
                        {t('serviceConfigTemplate.sidecarListRemove')}
                      </button>
                    </div>
                    );
                  })}
                  <button type="button" className="btn sm runtime-template-add-sidecar" onClick={() => update('sidecar_ids', [...form.sidecar_ids, ''])}>
                    + {t('serviceConfigTemplate.sidecarListAdd')}
                  </button>
                </div>
              </details>
            </section>

            <details className="runtime-template-disclosure">
              <summary>
                <span className="runtime-template-disclosure__title">{t('redesign.capacityTimeout')}</span>
                <span className="runtime-template-disclosure__meta">{t('serviceConfigTemplate.adjustAsNeeded')}</span>
              </summary>
              <div className="runtime-template-disclosure__body runtime-template-grid">
                {INT_FIELDS.map(([key, label, min]) => {
                  const field = t(`serviceConfigTemplate.${label}`);
                  const problem = attempted ? intFieldProblem(form[key], min) : null;
                  return (
                    <div key={key} className="runtime-template-field" data-field={key}>
                      <FieldLabel required>{field}</FieldLabel>
                      <input
                        className="input"
                        aria-label={field}
                        aria-invalid={problem ? true : undefined}
                        aria-describedby={problem ? `${fieldId}-${key}-hint ${fieldId}-${key}-error` : `${fieldId}-${key}-hint`}
                        type="number"
                        min={min}
                        max={INT32_MAX}
                        step={1}
                        required
                        value={form[key]}
                        onChange={(e) => update(key, e.target.value)}
                      />
                      <IntFieldHint
                        id={`${fieldId}-${key}-hint`}
                        hint={t(`serviceConfigTemplate.${label}Hint`)}
                        range={t('serviceConfigTemplate.intFieldRange', { min, max: INT32_MAX, defaultValue: DEFAULTS[key] })}
                      />
                      {problem && (
                        <FieldError id={`${fieldId}-${key}-error`}>{intProblemText(label, min, problem)}</FieldError>
                      )}
                    </div>
                  );
                })}
              </div>
            </details>

            <details className="runtime-template-disclosure">
              <summary>
                <span className="runtime-template-disclosure__title">{t('serviceConfigTemplate.deploymentStorage')}</span>
                <span className="runtime-template-disclosure__meta">{t('serviceConfigTemplate.advancedParameters')}</span>
              </summary>
              <div className="runtime-template-disclosure__body runtime-template-grid">
                <div className="runtime-template-field">
                  <FieldLabel>{t('serviceConfigTemplate.nodeName')}</FieldLabel>
                  <LimitedTextInput ariaLabel={t('serviceConfigTemplate.nodeName')} value={form.node_name} maxLength={128} onChange={(v) => update('node_name', v)} />
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.nodeNameHint')}</p>
                </div>
                <div className="runtime-template-field" data-field="fs_group">
                  <FieldLabel>{t('serviceConfigTemplate.fsGroup')}</FieldLabel>
                  <input className="input" aria-label={t('serviceConfigTemplate.fsGroup')} type="number" min={0} max={INT32_MAX} step={1} value={form.fs_group} onChange={(e) => update('fs_group', e.target.value)} />
                  <IntFieldHint
                    id={`${fieldId}-fs_group-hint`}
                    hint={t('serviceConfigTemplate.fsGroupHint')}
                    range={t('serviceConfigTemplate.intFieldRangeOptional', { min: 0, max: INT32_MAX })}
                  />
                </div>
                <div className="runtime-template-field">
                  <FieldLabel>{t('serviceConfigTemplate.podName')}</FieldLabel>
                  <LimitedTextInput ariaLabel={t('serviceConfigTemplate.podName')} value={form.pod_name} maxLength={128} onChange={(v) => update('pod_name', v)} />
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.podNameHint')}</p>
                </div>
                <div className="runtime-template-field" data-field="sse_path">
                  <FieldLabel>{t('serviceConfigTemplate.ssePath')}</FieldLabel>
                  <input className="input" aria-label={t('serviceConfigTemplate.ssePath')} value={form.sse_path} maxLength={128} onChange={(e) => update('sse_path', e.target.value)} />
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.ssePathHint')}</p>
                </div>
                <div className="runtime-template-field runtime-template-field--wide">
                  <FieldLabel>{t('serviceConfigTemplate.kubeconfig')}</FieldLabel>
                  <LimitedTextInput ariaLabel={t('serviceConfigTemplate.kubeconfig')} value={form.kubeconfig} maxLength={512} onChange={(v) => update('kubeconfig', v)} />
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.kubeconfigHint')}</p>
                </div>
                <div className="runtime-template-field runtime-template-field--wide" data-field="volumes_json">
                  <FieldLabel>{t('serviceConfigTemplate.volumes')}</FieldLabel>
                  <textarea
                    className="input runtime-template-json"
                    aria-label={t('serviceConfigTemplate.volumes')}
                    placeholder='[{"name":"data","persistentVolumeClaim":{"claimName":"jiuwenswarm-pvc"}}]'
                    value={form.volumes_json}
                    onChange={(e) => update('volumes_json', e.target.value)}
                  />
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.volumesHint')}</p>
                </div>

                <div className="runtime-template-field runtime-template-field--wide" data-field="pod_labels">
                  <FieldLabel>{t('serviceConfigTemplate.podLabels')}</FieldLabel>
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.podLabelsHint')}</p>
                  {form.pod_labels_rows.map((row, index) => (
                    <div key={index} className="runtime-template-sidecar">
                      <input
                        className="input"
                        aria-label={t('serviceConfigTemplate.podLabelKey')}
                        placeholder={t('serviceConfigTemplate.podLabelKey')}
                        value={row.key}
                        onChange={(e) => {
                          const next = [...form.pod_labels_rows];
                          next[index] = { ...next[index], key: e.target.value };
                          update('pod_labels_rows', next);
                        }}
                      />
                      <input
                        className="input"
                        aria-label={t('serviceConfigTemplate.podLabelValue')}
                        placeholder={t('serviceConfigTemplate.podLabelValue')}
                        value={row.value}
                        onChange={(e) => {
                          const next = [...form.pod_labels_rows];
                          next[index] = { ...next[index], value: e.target.value };
                          update('pod_labels_rows', next);
                        }}
                      />
                      <button
                        type="button"
                        className="btn sm danger"
                        onClick={() => update(
                          'pod_labels_rows',
                          form.pod_labels_rows.filter((_, i) => i !== index),
                        )}
                      >
                        {t('serviceConfigTemplate.podLabelRemove')}
                      </button>
                    </div>
                  ))}
                  <button
                    type="button"
                    className="btn sm"
                    onClick={() => update('pod_labels_rows', [...form.pod_labels_rows, { key: '', value: '' }])}
                  >
                    + {t('serviceConfigTemplate.addPodLabel')}
                  </button>
                </div>

                {SHOW_PERIODIC_REFRESH_UI && (
                <div className="runtime-template-field runtime-template-field--wide" data-field="periodic_refresh">
                  <label className="label runtime-template-checkbox">
                    <input
                      type="checkbox"
                      checked={form.periodic_refresh_enabled}
                      onChange={(e) => update('periodic_refresh_enabled', e.target.checked)}
                    />
                    {t('serviceConfigTemplate.periodicRefreshEnabled')}
                  </label>
                  <p className="runtime-template-field__hint">{t('serviceConfigTemplate.periodicRefreshHint')}</p>
                  <fieldset disabled={!form.periodic_refresh_enabled} className="runtime-template-periodic">
                    <div className="runtime-template-field">
                      <FieldLabel required={form.periodic_refresh_enabled}>
                        {t('serviceConfigTemplate.periodicRefreshTimezone')}
                      </FieldLabel>
                      <input
                        className="input"
                        list={`${fieldId}-tz-list`}
                        aria-label={t('serviceConfigTemplate.periodicRefreshTimezone')}
                        value={form.periodic_refresh_timezone}
                        onChange={(e) => update('periodic_refresh_timezone', e.target.value)}
                        placeholder="Asia/Shanghai"
                      />
                      <datalist id={`${fieldId}-tz-list`}>
                        {COMMON_TIMEZONES.map((tz) => (
                          <option key={tz} value={tz} />
                        ))}
                      </datalist>
                      <p className="runtime-template-field__hint">{t('serviceConfigTemplate.periodicRefreshTimezoneHint')}</p>
                    </div>
                    <div className="runtime-template-field">
                      <FieldLabel required={form.periodic_refresh_enabled}>
                        {t('serviceConfigTemplate.periodicRefreshTimes')}
                      </FieldLabel>
                      {form.periodic_refresh_times.map((slot, index) => (
                        <div key={index} className="runtime-template-sidecar">
                          <input
                            className="input"
                            aria-label={`${t('serviceConfigTemplate.periodicRefreshTimes')} ${index + 1}`}
                            value={slot}
                            placeholder="01:00"
                            onChange={(e) => {
                              const next = [...form.periodic_refresh_times];
                              next[index] = e.target.value;
                              update('periodic_refresh_times', next);
                            }}
                          />
                          <button
                            type="button"
                            className="btn sm danger"
                            disabled={form.periodic_refresh_times.length <= 1}
                            onClick={() => update(
                              'periodic_refresh_times',
                              form.periodic_refresh_times.filter((_, i) => i !== index),
                            )}
                          >
                            {t('serviceConfigTemplate.periodicRefreshTimeRemove')}
                          </button>
                        </div>
                      ))}
                      <button
                        type="button"
                        className="btn sm"
                        onClick={() => update('periodic_refresh_times', [...form.periodic_refresh_times, ''])}
                      >
                        + {t('serviceConfigTemplate.periodicRefreshTimeAdd')}
                      </button>
                      <p className="runtime-template-field__hint">{t('serviceConfigTemplate.periodicRefreshTimesHint')}</p>
                    </div>
                  </fieldset>
                </div>
                )}
              </div>
            </details>
          </fieldset>
          {inline && presentation.readOnly && <ReadOnlyEditorActions>
            {[form.main_container_id, ...form.sidecar_ids].filter((id, index, ids) => id && ids.indexOf(id) === index).map(id => <div className="inline-editor-linked-resources" key={id}>
              <strong>{id === form.main_container_id ? t('serviceConfigTemplate.mainContainerBinding') : t('serviceConfigTemplate.sidecarContainerBinding')}</strong>
              <button type="button" className="btn sm" disabled={!catalogContainers.some(item => item.container_id === id)} onClick={() => void viewContainer(id)}>{tr('查看容器详情', 'View container details')} · {containerOptions.find(item => item.container_id === id)?.template_name ?? id}</button>
            </div>)}
          </ReadOnlyEditorActions>}
        </div>
      </Modal>
      <EditorPresentationProvider readOnly={containerMode === 'view'} footer={containerMode === 'view' ? <>
        <ModalCancelButton>{tr('返回运行时模板', 'Back to runtime template')}</ModalCancelButton>
        {!presentation.readOnly && <button type="button" className="btn primary" onClick={() => setContainerMode('copy')}>{tr('复制并自定义', 'Copy and customize')}</button>}
      </> : undefined}>
      <ContainerTemplateModal
        open={open && containerModalOpen}
        template={containerMode === 'view' ? containerSource : null}
        copyFrom={containerMode === 'copy' ? containerSource ?? undefined : undefined}
        onClose={() => setContainerModalOpen(false)}
        onSaved={(saved) => {
          setCatalogContainers((current) => [...current.filter((item) => item.template_id !== saved.template_id), saved]);
          if (containerTarget === null) update('main_container_id', saved.container_id);
          else setSidecarId(containerTarget, saved.container_id);
          setContainerModalOpen(false);
          bumpGuideRevision();
        }}
      />
      </EditorPresentationProvider>
    </>
  );
}
