import { createContext, useContext } from 'react'
import type { PaneTarget } from '@/features/chat-space/pane-target'
import type { EnvironmentCapabilityDTO, EnvironmentStatus } from '@/shared/api/generated/contracts'
import type { ApplicationEventConnectionState } from '@/platform/app-events/connection'
import type { IdeBrowserSessionState, IdeBrowserSessionStatus } from './ide-browser-session'
import type { IdeSessionLoadResult, IdeSessionStorage } from './ide-session-state'
import type { useIdeClaimReconciliation } from './useIdeClaimReconciliation'

export type VsCodeTarget = Extract<PaneTarget, { kind: 'vscode' }>

export interface IdeEnvironment {
  id: string
  ownerId: string
  name: string
  status: EnvironmentStatus
  statusExpiresAt?: number | null
  capabilities: EnvironmentCapabilityDTO[]
}

type IdeWorkspace = {
  environments: IdeEnvironment[]
  sessionStatus: IdeBrowserSessionStatus
  connectionState: ApplicationEventConnectionState
  storageUnavailable: boolean
  recoveryError: boolean
  resolveTarget: (environmentId: string, directory?: string) => VsCodeTarget | null
  ensureTarget: (target: VsCodeTarget) => void
  viewsRef?: ReturnType<typeof useIdeClaimReconciliation>['viewsRef']
} & Pick<ReturnType<typeof useIdeClaimReconciliation>, 'views' | 'ensureView' | 'releaseFrame' | 'closeEnvironment' | 'changeDirectory' | 'handleIframeLoaded' | 'handleIframeError' | 'handleWorkbenchReady' | 'reprobeSession' | 'retryClaim' | 'dismissCloseError'>

export const IdeBrowserContext = createContext<{
  session: IdeBrowserSessionState
  initial: IdeSessionLoadResult
  storage?: IdeSessionStorage
  observeLifecycle: (observer: { suspend: () => void; restore: () => void }) => () => void
} | null>(null)

export const IdeWorkspaceContext = createContext<IdeWorkspace | null>(null)

export function useOptionalIdeWorkspace(): IdeWorkspace | null {
  return useContext(IdeWorkspaceContext)
}

export function useIdeWorkspace(): IdeWorkspace {
  const context = useOptionalIdeWorkspace()
  if (context == null) throw new Error('IdeWorkspaceProvider is required')
  return context
}
