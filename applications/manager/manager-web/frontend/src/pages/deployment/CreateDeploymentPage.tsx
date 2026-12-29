import { useTranslation } from 'react-i18next';
import { useRouter } from '../../router';
import { DeploymentTaskForm } from './DeploymentTaskForm';

/** 发起任务后进入详情页跟进执行进度。 */
export function CreateDeploymentPage() {
  const { t, i18n } = useTranslation();
  const { navigate } = useRouter();
  const zh = i18n.language.startsWith('zh');
  const tr = (cn: string, en: string) => zh ? cn : en;
  const leave = () => void navigate('/deployments');

  const flow = [
    [tr('提交任务', 'Submit task'), tr('确认目标命名空间和任务参数', 'Confirm the namespace and task parameters')],
    [tr('后台执行', 'Run in background'), tr('在任务详情查看执行进度和日志', 'Track progress and logs in the task details')],
    [tr('查看结果', 'Review result'), tr('查看任务状态和执行结果', 'Review the task status and outcome')],
  ];

  return <DeploymentTaskForm
    onCreated={(deploymentId) => void navigate(`/deployments/${deploymentId}`)}
    onLeave={leave}
    renderLayout={({ notice, form, saving, toolVersion }) => (
      <div className="wizard-workspace">
        <div className="page-header page-hero wizard-header">
          <div>
            <button type="button" className="btn ghost sm" disabled={saving} onClick={leave}>← {t('deployments.title')}</button>
            <h1 className="page-title mt-3">{tr('新建部署任务', 'New deployment task')}</h1>
            <p className="page-subtitle">{tr('在目标命名空间部署或卸载服务，提交后可在任务详情中查看进度。', 'Deploy or remove services in a namespace, then track progress in the task details.')}</p>
          </div>
          <span className="tag">{tr('第 1 步 · 提交任务', 'Step 1 · Submit task')}</span>
        </div>

        {notice}

        <div className="wizard-layout">
          <aside className="card wizard-steps">
            <h2 className="text-sm font-semibold">{tr('任务流程', 'Task flow')}</h2>
            <ol className="mt-3 flex flex-col gap-1" aria-label={tr('任务流程', 'Task flow')}>
              {flow.map(([title, description], index) => <li key={title} className={'wizard-step ' + (index === 0 ? 'current' : '')} aria-current={index === 0 ? 'step' : undefined}><span className="wizard-step__num">{index + 1}</span><span><strong>{title}</strong><small>{description}</small></span></li>)}
            </ol>
            {toolVersion && <p className="mt-4 text-xs text-muted">{tr('部署工具版本', 'Deploy tool version')} · <span className="mono">{toolVersion}</span></p>}
          </aside>
          <main className="wizard-main">
            {form}
          </main>
        </div>
      </div>
    )}
  />;
}
