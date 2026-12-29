import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfigRefreshCostHint } from '../../components/ConfigRefreshCostHint';
import { JsonField } from '../../components/JsonField';
import { LimitedTextInput } from '../../components/LimitedTextInput';
import { Modal, ModalCancelButton } from '../../components/Modal';
import { useFormDirty } from '../../hooks/useFormDirty';
import { ApiError, McpTemplateApi } from '../../services/api';
import { toast } from '../../stores/uiStore';
import type {
  McpEntry,
  McpTemplate,
  McpTemplateCreateBody,
  McpTemplateUpdateBody,
} from '../../types';
import { findUnsafeTextField } from '../../utils/safeText';
import { isValidHttpUrl } from '../../utils/url';
import {
  customConfigFromMcpEntry,
  parseMcpCustomConfig,
  reservedMcpCustomFields,
} from './mcpTemplateCustomConfig';
import {
  headerRowsFromRecord,
  headersRecordFromEntry,
  headersRecordFromRows,
  newHeaderRow,
  parseMcpServersPaste,
  type HeaderRow,
} from './mcpTemplateForm';

interface Props {
  open: boolean;
  template: McpTemplate | null;
  copyFrom?: McpTemplate;
  onClose: () => void;
  onSaved: (saved: McpTemplate) => void;
}

const FIELD_MAX_LENGTH = {
  template_name: 128,
  description: 512,
  mcp_name: 128,
  url: 2048,
} as const;

/** 预置连接器 UI 可选传输方式；`http` 与 streamable-http 同实现，界面不单独列出。 */
const TRANSPORT_OPTIONS: Array<'streamable-http' | 'sse'> = ['streamable-http', 'sse'];
const DEFAULT_TRANSPORT: 'streamable-http' | 'sse' = 'streamable-http';

const JSON_PASTE_PLACEHOLDER = `// {
//   "mcpServers": {
//     "example-server": {
//       "type": "streamable-http",
//       "url": "https://mcp.example.com/mcp",
//       "headers": {
//         "Authorization": "Bearer xxx"
//       }
//     }
//   }
// }`;

interface FormState {
  template_name: string;
  description: string;
  mcp_name: string;
  transport: 'streamable-http' | 'sse';
  url: string;
  timeout_s: string;
  headerRows: HeaderRow[];
  custom_config: string;
}

const empty = (): FormState => ({
  template_name: '',
  description: '',
  mcp_name: '',
  transport: DEFAULT_TRANSPORT,
  url: '',
  timeout_s: '',
  headerRows: [newHeaderRow()],
  custom_config: '',
});

/** 脏检查忽略行 id，避免仅重建行 id 误判为已改。 */
function dirtySnapshot(form: FormState) {
  return {
    template_name: form.template_name,
    description: form.description,
    mcp_name: form.mcp_name,
    transport: form.transport,
    url: form.url,
    timeout_s: form.timeout_s,
    headers: form.headerRows.map(({ key, value }) => ({ key, value })),
    custom_config: form.custom_config,
  };
}

function FieldLabel({ children, required }: { children: ReactNode; required?: boolean }) {
  return (
    <label className="label">
      {children}
      {required ? <span className="text-danger ml-0.5" aria-hidden>*</span> : null}
    </label>
  );
}

function SectionTitle({ children }: { children: ReactNode }) {
  return (
    <div className="md:col-span-2 pt-1 text-xs font-semibold tracking-wide text-muted">
      {children}
    </div>
  );
}

function transportFromEntry(entry: McpEntry | null | undefined): 'streamable-http' | 'sse' {
  const raw = String(entry?.transport ?? '').trim().toLowerCase();
  if (raw === 'sse') return 'sse';
  // http / streamable_http / streamable-http / 未知远程值 → 流式 HTTP
  return 'streamable-http';
}

function timeoutTextFromEntry(entry: McpEntry | null | undefined): string {
  if (entry?.timeout_s == null) return '';
  const timeout = Number(entry.timeout_s);
  return Number.isFinite(timeout) && timeout > 0 ? String(timeout) : '';
}

function buildMcpEntry(
  form: FormState,
  headers: Record<string, string> | null,
  custom: Record<string, unknown>,
): McpEntry {
  const entry: McpEntry = {
    ...custom,
    name: form.mcp_name.trim(),
    transport: form.transport,
    url: form.url.trim(),
  };
  if (headers && Object.keys(headers).length > 0) {
    entry.headers = headers;
  }
  const timeoutRaw = form.timeout_s.trim();
  if (timeoutRaw) {
    const timeout = Number(timeoutRaw);
    if (Number.isFinite(timeout) && timeout > 0) {
      entry.timeout_s = timeout;
    }
  }
  return entry;
}

export function McpTemplateModal({ open, template, copyFrom, onClose, onSaved }: Props) {
  const { t } = useTranslation();
  const { markClean, isDirty } = useFormDirty(open);
  const [form, setForm] = useState<FormState>(empty);
  const [jsonPaste, setJsonPaste] = useState('');
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (!open) return;
    const sourceTemplate = template ?? copyFrom;
    const sourceEntry = sourceTemplate?.mcp_entry ?? { name: '', transport: '', url: '' };
    const next: FormState = sourceTemplate
      ? {
          template_name: sourceTemplate.template_name,
          description: sourceTemplate.description ?? '',
          mcp_name: String(sourceTemplate.mcp_entry?.name ?? ''),
          transport: transportFromEntry(sourceEntry),
          url: String(sourceTemplate.mcp_entry?.url ?? ''),
          timeout_s: timeoutTextFromEntry(sourceEntry),
          headerRows: headerRowsFromRecord(headersRecordFromEntry(sourceEntry)),
          custom_config: customConfigFromMcpEntry(sourceEntry),
        }
      : empty();
    if (!template && copyFrom) next.template_name = `${next.template_name.slice(0, 117)} - copy`;
    setForm(next);
    setJsonPaste('');
    markClean(dirtySnapshot(next));
  }, [open, template, copyFrom, markClean]);

  const update = <K extends keyof FormState>(key: K, value: FormState[K]) =>
    setForm((current) => ({ ...current, [key]: value }));

  const customConfig = parseMcpCustomConfig(form.custom_config);
  const reservedFields = customConfig === undefined ? [] : reservedMcpCustomFields(customConfig);
  const customConfigError = customConfig === undefined
    ? t('mcpTemplate.customConfigInvalid')
    : reservedFields.length
      ? t('mcpTemplate.customConfigReserved', { fields: reservedFields.join(', ') })
      : '';

  const updateHeaderRows = (rows: HeaderRow[]) => {
    update('headerRows', rows.length > 0 ? rows : [newHeaderRow()]);
  };

  const handleJsonPasteChange = (value: string) => {
    setJsonPaste(value);
    const parsed = parseMcpServersPaste(value);
    if (!parsed) return;
    setForm((current) => ({
      ...current,
      mcp_name: parsed.name
        ? parsed.name.slice(0, FIELD_MAX_LENGTH.mcp_name)
        : current.mcp_name,
      transport:
        parsed.transport === 'sse' || parsed.transport === 'streamable-http'
          ? parsed.transport
          : current.transport,
      url: parsed.url !== undefined ? parsed.url.slice(0, FIELD_MAX_LENGTH.url) : current.url,
      timeout_s:
        parsed.timeout_s !== undefined ? String(parsed.timeout_s) : current.timeout_s,
      headerRows:
        parsed.headers !== undefined
          ? headerRowsFromRecord(parsed.headers)
          : current.headerRows,
      custom_config:
        parsed.custom_config !== undefined
          ? JSON.stringify(parsed.custom_config, null, 2)
          : current.custom_config,
    }));
  };

  const submit = async () => {
    if (customConfig === undefined || customConfigError) {
      toast('warn', customConfigError || t('mcpTemplate.customConfigInvalid'));
      return;
    }
    const required = [
      ['templateName', form.template_name],
      ['mcpName', form.mcp_name],
      ['url', form.url],
    ] as const;
    const missing = required.find(([, value]) => !value.trim());
    if (missing) {
      toast(
        'warn',
        t('mcpTemplate.fieldRequired', { field: t(`mcpTemplate.${missing[0]}`) }),
      );
      return;
    }
    if (!isValidHttpUrl(form.url)) {
      toast('warn', t('mcpTemplate.urlInvalid'));
      return;
    }
    if (form.timeout_s.trim()) {
      const timeout = Number(form.timeout_s.trim());
      if (!Number.isFinite(timeout) || timeout <= 0) {
        toast('warn', t('mcpTemplate.timeoutInvalid'));
        return;
      }
    }
    const unsafeField = findUnsafeTextField([
      { label: t('mcpTemplate.templateName'), value: form.template_name },
      { label: t('mcpTemplate.templateDescription'), value: form.description },
      { label: t('mcpTemplate.mcpName'), value: form.mcp_name },
    ]);
    if (unsafeField) {
      toast('warn', t('mcpTemplate.unsafeText', { field: unsafeField }));
      return;
    }

    const body: McpTemplateCreateBody | McpTemplateUpdateBody = {
      template_name: form.template_name.trim(),
      description: form.description.trim() || null,
      mcp_entry: {
        ...(!template && copyFrom?.mcp_entry.enabled !== undefined ? { enabled: copyFrom.mcp_entry.enabled } : {}),
        ...buildMcpEntry(form, headersRecordFromRows(form.headerRows), customConfig),
      },
    };

    setSaving(true);
    try {
      const saved = template
        ? await McpTemplateApi.update(template.template_id, body)
        : await McpTemplateApi.create({ data: copyFrom?.data, ...body, enabled: true } as McpTemplateCreateBody);
      toast('success', t('success.saved'));
      onSaved(saved);
    } catch (error) {
      toast(
        'danger',
        t('errors.saveFailed', {
          detail: error instanceof ApiError ? error.detail : (error as Error).message,
        }),
      );
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open}
      title={template ? t('mcpTemplate.edit') : t('mcpTemplate.new')}
      onClose={onClose}
      dirty={isDirty(dirtySnapshot(form))}
      size="lg"
      footer={
        <>
          <ModalCancelButton />
          <button
            className="btn primary"
            onClick={() => void submit()}
            disabled={saving || !!customConfigError}
          >
            {saving ? t('common.loading') : t('common.save')}
          </button>
        </>
      }
    >
      <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
        <SectionTitle>{t('mcpTemplate.sectionBasic')}</SectionTitle>
        <div className="md:col-span-2">
          <FieldLabel required>{t('mcpTemplate.templateName')}</FieldLabel>
          <LimitedTextInput
            value={form.template_name}
            maxLength={FIELD_MAX_LENGTH.template_name}
            onChange={(value) => update('template_name', value)}
          />
        </div>
        <div className="md:col-span-2">
          <FieldLabel>{t('mcpTemplate.templateDescription')}</FieldLabel>
          <LimitedTextInput
            value={form.description}
            maxLength={FIELD_MAX_LENGTH.description}
            onChange={(value) => update('description', value)}
          />
        </div>

        <div className="md:col-span-2">
          <FieldLabel required>{t('mcpTemplate.mcpName')}</FieldLabel>
          <LimitedTextInput
            value={form.mcp_name}
            maxLength={FIELD_MAX_LENGTH.mcp_name}
            onChange={(value) => update('mcp_name', value)}
          />
        </div>
        <div className="md:col-span-2">
          <FieldLabel required>{t('mcpTemplate.transport')}</FieldLabel>
          <select
            className="select"
            value={form.transport}
            onChange={(event) =>
              update('transport', event.target.value as 'streamable-http' | 'sse')
            }
          >
            {TRANSPORT_OPTIONS.map((transport) => (
              <option key={transport} value={transport}>
                {transport === 'sse'
                  ? t('mcpTemplate.transportSse')
                  : t('mcpTemplate.transportHttp')}
              </option>
            ))}
          </select>
        </div>
        <div className="md:col-span-2">
          <FieldLabel required>{t('mcpTemplate.url')}</FieldLabel>
          <LimitedTextInput
            value={form.url}
            maxLength={FIELD_MAX_LENGTH.url}
            onChange={(value) => update('url', value)}
            placeholder={t('mcpTemplate.urlHint')}
          />
        </div>
        <div className="md:col-span-2">
          <FieldLabel>{t('mcpTemplate.headers')}</FieldLabel>
          <p className="mb-2 text-xs text-muted">{t('mcpTemplate.headersHint')}</p>
          <div className="flex flex-col gap-2">
            {form.headerRows.map((row) => (
              <div key={row.id} className="flex items-center gap-2">
                <input
                  className="input min-w-0 flex-1"
                  value={row.key}
                  placeholder={t('mcpTemplate.headerKey')}
                  onChange={(event) =>
                    updateHeaderRows(
                      form.headerRows.map((item) =>
                        item.id === row.id ? { ...item, key: event.target.value } : item,
                      ),
                    )
                  }
                />
                <input
                  className="input min-w-0 flex-1"
                  value={row.value}
                  placeholder={t('mcpTemplate.headerValue')}
                  onChange={(event) =>
                    updateHeaderRows(
                      form.headerRows.map((item) =>
                        item.id === row.id ? { ...item, value: event.target.value } : item,
                      ),
                    )
                  }
                />
                <button
                  type="button"
                  className="btn sm"
                  aria-label={t('mcpTemplate.removeHeaderRow')}
                  onClick={() =>
                    updateHeaderRows(form.headerRows.filter((item) => item.id !== row.id))
                  }
                >
                  −
                </button>
                <button
                  type="button"
                  className="btn sm"
                  aria-label={t('mcpTemplate.addHeaderRow')}
                  onClick={() => updateHeaderRows([...form.headerRows, newHeaderRow()])}
                >
                  +
                </button>
              </div>
            ))}
          </div>
        </div>
        <div className="md:col-span-2">
          <FieldLabel>{t('mcpTemplate.timeoutS')}</FieldLabel>
          <input
            className="input"
            type="number"
            min={0}
            step="any"
            value={form.timeout_s}
            placeholder={t('mcpTemplate.timeoutSHint')}
            onChange={(event) => update('timeout_s', event.target.value)}
          />
        </div>
        <div className="md:col-span-2" data-testid="mcp-template-custom-config">
          <JsonField
            label={t('mcpTemplate.customConfig')}
            hint={t('mcpTemplate.customConfigHint')}
            value={form.custom_config}
            onChange={(value) => update('custom_config', value)}
            rows={5}
          />
          {customConfigError ? (
            <div className="text-[11px] text-danger mt-1" role="alert">{customConfigError}</div>
          ) : null}
        </div>
        <div className="md:col-span-2">
          <FieldLabel>{t('mcpTemplate.addJson')}</FieldLabel>
          <p className="mb-2 text-xs text-muted">{t('mcpTemplate.addJsonHint')}</p>
          <textarea
            className="input font-mono text-xs"
            value={jsonPaste}
            onChange={(event) => handleJsonPasteChange(event.target.value)}
            placeholder={JSON_PASTE_PLACEHOLDER}
            rows={8}
          />
        </div>
      </div>
      {template ? <ConfigRefreshCostHint scope="template" /> : null}
    </Modal>
  );
}
