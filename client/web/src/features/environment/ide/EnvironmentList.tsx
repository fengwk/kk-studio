import type { ReactNode } from 'react'
import type { OpenTarget } from '@/features/chat-space/pane-target'
import { LoadingSpinner } from '@/shared/ui/feedback/LoadingSpinner'
import '@/shared/ui/layout/list-row.css'
import { useI18n } from '@/shared/i18n'
import { ENVIRONMENT_STATUS_LABEL_KEY } from '@/features/environment/environment-utils'
import { IdeRecovery } from './IdeRecovery'
import { IdeOpenButton } from './IdeOpenButton'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import { ConnectionRouteLabel } from '@/platform/mux/ConnectionRouteLabel'
import './environment-list.css'

export interface EnvironmentListProps {
  spaceId: string
  environments: ChatSpaceEnvironmentDTO[]
  userId: string
  open?: OpenTarget
  actions?: (environment: ChatSpaceEnvironmentDTO) => ReactNode
}

export function SpaceAssetOwnership({ owned, sharedInSpace }: { owned: boolean; sharedInSpace: boolean }) {
  const { t } = useI18n()
  return <>
    <span>{t(owned ? 'chatSpace.owned' : 'chatSpace.shared')}</span>
    {owned && <span>{t(sharedInSpace ? 'chatSpace.shared' : 'chatSpace.notShared')}</span>}
  </>
}

export function EnvironmentList({ environments, userId, spaceId, open, actions }: EnvironmentListProps) {
  const { t } = useI18n()

  return (
    <div className="environment-list-panel">
      <ul className="environment-list" aria-label={t('ai.environment.ide.listLabel')}>
        {environments.map(environment => {
          const status = environment.status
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
              {status === 'READY' && <ConnectionRouteLabel environmentId={environment.id} className="environment-list__route" testId="environment-connection-route" />}
            </div>
            <div className="environment-list__actions">
              {open && status === 'READY' && <IdeOpenButton environmentId={environment.id} spaceId={spaceId} open={open} />}
              <IdeRecovery key={`${userId}:${spaceId}`} environmentId={environment.id} spaceId={spaceId} ready={status === 'READY'} />
              {actions?.(environment)}
            </div>
          </li>
        })}
      </ul>
    </div>
  )
}
