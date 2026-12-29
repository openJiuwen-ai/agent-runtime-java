/** Client-side form validation error resolved via i18n at the UI boundary. */
export class FormI18nError extends Error {
  readonly key: string;
  readonly params?: Record<string, unknown>;

  constructor(key: string, params?: Record<string, unknown>) {
    super(key);
    this.name = 'FormI18nError';
    this.key = key;
    this.params = params;
  }
}

type Translate = (key: string, options?: Record<string, unknown>) => string;

/** Resolve FormI18nError; expands labelKey/fieldKey into localized label/field. */
export function formI18nMessage(error: unknown, t: Translate): string | undefined {
  if (!(error instanceof FormI18nError)) return undefined;
  const raw = error.params ?? {};
  const params: Record<string, unknown> = { ...raw };
  if (typeof raw.labelKey === 'string') {
    params.label = t(raw.labelKey);
    delete params.labelKey;
  }
  if (typeof raw.fieldKey === 'string') {
    params.field = t(raw.fieldKey);
    delete params.fieldKey;
  }
  return t(error.key, params);
}
