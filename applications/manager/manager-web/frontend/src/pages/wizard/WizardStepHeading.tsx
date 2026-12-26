import type { ReactNode } from 'react';
import './WizardStepHeading.css';

export function WizardStepHeading({ title, description, actions }: { title: string; description?: string; actions?: ReactNode }) {
  return <header className="wizard-step-heading">
    <div>
      <h2>{title}</h2>
      {description && <p>{description}</p>}
    </div>
    {actions && <div className="wizard-step-heading__actions">{actions}</div>}
  </header>;
}
