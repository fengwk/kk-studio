import { useRef, useState, type ReactNode } from 'react'
import type { ActiveFileTransfer } from '@/shared/app-events/active-file-transfers'
import { AppWindow } from 'lucide-react'
import { LoadingSpinner } from '@/shared/ui/feedback/LoadingSpinner'
import '@/shared/ui/layout/list-row.css'
import { useI18n } from '@/shared/i18n'
import { ENVIRONMENT_STATUS_LABEL_KEY, environmentDisplayStatus } from '@/features/environment/environment-utils'
import { Button } from '@/shared/ui/controls/Button'
import { IdeOpenButton } from './IdeOpenButton'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import type { VsCodeTarget } from './ide-workspace-context'
import type { IdePaneLocation } from '@/features/chat-space/pane-target'
import { IdeViewsDialog } from './IdeViewsDialog'
import './environment-list.css'

export interface EnvironmentListProps {
  paneLocation?: IdePaneLocation
  transfers?: readonly ActiveFileTransfer[]
  environments: ChatSpaceEnvironmentDTO[]
  userId: string
  open?: (target: VsCodeTarget, anchor: HTMLButtonElement) => void
  actions?: (environment: ChatSpaceEnvironmentDTO) => ReactNode
}

export function EnvironmentList({ environments, userId, open, actions, paneLocation, transfers = [] }: EnvironmentListProps) {
  const { t } = useI18n()
  const [inventoryOpen, setInventoryOpen] = useState(false)
  const viewsTriggerRef = useRef<HTMLButtonElement>(null)
  const firstReadyEnvironment = environments.find(
    (environment) => environmentDisplayStatus(environment) === 'READY',
  )

  return (
    <div className="environment-list-panel">
      <ul className="environment-list" aria-label={t('ai.environment.ide.listLabel')}>
        {environments.map(environment => {
          const status = environmentDisplayStatus(environment)
          const connection = t(ENVIRONMENT_STATUS_LABEL_KEY[status])
          const owned = environment.ownerId === userId
          return <li className="environment-list__item" key={environment.id}>
            <div className="environment-list__summary">
              <div className="ui-list-row">
                {status === 'CONNECTING' ? <LoadingSpinner size={8} decorative className="ui-list-row-running" role="img" aria-label={connection} title={connection} />
                  : <span className={`environment-list__status is-${status.toLowerCase()}`} aria-hidden="true" />}
                <span className="ui-list-row-label" title={environment.name}>{environment.name}</span>
              </div>
              <div className="environment-list__meta">
                <span>{connection}</span>
                <span>{t(owned ? 'chatSpace.owned' : 'chatSpace.shared')}</span>
                {owned && <span>{t(environment.sharedInSpace ? 'chatSpace.shared' : 'chatSpace.notShared')}</span>}
              </div>
              {environment.ready && !transfers.some(item => item.environmentId === environment.id) && <span className="environment-list__route">{t('ai.environment.filesIdle')}</span>}
              {[...new Set(transfers.filter(item => item.environmentId === environment.id).map(item => item.route))].map(route =>
                <span className="environment-list__route" key={route}>{t(route === 'p2p' ? 'ai.environment.filesP2p' : 'ai.environment.filesRelay')}</span>)}
              {open && environment.ready && <span className="environment-list__route">{t('ai.environment.ide.studioRelay')}</span>}
            </div>
            <div className="environment-list__actions">
              {open && <IdeOpenButton environment={environment} open={open} />}
              {actions?.(environment)}
            </div>
          </li>
        })}
      </ul>
      {open && firstReadyEnvironment && <Button ref={viewsTriggerRef} className="environment-list__views-trigger"
        variant="secondary" size="compact" onClick={() => setInventoryOpen(true)}>
        <AppWindow size={14} aria-hidden="true" />{t('ai.environment.ide.inventory.trigger')}
      </Button>}
      {open && inventoryOpen && (
        <IdeViewsDialog
          paneLocation={paneLocation}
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
