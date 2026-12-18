import { useEffect, useMemo, useRef, useState, type ChangeEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfirmDialog } from '../../components/ConfirmDialog';
import { Empty } from '../../components/Empty';
import { ListSearchInput } from '../../components/ListSearchInput';
import { Pagination } from '../../components/Pagination';
import { Switch } from '../../components/Switch';
import { TableColumnFilter } from '../../components/TableColumnFilter';
import {
  TableColumnSort,
  type ColumnSortValue,
} from '../../components/TableColumnSort';
import { useAsync } from '../../hooks/useAsync';
import { useGuideAutoOpen } from '../../hooks/useGuideAutoOpen';
import { useListSearch } from '../../hooks/useListSearch';
import { bumpGuideRevision } from '../../stores/guideStore';
import { ApiError, ContainerTemplateApi, ServiceConfigTemplateApi } from '../../services/api';
import { toast } from '../../stores/uiStore';
import type { ContainerTemplate } from '../../types';
import { formatTime, truncate } from '../../utils/format';
import { formI18nMessage } from '../../utils/formI18n';
import {
  downloadJson,
  exportContainerRawdata,
  exportFilename,
  parseConfigSyncImport,
  parseStandaloneContainerImport,
} from '../../utils/serviceConfigExport';
import { useRouter } from '../../router';
import { runtimeCatalogPath, runtimeClusterReturnPath } from '../../utils/runtimeResourceNavigation';
import { ContainerTemplateModal } from './ContainerTemplateModal';
import { WorkspaceNote } from '../../components/WorkspaceNote';
import './ServiceConfigTemplatesPage.css';

type ContainerTemplateSortField = 'template_name' | 'container_id' | 'updated_at';

/**
 * 容器模板列表页：维护 AgentServer / Sandbox 容器的可复用运行规格，
 * 供运行时模板绑定（binding 关系见运行时模板编辑页）。
 */
export function ContainerTemplatesPage() {
  const { t } = useTranslation();
  const { params, navigate } = useRouter();
  const runtimeCatalog = runtimeCatalogPath('service-config-templates', params);
  const clusterReturnPath = runtimeClusterReturnPath(params);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [enabledFilter, setEnabledFilter] = useState('');
  const [sortBy, setSortBy] = useState<ContainerTemplateSortField | ''>('');
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('asc');
  const { searchInput, setSearchInput, searchQuery } = useListSearch();

  const sortOptions = useMemo(
    () => [
      { value: 'asc' as const, label: t('common.sortAsc') },
      { value: 'desc' as const, label: t('common.sortDesc') },
      { value: '' as const, label: t('common.sortDefault') },
    ],
    [t],
  );

  const handleSortChange = (field: ContainerTemplateSortField, value: ColumnSortValue) => {
    if (value === '') {
      setSortBy('');
      setSortOrder('asc');
    } else {
      setSortBy(field);
      setSortOrder(value);
    }
    setPage(1);
  };

  const { data, loading, error, reload } = useAsync(
    () =>
      ContainerTemplateApi.list({
        page,
        page_size: pageSize,
        search: searchQuery,
        enabled: enabledFilter === '' ? undefined : enabledFilter === 'true',
        sort_by: sortBy || undefined,
        sort_order: sortBy ? sortOrder : undefined,
      }),
    [page, pageSize, searchQuery, enabledFilter, sortBy, sortOrder],
  );
  const [items, setItems] = useState<ContainerTemplate[]>([]);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<ContainerTemplate | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<ContainerTemplate | null>(null);
  const [togglingId, setTogglingId] = useState<string | null>(null);
  const [importing, setImporting] = useState(false);
  const importInputRef = useRef<HTMLInputElement>(null);

  const handleExport = (row: ContainerTemplate) => {
    downloadJson(exportFilename(row), exportContainerRawdata(row));
    toast('success', t('serviceConfigTemplate.exportOk'));
  };

  const handleImportFile = (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      void (async () => {
        setImporting(true);
        try {
          const text = String(reader.result ?? '');
          const parsed = JSON.parse(text) as unknown;
          const container = parseStandaloneContainerImport(parsed);
          if (container) {
            await ContainerTemplateApi.create(container);
            toast('success', t('containerTemplate.importOk'));
          } else {
            const saved = await ServiceConfigTemplateApi.importTemplates(parseConfigSyncImport(parsed));
            const prepared = saved.find((row) => row.enabled);
            if (clusterReturnPath && prepared) {
              const context = new URLSearchParams(params);
              context.set('preparedRuntime', prepared.template_id);
              navigate(runtimeCatalogPath('container-templates', context), { replace: true });
            }
            toast('success', saved.length > 1
              ? t('serviceConfigTemplate.importOkMany', { count: saved.length })
              : t('serviceConfigTemplate.importOk'));
          }
          void reload();
          bumpGuideRevision();
        } catch (err) {
          if (err instanceof SyntaxError) {
            console.debug('container template import JSON parse failed', err);
            toast('danger', t('errors.invalidJson'));
          } else {
            const localized = formI18nMessage(err, t);
            toast(
              'danger',
              localized
                ?? t('serviceConfigTemplate.importFailed', {
                  detail:
                    err instanceof ApiError
                      ? err.detail
                      : err instanceof Error
                        ? err.message
                        : String(err),
                }),
            );
          }
        } finally {
          setImporting(false);
        }
      })();
    };
    reader.onerror = () => {
      toast('danger', t('serviceConfigTemplate.importReadFailed'));
    };
    reader.readAsText(file, 'UTF-8');
  };

  useEffect(() => setPage(1), [searchQuery]);
  useEffect(() => {
    if (data?.items) setItems(data.items);
  }, [data]);

  // 配置引导「新建容器模板」跳转后自动打开弹框
  useGuideAutoOpen('containerTemplateNew', () => {
    setEditing(null);
    setModalOpen(true);
  });

  const toggleEnabled = async (row: ContainerTemplate, enabled: boolean) => {
    if (togglingId) return;
    const previous = row.enabled;
    setItems((current) =>
      current.map((item) => item.template_id === row.template_id ? { ...item, enabled } : item),
    );
    setTogglingId(row.template_id);
    try {
      await ContainerTemplateApi.update(row.template_id, { enabled });
      bumpGuideRevision();
      toast('success', t('success.saved'));
    } catch (toggleError) {
      setItems((current) =>
        current.map((item) =>
          item.template_id === row.template_id ? { ...item, enabled: previous } : item,
        ),
      );
      toast('danger', t('errors.saveFailed', {
        detail: toggleError instanceof ApiError ? toggleError.detail : (toggleError as Error).message,
      }));
    } finally {
      setTogglingId(null);
    }
  };

  return (
    <>
      <div className="manager-page flex min-w-0 flex-col gap-4">
        {clusterReturnPath && (
          <div className="flex flex-wrap items-center justify-between gap-3 text-sm">
            <span className="text-muted">{t('containerTemplate.prepareClusterHint')}</span>
            <div className="flex flex-wrap gap-2">
              <button className="btn sm" onClick={() => navigate(clusterReturnPath)}>{t('containerTemplate.backToClusterRuntime')}</button>
              <button className="btn sm primary" onClick={() => navigate(runtimeCatalog)}>{t('containerTemplate.goToRuntime')}</button>
            </div>
          </div>
        )}
        <div className="page-header page-hero w-full min-w-0 flex-wrap items-start gap-y-3">
          <div className="min-w-[7.5rem] max-w-[20rem] shrink-0 sm:max-w-[32rem]">
            <div className="page-title truncate" title={t('containerTemplate.title')}>
              {t('containerTemplate.title')}
            </div>
            <div className="page-subtitle truncate" title={t('containerTemplate.subtitle')}>
              {t('containerTemplate.subtitle')}
            </div>
          </div>
          <div className="flex min-w-0 flex-1 flex-wrap items-center justify-end gap-2">
            <ListSearchInput value={searchInput} onChange={setSearchInput} placeholder={t('containerTemplate.searchPlaceholder')} className="basis-full sm:basis-auto" />
            <button className="btn sm" onClick={() => void reload()}>{t('common.refresh')}</button>
            <input
              ref={importInputRef}
              type="file"
              accept="application/json,.json"
              className="hidden"
              onChange={handleImportFile}
            />
            <button
              className="btn sm"
              disabled={importing}
              title={t('containerTemplate.importJsonHint')}
              onClick={() => importInputRef.current?.click()}
            >
              {importing ? t('common.loading') : t('serviceConfigTemplate.import')}
            </button>
            <button className="btn primary sm" onClick={() => { setEditing(null); setModalOpen(true); }}>
              + {t('containerTemplate.new')}
            </button>
          </div>
        </div>

        <div className="flex w-full min-w-0 shrink-0 flex-col gap-4">
        <div className="card !p-0">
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
                        label={t('containerTemplate.templateName')}
                        value={sortBy === 'template_name' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('template_name', value)}
                      />
                    </th>
                    <th>
                      <TableColumnSort
                        label={t('containerTemplate.containerId')}
                        value={sortBy === 'container_id' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('container_id', value)}
                      />
                    </th>
                    <th>{t('containerTemplate.image')}</th>
                    <th>
                      <TableColumnFilter
                        label={t('common.enabled')}
                        value={enabledFilter}
                        options={[
                          { value: '', label: t('common.all') },
                          { value: 'true', label: t('common.enabled') },
                          { value: 'false', label: t('common.disabled') },
                        ]}
                        onChange={(value) => { setEnabledFilter(value); setPage(1); }}
                      />
                    </th>
                    <th>{t('containerTemplate.referenceCount')}</th>
                    <th>
                      <TableColumnSort
                        label={t('containerTemplate.updatedAt')}
                        value={sortBy === 'updated_at' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('updated_at', value)}
                      />
                    </th>
                    <th className="whitespace-nowrap min-w-[9.5rem]">{t('common.actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {items.length === 0 ? (
                    <tr><td colSpan={7}><Empty text={t('containerTemplate.empty')} /></td></tr>
                  ) : items.map((row) => (
                    <tr key={row.template_id}>
                      <td className="align-top">
                        <div className="flex items-center gap-2">
                          <span className="text-text-strong font-medium break-words">{row.template_name}</span>
                          {!!row.data?.deployment_default && <span className="tag shrink-0">{t('containerTemplate.deploymentDefault')}</span>}
                        </div>
                        <div className="text-[11px] text-muted mono break-all" title={row.template_id}>{row.template_id}</div>
                      </td>
                      <td className="mono text-xs min-w-[10rem] max-w-[18rem] break-all align-top text-text-strong" title={row.container_id}>
                        {row.container_id}
                      </td>
                      <td className="mono text-[11px] text-muted max-w-[16rem]" title={row.image}>
                        {truncate(row.image, 36) || '—'}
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
                          <button
                            type="button"
                            className="tag cursor-pointer"
                            title={t('containerTemplate.referenceHint')}
                            onClick={() => navigate(runtimeCatalog)}
                          >
                            {row.reference_count}
                          </button>
                        ) : (
                          <span className="text-[11px] text-muted">0</span>
                        )}
                      </td>
                      <td className="mono text-[11px] text-muted whitespace-nowrap">{formatTime(row.updated_at)}</td>
                      <td className="whitespace-nowrap min-w-[9.5rem]">
                        <div className="flex items-center gap-1">
                          <button className="btn sm" onClick={() => handleExport(row)}>{t('serviceConfigTemplate.export')}</button>
                          <button className="btn sm ghost" onClick={() => { setEditing(row); setModalOpen(true); }}>{t('common.edit')}</button>
                          <button className="btn sm danger" onClick={() => setDeleteTarget(row)}>{t('common.delete')}</button>
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
        {data ? (
          <Pagination page={page} pageSize={pageSize} total={data.total ?? data.items.length} onChange={(nextPage, nextSize) => { setPage(nextPage); setPageSize(nextSize); }} />
        ) : null}
        <WorkspaceNote title={t('containerTemplate.workspaceNoteTitle')} action={<button className="btn sm" type="button" onClick={() => navigate(runtimeCatalog)}>{t('containerTemplate.goToRuntime')}</button>}>
          {t('containerTemplate.workspaceNoteBody')}
        </WorkspaceNote>
        </div>
      </div>
      <ContainerTemplateModal
        open={modalOpen}
        template={editing}
        onClose={() => setModalOpen(false)}
        onSaved={() => { setModalOpen(false); void reload(); bumpGuideRevision(); }}
      />
      <ConfirmDialog
        open={!!deleteTarget}
        message={t('containerTemplate.deleteConfirm', { name: deleteTarget?.template_name ?? '' })}
        danger
        onConfirm={async () => {
          if (!deleteTarget) return;
          try {
            await ContainerTemplateApi.remove(deleteTarget.template_id);
            toast('success', t('success.deleted'));
            void reload();
            bumpGuideRevision();
          } catch (deleteError) {
            toast('danger', t('errors.deleteFailed', {
              detail: deleteError instanceof ApiError ? deleteError.detail : (deleteError as Error).message,
            }));
          }
        }}
        onClose={() => setDeleteTarget(null)}
      />
    </>
  );
}
