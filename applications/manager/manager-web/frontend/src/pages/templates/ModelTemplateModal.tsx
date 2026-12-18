import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfigRefreshCostHint } from '../../components/ConfigRefreshCostHint';
import { ConfirmDialog } from '../../components/ConfirmDialog';
import { Modal, ModalCancelButton } from '../../components/Modal';
import { JsonField, tryParseJson, useInvalidJsonChecker } from '../../components/JsonField';
import { LimitedTextInput } from '../../components/LimitedTextInput';
import { useFormDirty } from '../../hooks/useFormDirty';
import { ModelTemplateApi, ApiError } from '../../services/api';
import { toast } from '../../stores/uiStore';
import { connectionTestFailureDetail } from './modelConnectionTestMessage';
import { safeStringify } from '../../utils/format';
import { INT32_MAX } from '../../utils/intBounds';
import { jsonContentForValidation } from '../../utils/jsonExample';
import { findUnsafeTextField } from '../../utils/safeText';
import { isValidHttpUrl } from '../../utils/url';
import type {
  ModelTemplate,
  ModelTemplateCreateBody,
  ModelTemplateUpdateBody,
} from '../../types';

interface Props {
  open: boolean;
  template: ModelTemplate | null;
  copyFrom?: ModelTemplate;
  onClose: () => void;
  onSaved: (saved: ModelTemplate) => void;
}

const MODEL_TYPE_OPTIONS = ['default', 'video', 'audio', 'vision', 'image_gen'] as const;

/** 与 model_template 表 ColumnDefinition length 一致 */
const FIELD_MAX_LENGTH = {
  template_name: 128,
  description: 512,
  api_base: 512,
  api_key: 4096,
  model_id: 128,
  model_provider: 64,
} as const;

function clipField(value: string, max: number): string {
  return value.slice(0, max);
}

/** 与 openjiuwen ProviderType / 运行时校验一致 */
const MODEL_PROVIDER_OPTIONS = [
  'OpenAI',
  'Anthropic',
  'OpenRouter',
  'DashScope',
  'SiliconFlow',
  'InferenceAffinity',
] as const;

function normalizeModelProvider(value: string): string {
  const trimmed = value.trim();
  if (!trimmed) return 'OpenAI';
  const lookup = Object.fromEntries(
    MODEL_PROVIDER_OPTIONS.map((p) => [p.toLowerCase(), p]),
  ) as Record<string, string>;
  return lookup[trimmed.toLowerCase()] ?? trimmed;
}

function providerSelectOptions(current: string): string[] {
  const normalized = normalizeModelProvider(current);
  const known = new Set<string>(MODEL_PROVIDER_OPTIONS);
  if (normalized && !known.has(normalized)) {
    return [normalized, ...MODEL_PROVIDER_OPTIONS];
  }
  return [...MODEL_PROVIDER_OPTIONS];
}

function FieldLabel({ children, required }: { children: ReactNode; required?: boolean }) {
  return (
    <label className="label">
      {children}
      {required && <span className="text-danger ml-0.5" aria-hidden="true">*</span>}
    </label>
  );
}

interface FormState {
  template_name: string;
  description: string;
  model_type: string[];
  api_base: string;
  api_key: string;
  model_id: string;
  model_provider: string;
  parameters: string;
  timeout: number;
  verify_ssl: boolean;
  headers: string;
}

const empty: FormState = {
  template_name: '',
  description: '',
  model_type: [],
  api_base: '',
  api_key: '',
  model_id: '',
  model_provider: 'OpenAI',
  parameters: '',
  timeout: 360,
  verify_ssl: false,
  headers: '',
};

function headersFromData(data: Record<string, unknown> | null | undefined): string {
  const headers = data?.headers;
  if (!headers || typeof headers !== 'object' || Array.isArray(headers)) return '';
  if (Object.keys(headers).length === 0) return '';
  return safeStringify(headers, 2);
}

function parseHeadersObject(raw: string): Record<string, unknown> | null | undefined {
  const content = jsonContentForValidation(raw);
  if (!content) return null;
  try {
    const parsed: unknown = JSON.parse(content);
    if (parsed == null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return undefined;
    }
    return parsed as Record<string, unknown>;
  } catch {
    return undefined;
  }
}

function buildTemplateData(
  existing: Record<string, unknown> | null | undefined,
  headers: Record<string, unknown> | null,
): Record<string, unknown> | null {
  const data: Record<string, unknown> = { ...(existing ?? {}) };
  delete data.headers;
  if (headers && Object.keys(headers).length > 0) {
    data.headers = Object.fromEntries(
      Object.entries(headers).map(([key, value]) => [key.trim(), value == null ? '' : String(value)]),
    );
  }
  return Object.keys(data).length > 0 ? data : null;
}

export function ModelTemplateModal({ open, template, copyFrom, onClose, onSaved }: Props) {
  const { t } = useTranslation();
  const checkJson = useInvalidJsonChecker();
  const { markClean, isDirty } = useFormDirty(open);
  const [form, setForm] = useState<FormState>(empty);
  const [saving, setSaving] = useState(false);
  const [testing, setTesting] = useState(false);
  const [typeOpen, setTypeOpen] = useState(false);
  const [validationFailure, setValidationFailure] = useState<{
    detail: string;
    body: ModelTemplateCreateBody | ModelTemplateUpdateBody;
  } | null>(null);
  const typeRef = useRef<HTMLDivElement>(null);
  const saveProbeId = useRef(0);

  useEffect(() => {
    if (!open) return;
    const sourceTemplate = template ?? copyFrom;
    const next: FormState = sourceTemplate
      ? {
          template_name: clipField(sourceTemplate.template_name, FIELD_MAX_LENGTH.template_name),
          description: clipField(sourceTemplate.description ?? '', FIELD_MAX_LENGTH.description),
          model_type: sourceTemplate.model_type ?? [],
          api_base: clipField(sourceTemplate.api_base, FIELD_MAX_LENGTH.api_base),
          api_key: clipField(sourceTemplate.api_key, FIELD_MAX_LENGTH.api_key),
          model_id: clipField(sourceTemplate.model_id, FIELD_MAX_LENGTH.model_id),
          model_provider: clipField(
            normalizeModelProvider(sourceTemplate.model_provider),
            FIELD_MAX_LENGTH.model_provider,
          ),
          parameters: safeStringify(sourceTemplate.parameters ?? {}, 2),
          timeout: sourceTemplate.timeout,
          verify_ssl: sourceTemplate.verify_ssl,
          headers: headersFromData(sourceTemplate.data),
        }
      : empty;
    if (!template && copyFrom) next.template_name = `${next.template_name.slice(0, 117)} - copy`;
    setForm(next);
    markClean(next);
    setTypeOpen(false);
    setValidationFailure(null);
    saveProbeId.current += 1;
  }, [open, template, copyFrom, markClean]);

  useEffect(() => {
    if (!typeOpen) return;
    const onClick = (e: MouseEvent) => {
      if (typeRef.current && !typeRef.current.contains(e.target as Node)) {
        setTypeOpen(false);
      }
    };
    document.addEventListener('mousedown', onClick);
    return () => document.removeEventListener('mousedown', onClick);
  }, [typeOpen]);

  const update = <K extends keyof FormState>(k: K, v: FormState[K]) =>
    setForm((s) => ({ ...s, [k]: v }));

  const toggleModelType = (type: string) => {
    setForm((s) => ({
      ...s,
      model_type: s.model_type.includes(type)
        ? s.model_type.filter((x) => x !== type)
        : [...s.model_type, type],
    }));
  };

  const persist = async (body: ModelTemplateCreateBody | ModelTemplateUpdateBody) => {
    setSaving(true);
    try {
      const saved = template
        ? await ModelTemplateApi.update(template.template_id, body)
        : await ModelTemplateApi.create({ ...body, enabled: true } as ModelTemplateCreateBody);
      toast('success', t('success.saved'));
      onSaved(saved);
    } catch (e) {
      const code = e instanceof ApiError
        ? (e.raw as { detail?: { code?: string } } | undefined)?.detail?.code
        : undefined;
      if (code === 'model_template_name_duplicated') {
        toast('warn', t('modelTemplate.nameDuplicated'));
        return;
      }
      toast('danger', t('errors.saveFailed', { detail: e instanceof ApiError ? e.detail : (e as Error).message }));
    } finally {
      setSaving(false);
    }
  };

  const buildSaveBody = (): ModelTemplateCreateBody | ModelTemplateUpdateBody | null => {
    const requiredChecks: { label: string; invalid: boolean }[] = [
      { label: t('modelTemplate.templateName'), invalid: !form.template_name.trim() },
      { label: t('modelTemplate.modelProvider'), invalid: !form.model_provider.trim() },
      { label: t('modelTemplate.modelId'), invalid: !form.model_id.trim() },
      { label: t('modelTemplate.apiBase'), invalid: !form.api_base.trim() },
      { label: t('modelTemplate.apiKey'), invalid: !form.api_key.trim() },
    ];
    const missing = requiredChecks.find((item) => item.invalid);
    if (missing) {
      toast('warn', t('modelTemplate.fieldRequired', { field: missing.label }));
      return null;
    }
    if (!isValidHttpUrl(form.api_base)) {
      toast('warn', t('modelTemplate.apiBaseInvalid'));
      return null;
    }
    const unsafeField = findUnsafeTextField([
      { label: t('modelTemplate.templateName'), value: form.template_name },
      { label: t('modelTemplate.templateDescription'), value: form.description },
      { label: t('modelTemplate.modelProvider'), value: form.model_provider },
      { label: t('modelTemplate.modelId'), value: form.model_id },
    ]);
    if (unsafeField) {
      toast('warn', t('modelTemplate.unsafeText', { field: unsafeField }));
      return null;
    }
    if (!Number.isInteger(form.timeout) || form.timeout < 1 || form.timeout > INT32_MAX) {
      toast('warn', t('modelTemplate.timeoutMin'));
      return null;
    }
    const paramErr = checkJson(form.parameters);
    if (paramErr) {
      toast('danger', paramErr);
      return null;
    }
    const headersErr = checkJson(form.headers);
    if (headersErr) {
      toast('danger', headersErr);
      return null;
    }
    const parsedHeaders = parseHeadersObject(form.headers);
    if (parsedHeaders === undefined) {
      toast('warn', t('modelTemplate.headersMustBeObject'));
      return null;
    }

    const body: ModelTemplateCreateBody | ModelTemplateUpdateBody = {
      template_name: form.template_name.trim(),
      description: form.description.trim() || null,
      model_type: form.model_type.filter(Boolean),
      api_base: form.api_base.trim(),
      api_key: form.api_key,
      model_id: form.model_id.trim(),
      model_provider: form.model_provider.trim(),
      parameters: form.parameters.trim() ? tryParseJson(form.parameters, {}) : null,
      timeout: form.timeout,
      verify_ssl: form.verify_ssl,
    };
    const nextData = buildTemplateData((template ?? copyFrom)?.data, parsedHeaders);
    if (template) {
      body.data = nextData ?? {};
    } else if (nextData) {
      body.data = nextData;
    }
    return body;
  };

  const submit = async () => {
    if (saving || testing) return;
    const body = buildSaveBody();
    if (!body) return;

    const probeId = ++saveProbeId.current;
    setTesting(true);
    setValidationFailure(null);
    try {
      const result = await ModelTemplateApi.testConnectionDraft({
        api_base: body.api_base!,
        api_key: body.api_key!,
        model_id: body.model_id!,
        model_provider: body.model_provider!,
        timeout: Number.isInteger(body.timeout) && (body.timeout ?? 0) > 0 ? body.timeout : 15,
        verify_ssl: body.verify_ssl,
        data: body.data ?? null,
      });
      if (probeId !== saveProbeId.current) return;
      if (!result.ok) {
        const detail = connectionTestFailureDetail(result, t);
        setValidationFailure({
          detail: detail
            || t('modelTemplate.testFailed'),
          body,
        });
        return;
      }
      await persist(body);
    } catch (e) {
      if (probeId !== saveProbeId.current) return;
      const detail = (e instanceof ApiError ? e.detail : '').trim()
        || (e instanceof Error ? e.message.trim() : '');
      setValidationFailure({
        detail: detail || t('modelTemplate.testFailed'),
        body,
      });
    } finally {
      if (probeId === saveProbeId.current) setTesting(false);
    }
  };

  return (
    <>
    <Modal
      open={open}
      title={template ? t('modelTemplate.edit') : t('modelTemplate.new')}
      onClose={onClose}
      dirty={isDirty(form)}
      size="lg"
      footer={
        <>
          <ModalCancelButton />
          <button className="btn primary" onClick={() => void submit()} disabled={saving || testing}>
            {saving
              ? t('common.loading')
              : testing
                ? t('modelTemplate.testingConnection')
                : t('common.save')}
          </button>
        </>
      }
    >
      <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
        <div>
          <FieldLabel required>{t('modelTemplate.templateName')}</FieldLabel>
          <LimitedTextInput
            value={form.template_name}
            maxLength={FIELD_MAX_LENGTH.template_name}
            onChange={(v) => update('template_name', v)}
          />
        </div>
        <div>
          <FieldLabel required>{t('modelTemplate.modelProvider')}</FieldLabel>
          <select
            className="select"
            value={form.model_provider}
            onChange={(e) => update('model_provider', e.target.value)}
          >
            {providerSelectOptions(form.model_provider).map((provider) => (
              <option key={provider} value={provider}>
                {provider}
              </option>
            ))}
          </select>
        </div>
        <div className="md:col-span-2">
          <FieldLabel required>{t('modelTemplate.apiBase')}</FieldLabel>
          <LimitedTextInput
            value={form.api_base}
            maxLength={FIELD_MAX_LENGTH.api_base}
            onChange={(v) => update('api_base', v)}
          />
        </div>
        <div>
          <FieldLabel required>{t('modelTemplate.apiKey')}</FieldLabel>
          <LimitedTextInput
            type="password"
            value={form.api_key}
            maxLength={FIELD_MAX_LENGTH.api_key}
            onChange={(v) => update('api_key', v)}
          />
        </div>
        <div>
          <FieldLabel required>{t('modelTemplate.modelId')}</FieldLabel>
          <LimitedTextInput
            value={form.model_id}
            maxLength={FIELD_MAX_LENGTH.model_id}
            onChange={(v) => update('model_id', v)}
          />
        </div>
        <div className="md:col-span-2">
          <FieldLabel>{t('modelTemplate.templateDescription')}</FieldLabel>
          <LimitedTextInput
            value={form.description}
            maxLength={FIELD_MAX_LENGTH.description}
            onChange={(v) => update('description', v)}
          />
        </div>
        <div>
          <FieldLabel>{t('modelTemplate.modelType')}</FieldLabel>
          <div className="relative" ref={typeRef}>
            <button
              type="button"
              className="select w-full text-left flex items-center justify-between gap-2"
              onClick={() => setTypeOpen((o) => !o)}
            >
              <span className={form.model_type.length ? 'truncate' : 'text-muted'}>
                {form.model_type.length
                  ? form.model_type.join(', ')
                  : t('modelTemplate.modelTypePlaceholder')}
              </span>
              <span className="text-muted text-xs shrink-0">{typeOpen ? '▲' : '▼'}</span>
            </button>
            {typeOpen && (
              <div className="absolute z-20 mt-1 w-full rounded-md border border-border bg-bg shadow-lg py-1">
                {MODEL_TYPE_OPTIONS.map((type) => (
                  <label
                    key={type}
                    className="flex items-center gap-2 px-3 py-2 hover:bg-bg-hover cursor-pointer text-sm"
                  >
                    <input
                      type="checkbox"
                      checked={form.model_type.includes(type)}
                      onChange={() => toggleModelType(type)}
                    />
                    <span>{type}</span>
                  </label>
                ))}
              </div>
            )}
          </div>
        </div>
        <div>
          <FieldLabel>{t('modelTemplate.verifySsl')}</FieldLabel>
          <label className="flex items-center gap-2 cursor-pointer border border-border rounded-md px-3 h-[2.375rem] hover:bg-bg-hover text-sm">
            <input
              type="checkbox"
              checked={form.verify_ssl}
              onChange={(e) => update('verify_ssl', e.target.checked)}
            />
            <span>{form.verify_ssl ? t('common.enabled') : t('common.disabled')}</span>
          </label>
        </div>
        <div>
          <FieldLabel required>{t('modelTemplate.timeout')}</FieldLabel>
          <input
            className="input"
            type="number"
            min={1}
            max={INT32_MAX}
            value={form.timeout}
            onChange={(e) => update('timeout', Number(e.target.value))}
          />
          {(!Number.isInteger(form.timeout) || form.timeout < 1 || form.timeout > INT32_MAX) && (
            <div className="text-[11px] text-danger mt-1" role="alert">
              {t('modelTemplate.timeoutMin')}
            </div>
          )}
        </div>
        <div className="md:col-span-2">
          <JsonField
            label={t('modelTemplate.headers')}
            hint={t('modelTemplate.headersHint')}
            value={form.headers}
            onChange={(v) => update('headers', v)}
            placeholder='{"X-Trace-Id": "demo"}'
            rows={4}
          />
        </div>
        <div className="md:col-span-2">
          <JsonField
            label={t('modelTemplate.parameters')}
            value={form.parameters}
            onChange={(v) => update('parameters', v)}
            placeholder='{"temperature": 0.7}'
            rows={5}
          />
        </div>
      </div>
      {template && <ConfigRefreshCostHint scope="template" />}
    </Modal>
    <ConfirmDialog
      open={validationFailure !== null}
      title={t('modelTemplate.validationBeforeSaveTitle')}
      message={t('modelTemplate.validationBeforeSaveMessage')}
      detail={
        validationFailure
          ? t('modelTemplate.testFailedWithDetail', { detail: validationFailure.detail })
          : undefined
      }
      confirmText={t('modelTemplate.continueSave')}
      cancelText={t('modelTemplate.returnToEdit')}
      onConfirm={() => {
        if (!validationFailure) return;
        const { body } = validationFailure;
        setValidationFailure(null);
        void persist(body);
      }}
      onClose={() => setValidationFailure(null)}
    />
    </>
  );
}
