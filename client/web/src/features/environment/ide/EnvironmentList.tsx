import { useRef, useState, type ReactNode } from 'react'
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
import { ConnectionRouteLabel } from '@/platform/mux/ConnectionRouteLabel'
import './environment-list.css'

export interface EnvironmentListProps {
  paneLocation?: IdePaneLocation
  environments: ChatSpaceEnvironmentDTO[]
  userId: string
  open?: (target: VsCodeTarget, anchor: HTMLButtonElement) => void
  actions?: (environment: ChatSpaceEnvironmentDTO) => ReactNode
}

export function SpaceAssetOwnership({ owned, sharedInSpace }: { owned: boolean; sharedInSpace: boolean }) {
  const { t } = useI18n()
  return <>
    <span>{t(owned ? 'chatSpace.owned' : 'chatSpace.shared')}</span>
    {owned && <span>{t(sharedInSpace ? 'chatSpace.shared' : 'chatSpace.notShared')}</span>}
  </>
}

export function EnvironmentList({ environments, userId, open, actions, paneLocation }: EnvironmentListProps) {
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
                <SpaceAssetOwnership owned={owned} sharedInSpace={environment.sharedInSpace} />
              </div>
              {environment.ready && <ConnectionRouteLabel environmentId={environment.id} className="environment-list__route" testId="environment-connection-route" />}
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
