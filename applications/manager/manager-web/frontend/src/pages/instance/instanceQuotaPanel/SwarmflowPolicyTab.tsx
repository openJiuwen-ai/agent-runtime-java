import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../../../auth/AuthContext';
import { ApiError, hasPermission, TeamSwarmflowApi } from '../../../services/api';
import { useAsync } from '../../../hooks/useAsync';
import { useFormDirty } from '../../../hooks/useFormDirty';
import type {
  TeamSwarmflowPayload,
  TeamSwarmflowPolicy,
  WorkspaceQuotaMatchExpr,
} from '../../../types';
import { Empty } from '../../../components/Empty';
import { ConfirmDialog } from '../../../components/ConfirmDialog';
import { Modal, ModalCancelButton } from '../../../components/Modal';
import { MatchExprEditor } from '../../../components/MatchExprEditor';
import { Pagination } from '../../../components/Pagination';
import { Switch } from '../../../components/Switch';
import { LimitedTextInput } from '../../../components/LimitedTextInput';
import { HintTooltip } from '../../../components/HintTooltip';
import { toast } from '../../../stores/uiStore';
import { formatTime } from '../../../utils/format';
import { matchExprToEditorString } from '../../../utils/matchExpr';

const FIELD_MAX_LENGTH = {
  policy_name: 128,
  policy_desc: 512,
} as const;

// 与 gateway 接收端 TeamSwarmflowConfigPayload / jiuwenswarm 归一化的取值边界一致。
const SWARMFLOW_BOUNDS = {
  max_workflows: { min: 1, max: 10000, default: 16 },
  agents_per_run: { min: 1, max: 10000, default: 8 },
  max_agents_total: { min: 1, max: 100000, default: 32 },
  swarmflow_budget: { min: 1, max: 2147483647 },
} as const;

function clipField(value: string, max: number): string {
  return value.slice(0, max);
}

function isFullMatch(expr: WorkspaceQuotaMatchExpr | undefined): boolean {
  if (expr == null) return true;
  if (Array.isArray(expr)) return expr.length === 0;
  const text = String(expr).trim();
  if (!text || text === '[]') return true;
  return !text.includes('==') && !text.includes('!=') && !text.includes(' in ');
}

function editorToMatchExpr(value: string): WorkspaceQuotaMatchExpr {
  const text = value.trim();
  if (!text) return [];
  if (text.startsWith('[')) {
    try {
      const parsed: unknown = JSON.parse(text);
      if (Array.isArray(parsed)) return parsed.map((item) => String(item));
    } catch {
      /* keep as string */
    }
  }
  return text;
}

interface FormState {
  policyName: string;
  policyDesc: string;
  matchExpr: string;
  priority: number;
  allowed: boolean;
  defaultEnabled: boolean;
  maxWorkflows: number;
  agentsPerRun: number;
  maxAgentsTotal: number;
  swarmflowBudget: number | null;
  enabled: boolean;
}

const emptyForm: FormState = {
  policyName: 'team-swarmflow',
  policyDesc: '',
  matchExpr: '',
  priority: 0,
  allowed: true,
  defaultEnabled: false,
  maxWorkflows: SWARMFLOW_BOUNDS.max_workflows.default,
  agentsPerRun: SWARMFLOW_BOUNDS.agents_per_run.default,
  maxAgentsTotal: SWARMFLOW_BOUNDS.max_agents_total.default,
  swarmflowBudget: null,
  enabled: true,
};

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

function payloadFromForm(form: FormState): TeamSwarmflowPayload {
  return {
    allowed: form.allowed,
    default_enabled: form.defaultEnabled,
    max_workflows: form.maxWorkflows,
    // Agent 两项上限为必填域，与 max_workflows 一样恒下发；
    // 留空的 swarmflow_budget 不下发：缺键表示无上限，
    // 与 jiuwenswarm `_normalize_swarmflow`（null/无效即删键）语义一致。
    agents_per_run: form.agentsPerRun,
    max_agents_total: form.maxAgentsTotal,
    ...(form.swarmflowBudget != null ? { swarmflow_budget: form.swarmflowBudget } : {}),
  };
}

export function SwarmflowPolicyTab({ instanceId }: { instanceId: string }) {
  const { t } = useTranslation();
  const { user } = useAuth();
  const canWrite = hasPermission(user, 'quota:write');
  const { data, loading, error, reload } = useAsync(
    () => TeamSwarmflowApi.list(instanceId),
    [instanceId],
  );
  const rows = data?.items ?? [];
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(5);
  const paged = useMemo(() => {
    const totalPages = Math.max(1, Math.ceil(rows.length / pageSize));
    const safePage = Math.min(page, totalPages);
    const offset = (safePage - 1) * pageSize;
    return rows.slice(offset, offset + pageSize);
  }, [rows, page, pageSize]);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<TeamSwarmflowPolicy | null>(null);
  const [form, setForm] = useState<FormState>(emptyForm);
  const [saving, setSaving] = useState(false);
  const [delTarget, setDelTarget] = useState<TeamSwarmflowPolicy | null>(null);
  const { markClean, isDirty } = useFormDirty(modalOpen);

  useEffect(() => {
    if (!modalOpen) return;
    const payload = editing?.swarmflow;
    const next: FormState = editing
      ? {
          policyName: clipField(editing.policy_name ?? '', FIELD_MAX_LENGTH.policy_name),
          policyDesc: clipField(editing.policy_desc ?? '', FIELD_MAX_LENGTH.policy_desc),
          matchExpr: matchExprToEditorString(
            Array.isArray(editing.match_expr) || typeof editing.match_expr === 'string'
              ? editing.match_expr
              : '',
          ),
          priority: editing.priority,
          allowed: payload?.allowed ?? true,
          defaultEnabled: payload?.default_enabled ?? false,
          maxWorkflows:
            payload && Number.isInteger(payload.max_workflows)
              ? payload.max_workflows
              : SWARMFLOW_BOUNDS.max_workflows.default,
          agentsPerRun:
            payload && Number.isInteger(payload.agents_per_run as number)
              ? (payload.agents_per_run as number)
              : SWARMFLOW_BOUNDS.agents_per_run.default,
          maxAgentsTotal:
            payload && Number.isInteger(payload.max_agents_total as number)
              ? (payload.max_agents_total as number)
              : SWARMFLOW_BOUNDS.max_agents_total.default,
          swarmflowBudget:
            payload && Number.isInteger(payload.swarmflow_budget as number)
              ? (payload.swarmflow_budget as number)
              : null,
          enabled: editing.enabled,
        }
      : emptyForm;
    setForm(next);
    markClean(next);
  }, [modalOpen, editing, markClean]);

  const update = <K extends keyof FormState>(key: K, value: FormState[K]) => {
    setForm((current) => ({ ...current, [key]: value }));
  };

  const optionalInt = (raw: string, key: 'swarmflowBudget') => {
    // 允许暂空（null = 沿用引擎默认）；非法输入暂存 NaN，保存时统一校验拦截
    update(key, raw === '' ? null : Number(raw));
  };

  const save = async () => {
    const name = form.policyName.trim();
    if (!name) {
      toast('warn', t('instanceDetail.teamSwarmflow.fieldRequired', {
        field: t('instanceDetail.teamSwarmflow.policyName'),
      }));
      return;
    }
    if (!Number.isInteger(form.priority)) {
      toast('warn', t('instanceDetail.teamSwarmflow.invalidPriority'));
      return;
    }
    // 逐字段定位非法项，提示具体配置项与取值范围；可选字段留空（null）视为沿用引擎默认
    const numericChecks = [
      {
        label: t('instanceDetail.teamSwarmflow.maxWorkflows'),
        value: form.maxWorkflows,
        min: SWARMFLOW_BOUNDS.max_workflows.min,
        max: SWARMFLOW_BOUNDS.max_workflows.max,
      },
      {
        label: t('instanceDetail.teamSwarmflow.agentsPerRun'),
        value: form.agentsPerRun,
        min: SWARMFLOW_BOUNDS.agents_per_run.min,
        max: SWARMFLOW_BOUNDS.agents_per_run.max,
      },
      {
        label: t('instanceDetail.teamSwarmflow.maxAgentsTotal'),
        value: form.maxAgentsTotal,
        min: SWARMFLOW_BOUNDS.max_agents_total.min,
        max: SWARMFLOW_BOUNDS.max_agents_total.max,
      },
      {
        label: t('instanceDetail.teamSwarmflow.swarmflowBudget'),
        value: form.swarmflowBudget,
        min: SWARMFLOW_BOUNDS.swarmflow_budget.min,
        max: SWARMFLOW_BOUNDS.swarmflow_budget.max,
      },
    ];
    const invalidNumeric = numericChecks.find(
      ({ value, min, max }) => value != null && (!Number.isInteger(value) || value < min || value > max),
    );
    if (invalidNumeric) {
      toast('warn', t('instanceDetail.teamSwarmflow.invalidField', {
        field: invalidNumeric.label,
        min: invalidNumeric.min,
        max: invalidNumeric.max,
      }));
      return;
    }
    // 关系校验仅约束本次实际修改的两项：存量越界行（旧数据允许的组合）原样保存不被卡死，
    // 存量 null 行按兜底默认值对齐后比较
    const capsUnchanged =
      form.agentsPerRun === (editing?.swarmflow?.agents_per_run ?? SWARMFLOW_BOUNDS.agents_per_run.default) &&
      form.maxAgentsTotal === (editing?.swarmflow?.max_agents_total ?? SWARMFLOW_BOUNDS.max_agents_total.default);
    if (!capsUnchanged && form.agentsPerRun > form.maxAgentsTotal) {
      toast('warn', t('instanceDetail.teamSwarmflow.agentsExceedTotal'));
      return;
    }
    setSaving(true);
    try {
      await TeamSwarmflowApi.upsert(instanceId, {
        policy_id: editing?.policy_id,
        policy_name: name,
        policy_desc: form.policyDesc.trim() || null,
        match_expr: editorToMatchExpr(form.matchExpr),
        priority: form.priority,
        swarmflow: payloadFromForm(form),
        enabled: form.enabled,
      });
      toast('success', t('common.save'));
      setModalOpen(false);
      await reload();
    } catch (e) {
      toast('danger', t('errors.saveFailed', { detail: e instanceof ApiError ? e.detail : (e as Error).message }));
    } finally {
      setSaving(false);
    }
  };

  const remove = async (row: TeamSwarmflowPolicy) => {
    try {
      await TeamSwarmflowApi.remove(instanceId, row.policy_id);
      toast('success', t('success.deleted'));
      setDelTarget(null);
      await reload();
    } catch (e) {
      toast('danger', t('errors.deleteFailed', { detail: e instanceof ApiError ? e.detail : (e as Error).message }));
    }
  };

  return (
    <>
      <div className="quota-section__content">
        <div className="page-header quota-section__header">
          <div className="quota-section__heading">
            <h5 className="quota-section__title">{t('instanceDetail.teamSwarmflow.tabs.policy')}</h5>
            <p className="quota-section__description">{t('instanceDetail.teamSwarmflow.subtitle')}</p>
            <div className="mt-2 text-sm text-muted">
              <div className="font-medium text-[var(--text-strong)]">{t('instanceDetail.teamSwarmflow.effectiveTitle')}</div>
              <div className="mt-0.5 whitespace-normal">{t('instanceDetail.teamSwarmflow.effectiveRule')}</div>
            </div>
          </div>
          <div className="quota-section__actions">
            <button className="btn sm" onClick={() => void reload()}>
              {t('common.refresh')}
            </button>
            {canWrite && (
              <button
                className="btn primary sm"
                onClick={() => {
                  setEditing(null);
                  setModalOpen(true);
                }}
              >
                + {t('instanceDetail.teamSwarmflow.new')}
              </button>
            )}
          </div>
        </div>

        <div className="quota-section__table">
          {loading ? (
            <div className="p-4 text-sm text-muted">{t('common.loading')}</div>
          ) : error ? (
            <div className="p-4 text-sm text-danger">{t('errors.loadFailed', { detail: error })}</div>
          ) : (
            <div className="overflow-x-auto">
              <table className="table w-max min-w-full">
                <thead>
                  <tr>
                    <th>{t('instanceDetail.teamSwarmflow.policyName')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.matchExpr')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.priority')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.allowed')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.defaultEnabled')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.maxWorkflows')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.agentsPerRun')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.maxAgentsTotal')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.swarmflowBudget')}</th>
                    <th>{t('common.enabled')}</th>
                    <th>{t('instanceDetail.teamSwarmflow.updatedAt')}</th>
                    <th>{t('common.actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.length === 0 ? (
                    <tr>
                      <td colSpan={12}>
                        <Empty text={t('common.empty')} />
                      </td>
                    </tr>
                  ) : (
                    paged.map((row) => (
                      <tr key={row.policy_id}>
                        <td>
                          <div className="font-medium">{row.policy_name}</div>
                          {row.policy_desc ? (
                            <div className="text-xs text-muted">{row.policy_desc}</div>
                          ) : null}
                        </td>
                        <td
                          className="mono text-[11px] max-w-[8rem]"
                          title={
                            isFullMatch(row.match_expr)
                              ? t('instanceDetail.teamSwarmflow.fullMatch')
                              : matchExprToEditorString(
                                  Array.isArray(row.match_expr) || typeof row.match_expr === 'string'
                                    ? row.match_expr
                                    : '',
                                )
                          }
                        >
                          <div className="truncate">
                            {isFullMatch(row.match_expr)
                              ? t('instanceDetail.teamSwarmflow.fullMatch')
                              : matchExprToEditorString(
                                  Array.isArray(row.match_expr) || typeof row.match_expr === 'string'
                                    ? row.match_expr
                                    : '',
                                )}
                          </div>
                        </td>
                        <td>{row.priority}</td>
                        <td>{row.swarmflow?.allowed ? t('common.yes') : t('common.no')}</td>
                        <td>{row.swarmflow?.default_enabled ? t('common.yes') : t('common.no')}</td>
                        <td>{row.swarmflow?.max_workflows ?? '—'}</td>
                        <td>{row.swarmflow?.agents_per_run ?? '—'}</td>
                        <td>{row.swarmflow?.max_agents_total ?? '—'}</td>
                        <td>{row.swarmflow?.swarmflow_budget ?? '—'}</td>
                        <td>
                          <Switch
                            checked={row.enabled}
                            disabled={!canWrite}
                            aria-label={t('common.enabled')}
                            onChange={(checked) => {
                              void TeamSwarmflowApi.upsert(instanceId, {
                                policy_id: row.policy_id,
                                policy_name: row.policy_name,
                                policy_desc: row.policy_desc,
                                match_expr: row.match_expr,
                                priority: row.priority,
                                swarmflow: row.swarmflow,
                                enabled: checked,
                              }).then(async () => {
                                await reload();
                              }).catch((e) => {
                                toast('danger', t('errors.saveFailed', {
                                  detail: e instanceof ApiError ? e.detail : (e as Error).message,
                                }));
                              });
                            }}
                          />
                        </td>
                        <td>{formatTime(row.updated_at)}</td>
                        <td className="whitespace-nowrap">
                          {canWrite && (
                            <>
                              <button
                                className="btn sm ghost"
                                onClick={() => {
                                  setEditing(row);
                                  setModalOpen(true);
                                }}
                              >
                                {t('common.edit')}
                              </button>
                              <button className="btn sm ghost text-danger" onClick={() => setDelTarget(row)}>
                                {t('common.delete')}
                              </button>
                            </>
                          )}
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          )}
        </div>

        {rows.length > 0 && (
          <div className="quota-section__footer">
            <Pagination
              page={page}
              pageSize={pageSize}
              total={rows.length}
              loading={loading}
              error={error}
              onChange={(nextPage, nextPageSize) => {
                setPage(nextPage);
                setPageSize(nextPageSize);
              }}
            />
          </div>
        )}
      </div>

      <Modal
        open={modalOpen}
        title={editing ? t('instanceDetail.teamSwarmflow.edit') : t('instanceDetail.teamSwarmflow.new')}
        onClose={() => setModalOpen(false)}
        dirty={isDirty(form)}
        size="lg"
        footer={
          <>
            <ModalCancelButton />
            <button className="btn primary" onClick={() => void save()} disabled={saving}>
              {saving ? t('common.loading') : t('common.save')}
            </button>
          </>
        }
      >
        <div className="grid grid-cols-1 gap-3">
          <div className="grid grid-cols-1 md:grid-cols-[3fr_1fr] gap-3">
            <div className="min-w-0">
              <FieldLabel required>{t('instanceDetail.teamSwarmflow.policyName')}</FieldLabel>
              <LimitedTextInput
                value={form.policyName}
                maxLength={FIELD_MAX_LENGTH.policy_name}
                onChange={(value) => update('policyName', value)}
              />
            </div>
            <div className="min-w-0">
              <div className="flex items-center gap-1">
                <FieldLabel required>{t('instanceDetail.teamSwarmflow.priority')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.priorityHint')} />
              </div>
              <input
                className="input w-full"
                type="number"
                step={1}
                value={Number.isInteger(form.priority) ? form.priority : ''}
                onChange={(e) => update('priority', e.target.value === '' ? Number.NaN : Number(e.target.value))}
              />
            </div>
          </div>
          <div>
            <FieldLabel>{t('instanceDetail.teamSwarmflow.policyDesc')}</FieldLabel>
            <LimitedTextInput
              value={form.policyDesc}
              maxLength={FIELD_MAX_LENGTH.policy_desc}
              onChange={(value) => update('policyDesc', value)}
            />
          </div>
          <div>
            <FieldLabel required>{t('instanceDetail.teamSwarmflow.matchExpr')}</FieldLabel>
            <MatchExprEditor agentResourceInstanceId={instanceId} value={form.matchExpr} onChange={(value) => update('matchExpr', value)} />
          </div>
          <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
            <div>
              <div className="flex items-center gap-1">
                <FieldLabel required>{t('instanceDetail.teamSwarmflow.allowed')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.allowedHint')} />
              </div>
              <div className="mt-1.5">
                <Switch
                  checked={form.allowed}
                  aria-label={t('instanceDetail.teamSwarmflow.allowed')}
                  onChange={(checked) => update('allowed', checked)}
                />
              </div>
            </div>
            <div>
              <div className="flex items-center gap-1">
                <FieldLabel required>{t('instanceDetail.teamSwarmflow.defaultEnabled')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.defaultEnabledHint')} />
              </div>
              <div className="mt-1.5">
                <Switch
                  checked={form.defaultEnabled}
                  aria-label={t('instanceDetail.teamSwarmflow.defaultEnabled')}
                  onChange={(checked) => update('defaultEnabled', checked)}
                />
              </div>
            </div>
          </div>
          <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
            <div>
              <div className="flex items-center gap-1">
                <FieldLabel required>{t('instanceDetail.teamSwarmflow.maxWorkflows')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.maxWorkflowsHint')} />
              </div>
              <input
                className="input w-full"
                type="number"
                min={SWARMFLOW_BOUNDS.max_workflows.min}
                max={SWARMFLOW_BOUNDS.max_workflows.max}
                step={1}
                value={Number.isInteger(form.maxWorkflows) ? form.maxWorkflows : ''}
                onChange={(e) => update('maxWorkflows', e.target.value === '' ? Number.NaN : Number(e.target.value))}
              />
            </div>
            <div>
              <div className="flex items-center gap-1">
                <FieldLabel>{t('instanceDetail.teamSwarmflow.swarmflowBudget')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.swarmflowBudgetHint')} />
              </div>
              <input
                className="input w-full"
                type="number"
                min={SWARMFLOW_BOUNDS.swarmflow_budget.min}
                max={SWARMFLOW_BOUNDS.swarmflow_budget.max}
                step={1}
                placeholder={t('instanceDetail.teamSwarmflow.noLimitPlaceholder')}
                value={form.swarmflowBudget == null ? '' : form.swarmflowBudget}
                onChange={(e) => optionalInt(e.target.value, 'swarmflowBudget')}
              />
            </div>
          </div>
          <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
            <div>
              <div className="flex items-center gap-1">
                <FieldLabel required>{t('instanceDetail.teamSwarmflow.agentsPerRun')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.agentsPerRunHint')} />
              </div>
              <input
                className="input w-full"
                type="number"
                min={SWARMFLOW_BOUNDS.agents_per_run.min}
                max={SWARMFLOW_BOUNDS.agents_per_run.max}
                step={1}
                value={Number.isInteger(form.agentsPerRun) ? form.agentsPerRun : ''}
                onChange={(e) => update('agentsPerRun', e.target.value === '' ? Number.NaN : Number(e.target.value))}
              />
            </div>
            <div>
              <div className="flex items-center gap-1">
                <FieldLabel required>{t('instanceDetail.teamSwarmflow.maxAgentsTotal')}</FieldLabel>
                <HintTooltip text={t('instanceDetail.teamSwarmflow.maxAgentsTotalHint')} />
              </div>
              <input
                className="input w-full"
                type="number"
                min={SWARMFLOW_BOUNDS.max_agents_total.min}
                max={SWARMFLOW_BOUNDS.max_agents_total.max}
                step={1}
                value={Number.isInteger(form.maxAgentsTotal) ? form.maxAgentsTotal : ''}
                onChange={(e) => update('maxAgentsTotal', e.target.value === '' ? Number.NaN : Number(e.target.value))}
              />
            </div>
          </div>
        </div>
      </Modal>

      <ConfirmDialog
        open={delTarget != null}
        title={t('instanceDetail.teamSwarmflow.deleteTitle')}
        message={t('instanceDetail.teamSwarmflow.deleteMessage')}
        danger
        onClose={() => setDelTarget(null)}
        onConfirm={() => {
          if (delTarget) void remove(delTarget);
        }}
      />
    </>
  );
}
