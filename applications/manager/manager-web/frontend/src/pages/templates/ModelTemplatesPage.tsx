import { agentResourceReferencesPath } from '../../utils/agentTemplateNavigation';
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAsync } from '../../hooks/useAsync';
import { useListSearch } from '../../hooks/useListSearch';
import { ApiError, ModelTemplateApi } from '../../services/api';
import type { ModelTemplate } from '../../types';
import { Empty } from '../../components/Empty';
import { Pagination } from '../../components/Pagination';
import { ConfirmDialog } from '../../components/ConfirmDialog';
import { Switch } from '../../components/Switch';
import { TableColumnFilter } from '../../components/TableColumnFilter';
import {
  TableColumnSort,
  type ColumnSortValue,
} from '../../components/TableColumnSort';
import { ListSearchInput } from '../../components/ListSearchInput';
import { ModelTemplateModal } from './ModelTemplateModal';
import { connectionTestFailureDetail } from './modelConnectionTestMessage';
import { toast } from '../../stores/uiStore';
import { bumpGuideRevision } from '../../stores/guideStore';
import { useGuideAutoOpen } from '../../hooks/useGuideAutoOpen';
import { formatTime, truncate } from '../../utils/format';
import {
  deleteBlockedByReferences,
  disableBlockedByReferences,
  templateInUseMessage,
} from '../../utils/templateInUse';
import { useRouter } from '../../router';
import { ResourceExportButton, ResourceImportButton } from '../../components/ResourceImportExport';
import { WorkspaceNote } from '../../components/WorkspaceNote';

const MODEL_TYPE_OPTIONS = ['default', 'video', 'audio', 'vision', 'image_gen'] as const;
const MODEL_PROVIDER_OPTIONS = [
  'OpenAI',
  'Anthropic',
  'OpenRouter',
  'DashScope',
  'SiliconFlow',
  'InferenceAffinity',
] as const;

type ModelTemplateSortField =
  | 'template_name'
  | 'description'
  | 'model_provider'
  | 'model_id'
  | 'model_type'
  | 'api_base'
  | 'updated_at';

export function ModelTemplatesPage() {
  const { t, i18n } = useTranslation();
  const { navigate } = useRouter();
  const zh = i18n.language.startsWith('zh');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const { searchInput, setSearchInput, searchQuery } = useListSearch();
  const [providerFilter, setProviderFilter] = useState('');
  const [modelTypeFilter, setModelTypeFilter] = useState('');
  const [enabledFilter, setEnabledFilter] = useState<string>('');
  const [sortBy, setSortBy] = useState<ModelTemplateSortField | ''>('');
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('asc');

  /** 引导跳转：其他页面点「未配置 模型」跳过来时自动打开新建弹框 */
  useGuideAutoOpen('modelTemplateNew', () => {
    setEditing(null);
    setModalOpen(true);
  });

  const sortOptions = useMemo(
    () => [
      { value: 'asc' as const, label: t('common.sortAsc') },
      { value: 'desc' as const, label: t('common.sortDesc') },
      { value: '' as const, label: t('common.sortDefault') },
    ],
    [t],
  );

  const handleSortChange = (field: ModelTemplateSortField, value: ColumnSortValue) => {
    if (value === '') {
      setSortBy('');
      setSortOrder('asc');
    } else {
      setSortBy(field);
      setSortOrder(value);
    }
    setPage(1);
  };

  useEffect(() => {
    setPage(1);
  }, [searchQuery]);

  const { data, loading, error, reload } = useAsync(
    () =>
      ModelTemplateApi.list({
        page,
        page_size: pageSize,
        search: searchQuery,
        model_provider: providerFilter || undefined,
        model_type: modelTypeFilter || undefined,
        enabled: enabledFilter === '' ? undefined : enabledFilter === 'true',
        sort_by: sortBy || undefined,
        sort_order: sortBy ? sortOrder : undefined,
      }),
    [page, pageSize, searchQuery, providerFilter, modelTypeFilter, enabledFilter, sortBy, sortOrder]
  );

  const [items, setItems] = useState<ModelTemplate[]>([]);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<ModelTemplate | null>(null);
  const [delTarget, setDelTarget] = useState<ModelTemplate | null>(null);
  const [togglingId, setTogglingId] = useState<string | null>(null);
  const [testingId, setTestingId] = useState<string | null>(null);

  useEffect(() => {
    if (data?.items) {
      setItems(data.items);
    }
  }, [data]);

  const toggleEnabled = async (row: ModelTemplate, enabled: boolean) => {
    if (togglingId) return;
    const blocked = disableBlockedByReferences(enabled, row.reference_count, t);
    if (blocked) {
      toast('warn', blocked);
      return;
    }
    const previous = row.enabled;
    setItems((list) =>
      list.map((item) => (item.template_id === row.template_id ? { ...item, enabled } : item)),
    );
    setTogglingId(row.template_id);
    try {
      await ModelTemplateApi.update(row.template_id, { enabled });
      if (enabledFilter !== '' && enabled !== (enabledFilter === 'true')) {
        setItems((list) => list.filter((item) => item.template_id !== row.template_id));
      }
      toast('success', t('success.saved'));
    } catch (e) {
      setItems((list) =>
        list.map((item) => (item.template_id === row.template_id ? { ...item, enabled: previous } : item)),
      );
      const localized = templateInUseMessage(e, t, 'disable');
      toast('danger', localized ?? t('errors.saveFailedGeneric'));
    } finally {
      setTogglingId(null);
    }
  };

  const requestDelete = (row: ModelTemplate) => {
    const blocked = deleteBlockedByReferences(row.reference_count, t);
    if (blocked) {
      toast('warn', blocked);
      return;
    }
    setDelTarget(row);
  };

  const testConnection = async (row: ModelTemplate) => {
    if (testingId) return;
    setTestingId(row.template_id);
    try {
      const result = await ModelTemplateApi.testConnection(row.template_id);
      if (!result.ok) {
        const detail = connectionTestFailureDetail(result, t);
        toast(
          'danger',
          detail
            ? t('modelTemplate.testFailedWithDetail', { detail })
            : t('modelTemplate.testFailed'),
          9000,
        );
        return;
      }
      toast('success', t('modelTemplate.testOk'));
    } catch (e) {
      const detail = (e instanceof ApiError ? e.detail : '').trim();
      toast(
        'danger',
        detail
          ? t('modelTemplate.testFailedWithDetail', { detail })
          : t('modelTemplate.testFailed'),
        9000,
      );
    } finally {
      setTestingId(null);
    }
  };

  return (
    <>
      <div className="flex min-w-0 flex-col gap-4">
        <div className="page-header page-hero w-full min-w-0 flex-wrap items-start gap-y-3">
          <div className="min-w-[7.5rem] max-w-[20rem] shrink-0 sm:max-w-[32rem]">
            <div className="page-title truncate" title={t('modelTemplate.title')}>
              {t('modelTemplate.title')}
            </div>
            <div className="page-subtitle truncate" title={t('modelTemplate.subtitle')}>
              {t('modelTemplate.subtitle')}
            </div>
          </div>
          <div className="flex min-w-0 flex-1 flex-wrap items-center justify-end gap-2">
          <ListSearchInput
            value={searchInput}
            onChange={setSearchInput}
            placeholder={t('modelTemplate.searchPlaceholder')}
            className="basis-full sm:basis-auto"
          />
          <button className="btn sm" onClick={() => void reload()}>
            {t('common.refresh')}
          </button>
          <ResourceImportButton resourceType="model" onImported={() => void reload()} />
          <button
            className="btn primary sm"
            onClick={() => {
              setEditing(null);
              setModalOpen(true);
            }}
          >
            + {t('modelTemplate.new')}
          </button>
        </div>
      </div>

      <div className="flex w-full min-w-0 shrink-0 flex-col gap-4">
      <div className="card manager-page-table manager-page-table--hug !p-0">
        {loading ? (
          <div className="p-4 text-sm text-muted">{t('common.loading')}</div>
        ) : error ? (
          <div className="p-4 text-sm text-danger">{t('errors.loadFailed', { detail: error })}</div>
        ) : (
          <div className="overflow-x-auto">
          <table className="table w-max min-w-full">
            <thead>
              <tr>
                <th>
                  <TableColumnSort
                    label={t('modelTemplate.templateName')}
                    value={sortBy === 'template_name' ? sortOrder : ''}
                    options={sortOptions}
                    onChange={(value) => handleSortChange('template_name', value)}
                  />
                </th>
                <th>
                  <TableColumnSort
                    label={t('modelTemplate.templateDescription')}
                    value={sortBy === 'description' ? sortOrder : ''}
                    options={sortOptions}
                    onChange={(value) => handleSortChange('description', value)}
                  />
                </th>
                <th>
                  <div className="th-filter">
                    <span className="th-filter__label">{t('modelTemplate.modelProvider')}</span>
                    <TableColumnSort
                      iconOnly
                      label={t('modelTemplate.modelProvider')}
                      value={sortBy === 'model_provider' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('model_provider', value)}
                    />
                    <TableColumnFilter
                      iconOnly
                      label={t('modelTemplate.modelProvider')}
                      value={providerFilter}
                      options={[
                        { value: '', label: t('common.all') },
                        ...MODEL_PROVIDER_OPTIONS.map((provider) => ({
                          value: provider,
                          label: provider,
                        })),
                      ]}
                      onChange={(value) => {
                        setProviderFilter(value);
                        setPage(1);
                      }}
                    />
                  </div>
                </th>
                <th>
                  <TableColumnSort
                    label={t('modelTemplate.modelId')}
                    value={sortBy === 'model_id' ? sortOrder : ''}
                    options={sortOptions}
                    onChange={(value) => handleSortChange('model_id', value)}
                  />
                </th>
                <th className="w-[12rem] max-w-[12rem]">
                  <div className="th-filter">
                    <span className="th-filter__label">{t('modelTemplate.modelType')}</span>
                    <TableColumnSort
                      iconOnly
                      label={t('modelTemplate.modelType')}
                      value={sortBy === 'model_type' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('model_type', value)}
                    />
                    <TableColumnFilter
                      iconOnly
                      label={t('modelTemplate.modelType')}
                      value={modelTypeFilter}
                      options={[
                        { value: '', label: t('common.all') },
                        ...MODEL_TYPE_OPTIONS.map((type) => ({
                          value: type,
                          label: type,
                        })),
                      ]}
                      onChange={(value) => {
                        setModelTypeFilter(value);
                        setPage(1);
                      }}
                    />
                  </div>
                </th>
                <th>
                  <TableColumnSort
                    label={t('modelTemplate.apiBase')}
                    value={sortBy === 'api_base' ? sortOrder : ''}
                    options={sortOptions}
                    onChange={(value) => handleSortChange('api_base', value)}
                  />
                </th>
                <th>
                  <TableColumnFilter
                    label={t('common.enabled')}
                    value={enabledFilter}
                    options={[
                      { value: '', label: t('common.all') },
                      { value: 'true', label: t('common.enabled') },
                      { value: 'false', label: t('common.disabled') },
                    ]}
                    onChange={(value) => {
                      setEnabledFilter(value);
                      setPage(1);
                    }}
                  />
                </th>
                <th>{t('modelTemplate.referenceCount')}</th>
                <th>
                  <TableColumnSort
                    label={t('modelTemplate.updatedAt')}
                    value={sortBy === 'updated_at' ? sortOrder : ''}
                    options={sortOptions}
                    onChange={(value) => handleSortChange('updated_at', value)}
                  />
                </th>
                <th className="whitespace-nowrap min-w-[12.5rem]">{t('common.actions')}</th>
              </tr>
            </thead>
            <tbody>
              {items.length === 0 ? (
                <tr>
                  <td colSpan={10}>
                    <Empty text={t('common.empty')} />
                  </td>
                </tr>
              ) : items.map((row) => {
                const types = row.model_type;
                const providerClass = (row.model_provider ?? '').toLowerCase();
                return (
                  <tr key={row.template_id}>
                    <td className="align-top">
                      <div className="text-text-strong font-medium break-words">{row.template_name}</div>
                      <div className="text-[11px] text-muted mono break-all" title={row.template_id}>
                        {row.template_id}
                      </div>
                    </td>
                    <td className="text-[11px] text-muted max-w-[14rem]" title={row.description ?? undefined}>
                      {row.description ? truncate(row.description, 48) : '—'}
                    </td>
                    <td className="whitespace-nowrap"><span className={`tag ${providerClass}`}>{row.model_provider}</span></td>
                    <td className="mono text-xs min-w-[10rem] max-w-[18rem] break-all align-top text-text-strong" title={row.model_id}>
                      {row.model_id}
                    </td>
                    <td
                      className="w-[12rem] max-w-[12rem] align-top"
                      title={types.map(String).join(', ')}
                    >
                      <div className="flex max-w-full flex-wrap items-center gap-1 overflow-hidden">
                        {types.map((it) => (
                          <span key={String(it)} className={`tag ${String(it).toLowerCase()}`}>{String(it)}</span>
                        ))}
                      </div>
                    </td>
                    <td className="mono text-[11px] text-muted max-w-[12rem]" title={row.api_base}>
                      {truncate(row.api_base, 36)}
                    </td>
                    <td className="whitespace-nowrap">
                      <Switch
                        checked={row.enabled}
                        disabled={togglingId === row.template_id}
                        aria-label={row.enabled ? t('common.enabled') : t('common.disabled')}
                        onChange={(enabled) => void toggleEnabled(row, enabled)}
                      />
                    </td>
                    <td className="whitespace-nowrap">
                      {row.reference_count > 0 ? (
                        <button type="button"
                          className="tag cursor-pointer"
                          title={t('modelTemplate.referenceHint')}
                          onClick={() => navigate(agentResourceReferencesPath('model', row.template_id, row.template_name))}
                        >
                          {row.reference_count}
                        </button>
                      ) : (
                        <span className="text-[11px] text-muted">0</span>
                      )}
                    </td>
                    <td className="mono text-[11px] text-muted whitespace-nowrap">{formatTime(row.updated_at)}</td>
                    <td className="whitespace-nowrap min-w-[12.5rem]">
                      <div className="flex items-center gap-1">
                        <button
                          className="btn sm ghost"
                          disabled={testingId === row.template_id}
                          onClick={() => void testConnection(row)}
                        >
                          {testingId === row.template_id
                            ? t('modelTemplate.testingConnection')
                            : t('modelTemplate.testConnection')}
                        </button>
                        <button
                          className="btn sm ghost"
                          onClick={() => {
                            setEditing(row);
                            setModalOpen(true);
                          }}
                        >
                          {t('common.edit')}
                        </button>
                        <ResourceExportButton resourceType="model" resourceIds={[row.template_id]} />
                        <button className="btn sm danger" onClick={() => requestDelete(row)}>
                          {t('common.delete')}
                        </button>
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          </div>
        )}
      </div>

      {data && (
        <Pagination
          page={page}
          pageSize={pageSize}
          total={data.total ?? data.items.length}
          onChange={(p, ps) => {
            setPage(p);
            setPageSize(ps);
          }}
        />
      )}
      <WorkspaceNote title={t('modelTemplate.title')}>
        {t('modelTemplate.subtitle')}
        {zh ? '。' : '. '}
        {zh
          ? '保存后，在 Agent 或集群配置中引用；修改已被引用的资源前，请先查看关联模板和集群。'
          : 'Reference saved resources from an Agent or cluster configuration. Review linked templates and clusters before changing a referenced resource.'}
      </WorkspaceNote>
      </div>
      </div>

      <ModelTemplateModal
        open={modalOpen}
        template={editing}
        onClose={() => setModalOpen(false)}
        onSaved={() => {
          setModalOpen(false);
          bumpGuideRevision();
          void reload();
        }}
      />

      <ConfirmDialog
        open={!!delTarget}
        message={t('modelTemplate.deleteConfirm')}
        danger
        onConfirm={async () => {
          if (!delTarget) return;
          try {
            await ModelTemplateApi.remove(delTarget.template_id);
            toast('success', t('success.deleted'));
            bumpGuideRevision();
            void reload();
          } catch (e) {
            const localized = templateInUseMessage(e, t, 'delete');
            toast('danger', localized ?? t('errors.deleteFailedGeneric'));
          }
        }}
        onClose={() => setDelTarget(null)}
      />
    </>
  );
}
