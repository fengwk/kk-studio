import { useRef, useState } from 'react'
import { AppWindow } from 'lucide-react'
import { LoadingSpinner } from '@/shared/ui/feedback/LoadingSpinner'
import '@/shared/ui/layout/list-row.css'
import { useI18n } from '@/shared/i18n'
import { ENVIRONMENT_STATUS_LABEL_KEY, environmentDisplayStatus } from '@/features/environment/environment-utils'
import { Button } from '@/shared/ui/controls/Button'
import { IdeOpenButton } from './IdeOpenButton'
import { useIdeWorkspace, type VsCodeTarget } from './ide-workspace-context'
import { IdeViewsDialog } from './IdeViewsDialog'
import './environment-list.css'

export interface EnvironmentListProps {
  open: (target: VsCodeTarget, anchor: HTMLButtonElement) => void
}

export function EnvironmentList({ open }: EnvironmentListProps) {
  const { environments } = useIdeWorkspace()
  const { t } = useI18n()
  const [inventoryOpen, setInventoryOpen] = useState(false)
  const viewsTriggerRef = useRef<HTMLButtonElement>(null)
  const firstReadyEnvironment = environments.find(
    (environment) => environmentDisplayStatus(environment) === 'READY',
  )

  return (
    <div className="environment-list-panel">
      {firstReadyEnvironment && (
        <div className="environment-list__header">
          <span className="environment-list__title">{t('ai.environment.ide.listLabel')}</span>
          <Button
            ref={viewsTriggerRef}
            className="environment-list__views-trigger"
            variant="secondary"
            size="compact"
            onClick={() => setInventoryOpen(true)}
          >
            <AppWindow size={14} aria-hidden="true" />
            <span>{t('ai.environment.ide.inventory.trigger')}</span>
          </Button>
        </div>
      )}
      <nav className="environment-list" aria-label={t('ai.environment.ide.listLabel')}>
        {environments.map((environment) => {
          const status = environmentDisplayStatus(environment)
          const connection = t(ENVIRONMENT_STATUS_LABEL_KEY[status])
          return (
            <div className="environment-list__item ui-list-row" key={environment.id}>
              {status === 'CONNECTING' ? <LoadingSpinner size={8} decorative className="ui-list-row-running" role="img" aria-label={connection} title={connection} /> : <span className={`environment-list__status is-${status.toLowerCase()}`} role="img" aria-label={connection} title={connection} />}
              <span className="ui-list-row-label" title={environment.name}>{environment.name}</span>
              <IdeOpenButton environment={environment} open={open} />
            </div>
          )
        })}
      </nav>
      {inventoryOpen && (
        <IdeViewsDialog
          initialEnvironmentId={firstReadyEnvironment?.id}
          onResumeView={(environmentId, viewId, anchor) => {
            setInventoryOpen(false)
            open({ kind: 'vscode', environmentId, viewId }, viewsTriggerRef.current ?? anchor)
          }}
          onClose={() => setInventoryOpen(false)}
        />
      )}
    </div>
  )
}
