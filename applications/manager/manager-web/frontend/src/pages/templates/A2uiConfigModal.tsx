import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfigRefreshCostHint } from '../../components/ConfigRefreshCostHint';
import { Modal, ModalCancelButton } from '../../components/Modal';
import { LimitedTextInput } from '../../components/LimitedTextInput';
import { Switch } from '../../components/Switch';
import { useFormDirty } from '../../hooks/useFormDirty';
import { A2uiTemplateApi, ApiError } from '../../services/api';
import { toast } from '../../stores/uiStore';
import { findUnsafeTextField } from '../../utils/safeText';
import type {
  A2uiTemplate,
  A2uiTemplateCreateBody,
} from '../../types';
import {
  A2UI_SWITCH_FIELDS,
  defaultA2uiSwitches,
  a2uiSwitchesFromTemplate,
  type A2uiSwitchField,
  type A2uiSwitchState,
} from './a2uiConfigSwitches';

interface Props {
  open: boolean;
  template: A2uiTemplate | null;
  copyFrom?: A2uiTemplate;
  onClose: () => void;
  onSaved: (saved: A2uiTemplate) => void;
}

const FIELD_MAX_LENGTH = {
  template_name: 128,
  description: 512,
} as const;

function clipField(value: string, max: number): string {
  return value.slice(0, max);
}

function FieldLabel({ children, required }: { children: ReactNode; required?: boolean }) {
  return (
    <label className="label">
      {children}
      {required && <span className="text-danger ml-0.5" aria-hidden="true">*</span>}
    </label>
  );
}

export function A2uiConfigModal({ open, template, copyFrom, onClose, onSaved }: Props) {
  const { t } = useTranslation();
  const { markClean, isDirty } = useFormDirty(open);
  const [templateName, setTemplateName] = useState('');
  const [description, setDescription] = useState('');
  const [switches, setSwitches] = useState<A2uiSwitchState>(() => defaultA2uiSwitches());
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (!open) return;
    const source = template ?? copyFrom;
    const sourceName = clipField(source?.template_name ?? '', FIELD_MAX_LENGTH.template_name);
    const copySuffix = ' - copy';
    const nextName = !template && copyFrom
      ? `${sourceName.slice(0, FIELD_MAX_LENGTH.template_name - copySuffix.length)}${copySuffix}`
      : sourceName;
    const nextDesc = clipField(source?.description ?? '', FIELD_MAX_LENGTH.description);
    const nextSwitches = a2uiSwitchesFromTemplate(source);
    setTemplateName(nextName);
    setDescription(nextDesc);
    setSwitches(nextSwitches);
    markClean({ templateName: nextName, description: nextDesc, switches: nextSwitches });
  }, [open, template, copyFrom, markClean]);

  const updateSwitch = (key: A2uiSwitchField, value: boolean) => {
    setSwitches((current) => ({ ...current, [key]: value }));
  };

  const field = (key: A2uiSwitchField) => t(`a2uiTemplates.fields.${key}`);

  const submit = async () => {
    if (!templateName.trim()) {
      toast('warn', t('a2uiTemplates.fieldRequired', { field: t('a2uiTemplates.templateName') }));
      return;
    }
    const unsafeField = findUnsafeTextField([
      { label: t('a2uiTemplates.templateName'), value: templateName },
      { label: t('a2uiTemplates.templateDescription'), value: description },
    ]);
    if (unsafeField) {
      toast('warn', t('a2uiTemplates.unsafeText', { field: unsafeField }));
      return;
    }

    const body: A2uiTemplateCreateBody = {
      template_name: templateName.trim(),
      description: description.trim() || null,
      protocol_version: '0.8',
      ...switches,
    };

    setSaving(true);
    try {
      const saved = template
        ? await A2uiTemplateApi.update(template.template_id, body)
        : await A2uiTemplateApi.create({
            ...body,
            enabled: true,
            ...(copyFrom?.data == null ? {} : { data: copyFrom.data }),
          });
      toast('success', t('success.saved'));
      onSaved(saved);
    } catch (e) {
      toast('danger', t('errors.saveFailed', { detail: e instanceof ApiError ? e.detail : (e as Error).message }));
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open}
      title={template ? t('a2uiTemplates.edit') : t('a2uiTemplates.new')}
      onClose={onClose}
      dirty={isDirty({ templateName, description, switches })}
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
      <div className="flex flex-col gap-4">
        <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
          <div className="md:col-span-2">
            <FieldLabel required>{t('a2uiTemplates.templateName')}</FieldLabel>
            <LimitedTextInput
              value={templateName}
              maxLength={FIELD_MAX_LENGTH.template_name}
              onChange={setTemplateName}
            />
          </div>
          <div className="md:col-span-2">
            <FieldLabel>{t('a2uiTemplates.templateDescription')}</FieldLabel>
            <LimitedTextInput
              value={description}
              maxLength={FIELD_MAX_LENGTH.description}
              onChange={setDescription}
            />
          </div>
        </div>

        <section className="flex flex-col gap-3">
          <div>
            <div className="text-sm font-medium text-text-strong">{t('a2uiTemplates.sections.switches')}</div>
            <p className="text-[11px] text-muted mt-1">{t('a2uiTemplates.sections.switchesHint')}</p>
          </div>
          {A2UI_SWITCH_FIELDS.map((key) => (
            <label key={key} className="flex items-center gap-2 text-xs">
              <Switch
                checked={switches[key]}
                aria-label={field(key)}
                onChange={(checked) => updateSwitch(key, checked)}
              />
              <span>{field(key)}</span>
            </label>
          ))}
        </section>
      </div>
      {template && <ConfigRefreshCostHint scope="template" />}
    </Modal>
  );
}
