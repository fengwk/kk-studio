import { createContext, useContext } from 'react'
import type { PaneTarget } from '@/features/chat-space/pane-target'
import type { ChatSpaceEnvironmentDTO } from '@/shared/api/generated/contracts'
import type { ApplicationEventConnectionState } from '@/platform/app-events/connection'
import type { IdeBrowserSessionState, IdeBrowserSessionStatus } from './ide-browser-session'
import type { IdeSessionLoadResult, IdeSessionStorage } from './ide-session-state'
import type { useIdeClaimReconciliation } from './useIdeClaimReconciliation'

export type VsCodeTarget = Extract<PaneTarget, { kind: 'vscode' }>

type IdeWorkspace = {
  environments: ChatSpaceEnvironmentDTO[]
  sessionStatus: IdeBrowserSessionStatus
  connectionState: ApplicationEventConnectionState
  storageUnavailable: boolean
  recoveryError: boolean
  resolveTarget: (environmentId: string, directory?: string) => VsCodeTarget | null
  ensureTarget: (target: VsCodeTarget) => void
  canOpenAttachment: (environmentId: string) => boolean
  openAttachment: (environmentId: string, sessionId: string, resourceId: string) => Promise<void>
  viewsRef?: ReturnType<typeof useIdeClaimReconciliation>['viewsRef']
} & Pick<ReturnType<typeof useIdeClaimReconciliation>, 'views' | 'ensureView' | 'releaseFrame' | 'closeEnvironment' | 'changeDirectory' | 'handleIframeLoaded' | 'handleIframeError' | 'handleWorkbenchReady' | 'reprobeSession' | 'retryClaim' | 'dismissCloseError' | 'setPendingShell' | 'maybeRunPendingShell'>

export const IdeBrowserContext = createContext<{
  session: IdeBrowserSessionState
  initial: IdeSessionLoadResult
  storage?: IdeSessionStorage
  observeLifecycle: (observer: { suspend: () => void; restore: () => void }) => () => void
} | null>(null)

export const IdeWorkspaceContext = createContext<IdeWorkspace | null>(null)

export function useIdeWorkspace(): IdeWorkspace {
  const context = useContext(IdeWorkspaceContext)
  if (context == null) throw new Error('IdeWorkspaceProvider is required')
  return context
}
