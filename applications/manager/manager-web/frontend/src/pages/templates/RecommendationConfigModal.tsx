import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfigRefreshCostHint } from '../../components/ConfigRefreshCostHint';
import { Modal, ModalCancelButton } from '../../components/Modal';
import { LimitedTextInput } from '../../components/LimitedTextInput';
import { Switch } from '../../components/Switch';
import { useFormDirty } from '../../hooks/useFormDirty';
import { RecommendationTemplateApi, ApiError } from '../../services/api';
import { toast } from '../../stores/uiStore';
import { findUnsafeTextField } from '../../utils/safeText';
import type {
  RecommendationTemplate,
  RecommendationTemplateCreateBody,
} from '../../types';
import {
  RECOMMENDATION_SWITCH_FIELDS,
  defaultRecommendationSwitches,
  recommendationSwitchesFromTemplate,
  type RecommendationSwitchField,
  type RecommendationSwitchState,
} from './recommendationConfigSwitches';

interface Props {
  open: boolean;
  template: RecommendationTemplate | null;
  copyFrom?: RecommendationTemplate;
  onClose: () => void;
  onSaved: (saved: RecommendationTemplate) => void;
}

const FIELD_MAX_LENGTH = {
  template_name: 128,
  description: 512,
  model: 128,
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

export function RecommendationConfigModal({ open, template, copyFrom, onClose, onSaved }: Props) {
  const { t } = useTranslation();
  const { markClean, isDirty } = useFormDirty(open);
  const [templateName, setTemplateName] = useState('');
  const [description, setDescription] = useState('');
  const [model, setModel] = useState('');
  const [switches, setSwitches] = useState<RecommendationSwitchState>(() => defaultRecommendationSwitches());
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
    const nextModel = clipField(source?.model ?? '', FIELD_MAX_LENGTH.model);
    const nextSwitches = recommendationSwitchesFromTemplate(source);
    setTemplateName(nextName);
    setDescription(nextDesc);
    setModel(nextModel);
    setSwitches(nextSwitches);
    markClean({ templateName: nextName, description: nextDesc, model: nextModel, switches: nextSwitches });
  }, [open, template, copyFrom, markClean]);

  const updateSwitch = (key: RecommendationSwitchField, value: boolean) => {
    setSwitches((current) => ({ ...current, [key]: value }));
  };

  const field = (key: RecommendationSwitchField) => t(`recommendationTemplates.fields.${key}`);

  const submit = async () => {
    if (!templateName.trim()) {
      toast('warn', t('recommendationTemplates.fieldRequired', { field: t('recommendationTemplates.templateName') }));
      return;
    }
    const unsafeField = findUnsafeTextField([
      { label: t('recommendationTemplates.templateName'), value: templateName },
      { label: t('recommendationTemplates.templateDescription'), value: description },
      { label: t('recommendationTemplates.model'), value: model },
    ]);
    if (unsafeField) {
      toast('warn', t('recommendationTemplates.unsafeText', { field: unsafeField }));
      return;
    }

    const body: RecommendationTemplateCreateBody = {
      template_name: templateName.trim(),
      description: description.trim() || null,
      model: model.trim(),
      ...switches,
    };

    setSaving(true);
    try {
      const saved = template
        ? await RecommendationTemplateApi.update(template.template_id, body)
        : await RecommendationTemplateApi.create({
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
      title={template ? t('recommendationTemplates.edit') : t('recommendationTemplates.new')}
      onClose={onClose}
      dirty={isDirty({ templateName, description, model, switches })}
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
            <FieldLabel required>{t('recommendationTemplates.templateName')}</FieldLabel>
            <LimitedTextInput
              value={templateName}
              maxLength={FIELD_MAX_LENGTH.template_name}
              onChange={setTemplateName}
            />
          </div>
          <div className="md:col-span-2">
            <FieldLabel>{t('recommendationTemplates.templateDescription')}</FieldLabel>
            <LimitedTextInput
              value={description}
              maxLength={FIELD_MAX_LENGTH.description}
              onChange={setDescription}
            />
          </div>
          <div className="md:col-span-2">
            <FieldLabel>{t('recommendationTemplates.model')}</FieldLabel>
            <LimitedTextInput
              value={model}
              maxLength={FIELD_MAX_LENGTH.model}
              onChange={setModel}
              placeholder={t('recommendationTemplates.modelPlaceholder')}
            />
            <p className="text-[11px] text-muted mt-1">{t('recommendationTemplates.modelHint')}</p>
          </div>
        </div>

        <section className="flex flex-col gap-3">
          <div>
            <div className="text-sm font-medium text-text-strong">{t('recommendationTemplates.sections.switches')}</div>
            <p className="text-[11px] text-muted mt-1">{t('recommendationTemplates.sections.switchesHint')}</p>
          </div>
          {RECOMMENDATION_SWITCH_FIELDS.map((key) => (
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