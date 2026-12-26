import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Modal, ModalCancelButton } from '../../components/Modal';
import { useFormDirty } from '../../hooks/useFormDirty';
import { ApiError, ContainerTemplateApi } from '../../services/api';
import { toast } from '../../stores/uiStore';
import type { ContainerTemplate, ContainerTemplateCreateBody } from '../../types';
import { findUnsafeTextField } from '../../utils/safeText';
import { containerTemplateForm, buildContainerTemplateBody, formI18nMessage, type ContainerTemplateForm } from '../../utils/containerTemplateForm';
import { templateValidationMessage } from '../../utils/templateValidation';
import { ContainerTemplateFields } from './ContainerTemplateFields';
import './ServiceConfigTemplateModal.css';
import './ContainerTemplateModal.css';

interface Props {
  open: boolean;
  template: ContainerTemplate | null;
  copyFrom?: ContainerTemplate;
  onClose: () => void;
  onSaved: (saved: ContainerTemplate) => void;
}

export function ContainerTemplateModal({ open, template, copyFrom, onClose, onSaved }: Props) {
  const { t } = useTranslation();
  const { markClean, isDirty } = useFormDirty(open);
  const [form, setForm] = useState(() => containerTemplateForm());
  // Keep the full source so fields outside the compact controls survive saving.
  const [source, setSource] = useState<ContainerTemplateCreateBody | null>(null);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (!open) return;
    const sourceTemplate = template ?? copyFrom ?? null;
    const next = containerTemplateForm(sourceTemplate);
    if (!template && copyFrom) {
      next.template_name = `${next.template_name.slice(0, 117)} - copy`;
      // Manager can be served over HTTP on a server IP, where randomUUID is unavailable.
      const suffix = `${Date.now().toString(16)}${Math.random().toString(16).slice(2)}`.slice(-12);
      next.container_id = `${next.container_id.slice(0, 80)}-copy-${suffix}`;
    }
    setSource(sourceTemplate);
    setForm(next);
    markClean(next);
  }, [open, template, copyFrom, markClean]);

  const update = <K extends keyof ContainerTemplateForm>(key: K, value: ContainerTemplateForm[K]) =>
    setForm(current => ({ ...current, [key]: value }));

  const submit = async () => {
    if (saving) return;
    const required = [
      ['template_name', 'templateName'], ['container_id', 'containerId'],
      ['name', 'containerName'], ['image', 'image'],
    ] as const;
    for (const [key, label] of required) {
      if (!form[key].trim()) {
        toast('warn', t('containerTemplate.fieldRequired', { field: t(`containerTemplate.${label}`) }));
        return;
      }
    }
    const unsafe = findUnsafeTextField([
      ...required.map(([key, label]) => ({ label: t(`containerTemplate.${label}`), value: form[key] })),
      { label: t('containerTemplate.description'), value: form.description },
    ]);
    if (unsafe) {
      toast('warn', t('containerTemplate.unsafeText', { field: unsafe }));
      return;
    }
    let body: ContainerTemplateCreateBody;
    try {
      body = buildContainerTemplateBody(form, source);
      body.description = form.description.trim() || null;
    } catch (error) {
      toast('warn', formI18nMessage(error, t) ?? (error as Error).message);
      return;
    }
    setSaving(true);
    try {
      const saved = template
        ? await ContainerTemplateApi.update(template.template_id, body)
        : await ContainerTemplateApi.create(body);
      toast('success', t('success.saved'));
      onSaved(saved);
    } catch (error) {
      const localized = templateValidationMessage(error, t);
      toast(
        'danger',
        localized
          ?? t('errors.saveFailed', {
            detail: error instanceof ApiError ? error.detail : (error as Error).message,
          }),
      );
    } finally {
      setSaving(false);
    }
  };

  return <Modal open={open} title={template ? t('containerTemplate.edit') : t('containerTemplate.new')}
    onClose={onClose} dirty={isDirty(form)} size="lg"
    footer={<><ModalCancelButton /><button className="btn primary" onClick={() => void submit()} disabled={saving}>{saving ? t('common.loading') : t('common.save')}</button></>}
  >
    <div className="runtime-template-form container-template-form">
      <fieldset className="runtime-template-form__fields container-template-form__fields" disabled={saving}>
        <ContainerTemplateFields form={form} update={update} />
      </fieldset>
    </div>
  </Modal>;
}
