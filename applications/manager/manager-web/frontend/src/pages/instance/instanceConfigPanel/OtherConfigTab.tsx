import { useCallback, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError, ModelResponseLanguageDefaultApi, UserPreferenceDefaultApi } from '../../../services/api';
import type { ModelResponseLanguage, PreferredLanguage } from '../../../types/applicationConfig';
import { toast } from '../../../stores/uiStore';
import { formatTime } from '../../../utils/format';

interface Props {
  instanceId: string;
}

const OPTIONS: PreferredLanguage[] = ['zh', 'en'];
const MODEL_RESPONSE_LANGUAGE_OPTIONS: ModelResponseLanguage[] = ['auto', 'zh', 'en'];

function apiErrorDetail(error: unknown): string {
  return error instanceof ApiError ? error.detail : (error as Error).message;
}

export function OtherConfigTab({ instanceId }: Props) {
  const { t } = useTranslation();
  const [language, setLanguage] = useState<PreferredLanguage>('zh');
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [hasRemoteConfig, setHasRemoteConfig] = useState(false);
  const [updatedAt, setUpdatedAt] = useState<string | null | undefined>();
  const [saving, setSaving] = useState(false);
  const [modelResponseLanguage, setModelResponseLanguage] = useState<ModelResponseLanguage>('auto');
  const [modelResponseLanguageLoadError, setModelResponseLanguageLoadError] = useState<string | null>(null);

  const reloadSeq = useRef(0);

  const reload = useCallback(async () => {
    // 两项配置都返回后才结束 loading，避免表单在模型语言未加载时以初值 auto 可保存。
    // 请求序号用于丢弃过期响应（切换实例或连续刷新时）。
    const seq = ++reloadSeq.current;
    setLoading(true);
    setLoadError(null);
    setModelResponseLanguageLoadError(null);
    const [languageResult, modelResponseLanguageResult] = await Promise.allSettled([
      UserPreferenceDefaultApi.get(instanceId),
      ModelResponseLanguageDefaultApi.get(instanceId),
    ]);
    if (seq !== reloadSeq.current) return;

    if (languageResult.status === 'fulfilled') {
      const data = languageResult.value;
      setLanguage(data.preferred_language);
      setHasRemoteConfig(true);
      setUpdatedAt(data.updated_at);
    } else {
      const e = languageResult.reason;
      if (e instanceof ApiError && e.status === 404) {
        setLanguage('zh');
        setHasRemoteConfig(false);
        setUpdatedAt(undefined);
      } else {
        setLoadError(apiErrorDetail(e));
      }
    }

    if (modelResponseLanguageResult.status === 'fulfilled') {
      const data = modelResponseLanguageResult.value;
      setModelResponseLanguage(data.model_response_language);
    } else {
      const e = modelResponseLanguageResult.reason;
      if (e instanceof ApiError && e.status === 404) {
        setModelResponseLanguage('auto');
      } else {
        setModelResponseLanguageLoadError(apiErrorDetail(e));
      }
    }
    setLoading(false);
  }, [instanceId]);

  useEffect(() => {
    void reload();
  }, [reload]);

  // 一次保存同时提交两项默认值，沿用原有语义：不判断是否改动，没有镜像时也能直接保存当前显示值。
  const save = async () => {
    type SaveItem = 'preferredLanguage' | 'modelResponseLanguage';
    const jobs: Promise<SaveItem>[] = [
      UserPreferenceDefaultApi.upsert(instanceId, { preferred_language: language }).then(
        (data) => {
          setLanguage(data.preferred_language);
          setHasRemoteConfig(true);
          setUpdatedAt(data.updated_at);
          return 'preferredLanguage' as const;
        },
        (error: unknown) => Promise.reject({ item: 'preferredLanguage' as const, detail: apiErrorDetail(error) }),
      ),
    ];
    // 模型回复语言读取失败时当前值未知，不提交这一项，避免用初值覆盖。
    if (modelResponseLanguageLoadError == null) {
      jobs.push(
        ModelResponseLanguageDefaultApi.upsert(instanceId, {
          model_response_language: modelResponseLanguage,
        }).then(
          (data) => {
            setModelResponseLanguage(data.model_response_language);
            return 'modelResponseLanguage' as const;
          },
          (error: unknown) => Promise.reject({ item: 'modelResponseLanguage' as const, detail: apiErrorDetail(error) }),
        ),
      );
    }

    setSaving(true);
    try {
      const results = await Promise.allSettled(jobs);
      const failures = results.flatMap((result) =>
        result.status === 'rejected'
          ? [result.reason as { item: SaveItem; detail: string }]
          : [],
      );
      if (failures.length === 0) {
        toast('success', t('success.saved'));
        return;
      }
      for (const failure of failures) {
        toast(
          'danger',
          t(
            failure.item === 'preferredLanguage'
              ? 'instanceConfig.other.saveFailedPreferredLanguage'
              : 'instanceConfig.other.saveFailedModelResponseLanguage',
            { detail: failure.detail },
          ),
        );
      }
    } finally {
      setSaving(false);
    }
  };

  if (loading) {
    return <div className="p-4 text-sm text-muted">{t('common.loading')}</div>;
  }

  if (loadError) {
    return (
      <div className="p-4 text-sm text-danger">
        {t('errors.loadFailed', { detail: loadError })}
        <button className="btn sm ml-2" onClick={() => void reload()}>
          {t('common.refresh')}
        </button>
      </div>
    );
  }

  return (
    <div className="flex flex-col gap-3">
      <div className="flex items-center gap-2 flex-wrap">
        {hasRemoteConfig && (
          <>
            <span className="pill sm ok">
              <span className="statusDot ok" />
              {t('instanceConfig.other.managed')}
            </span>
            {updatedAt && (
              <span className="text-[11px] text-muted mono">{formatTime(updatedAt)}</span>
            )}
          </>
        )}
        <button className="btn sm" onClick={() => void reload()}>
          {t('common.refresh')}
        </button>
        <button className="btn primary sm" onClick={() => void save()} disabled={saving}>
          {saving ? t('common.loading') : t('common.save')}
        </button>
      </div>

      <p className="text-[12px] text-muted leading-relaxed">{t('instanceConfig.other.intro')}</p>

      <div className="card">
        <label className="label">{t('instanceConfig.other.preferredLanguage')}</label>
        <p className="text-[11px] text-muted mb-1">
          {t('instanceConfig.other.preferredLanguageHint')}
        </p>
        <select
          className="input w-full max-w-xs"
          value={language}
          onChange={(e) => setLanguage(e.target.value as PreferredLanguage)}
        >
          {OPTIONS.map((opt) => (
            <option key={opt} value={opt}>
              {t(`instanceConfig.other.lang.${opt}`)}
            </option>
          ))}
        </select>
      </div>

      <div className="card">
        <label className="label">{t('instanceConfig.other.modelResponseLanguage')}</label>
        <p className="text-[11px] text-muted mb-1">
          {t('instanceConfig.other.modelResponseLanguageHint')}
        </p>
        {modelResponseLanguageLoadError ? (
          <p className="text-sm text-danger">{modelResponseLanguageLoadError}</p>
        ) : (
          <select
            className="input w-full max-w-xs"
            value={modelResponseLanguage}
            onChange={(e) => setModelResponseLanguage(e.target.value as ModelResponseLanguage)}
          >
            {MODEL_RESPONSE_LANGUAGE_OPTIONS.map((opt) => (
              <option key={opt} value={opt}>
                {t(`instanceConfig.other.modelResponseLanguageOptions.${opt}`)}
              </option>
            ))}
          </select>
        )}
      </div>
    </div>
  );
}
