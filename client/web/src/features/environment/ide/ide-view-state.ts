import type {
  ApplicationEventConnectionIdentity,
  ApplicationEventIdeUseView,
} from '@/platform/app-events/protocol'
import type { EnvironmentIdeOpenAction } from '@/features/environment/ide/environment-ide-service'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { CANONICAL_POSITIVE_DECIMAL } from '@/features/environment/ide/ide-decimal'
import type {
  IdePendingClaim,
  IdeRecovery,
} from '@/features/environment/ide/ide-session-state'

export type IdeViewStatus =
  | 'reconciling'
  | 'waiting-ready'
  | 'waiting-release'
  | 'binding'
  | 'ready'
  | 'detached'
  | 'gone'
  | 'error'

type IdeCookieSessionStatus =
  | 'idle'
  | 'active'
  | 'expired'
  | 'unavailable'
  | 'probe-error'

type IdeWorkbenchError = 'workbench-timeout' | 'iframe-error'

/** 清空一个视图的入口与工作台运行态；绑定身份由调用方保留或重写。 */
export const IDE_ENTRY_STATE_CLEARED = {
  entryUrl: undefined,
  entryExpiresAt: undefined,
  iframeLoaded: false,
  workbenchReady: false,
  workbenchError: undefined,
  cookieStatus: 'idle',
  sessionExpiresAt: undefined,
} satisfies Partial<IdeViewState>

export type IdeWorkbenchStage =
  | 'opening'
  | 'waiting-release'
  | 'document-loading'
  | 'workbench-loading'
  | 'ready'
  | 'failed'

export interface IdeViewTiming {
  action: EnvironmentIdeOpenAction
  claimId: string
  bindingEpoch?: string
  t0: number
  t1?: number
  t2?: number
  t3?: number
  t4?: number
  t1MinusT0Ms?: number
  t2MinusT1Ms?: number
  t3MinusT2Ms?: number
  t4MinusT3Ms?: number
  totalMs?: number
}

export interface IdeViewState {
  environmentId: string
  viewId: string
  chatSpaceId: string
  mode: EnvironmentIdeOpenAction
  status: IdeViewStatus
  claimId: string
  attempt: number
  /** waiting-ready 的阻塞来源：Daemon 未就绪时只能等新事件/显式重试，环境离线转就绪可再对账。 */
  waitingReason?: 'daemon' | 'environment'
  pending?: IdePendingClaim
  daemonInstanceId?: string
  daemonPublicKey?: string | null
  p2p?: { stunUrls: string[] } | null
  bindingEpoch?: string
  eventNodeId?: string
  connectionId?: string
  directory?: string
  workspacePath?: string
  entryUrl?: string
  entryExpiresAt?: number | null
  iframeLoaded: boolean
  workbenchReady: boolean
  workbenchError?: IdeWorkbenchError
  cookieStatus?: IdeCookieSessionStatus
  sessionExpiresAt?: number | null
  timing?: IdeViewTiming
  closeInFlight?: boolean
  closeError?: string
  errorMessage?: string
}

export function computeIdeWorkbenchStage(view: IdeViewState | undefined): IdeWorkbenchStage {
  if (view?.status === 'waiting-release') {
    return 'waiting-release'
  }
  if (view == null || view.entryUrl == null) {
    return view?.status === 'error' || view?.status === 'gone' || view?.status === 'detached'
      ? 'failed'
      : 'opening'
  }
  if (view.workbenchReady) {
    return 'ready'
  }
  if (
    view.workbenchError != null
    || view.cookieStatus === 'expired'
    || view.cookieStatus === 'unavailable'
    || view.cookieStatus === 'probe-error'
  ) {
    return 'failed'
  }
  if (view.iframeLoaded) {
    return 'workbench-loading'
  }
  return 'document-loading'
}

/** 从 session 恢复的运行身份进入统一对账；不预置任何“已绑定”结论。 */
export function initialViews(
  recoveryByView: Record<string, IdeRecovery>,
): Record<string, IdeViewState> {
  const views: Record<string, IdeViewState> = {}
  for (const [viewId, recovery] of Object.entries(recoveryByView)) {
    const environmentId = recovery.environmentId
    views[viewId] = {
      environmentId,
      viewId: recovery.viewId,
      chatSpaceId: recovery.chatSpaceId,
      mode: recovery.pending?.action ?? 'resume',
      status: 'reconciling',
      claimId: recovery.pending?.claimId ?? '',
      attempt: 0,
      ...(recovery.pending == null ? {} : { pending: recovery.pending }),
      ...(recovery.daemonInstanceId == null ? {} : { daemonInstanceId: recovery.daemonInstanceId }),
      ...(recovery.bindingEpoch == null ? {} : { bindingEpoch: recovery.bindingEpoch }),
      ...(recovery.directory == null ? {} : { directory: recovery.directory }),
      iframeLoaded: false,
      workbenchReady: false,
      cookieStatus: 'idle',
    }
  }
  return views
}

/** 只把可恢复身份写回 session；entryUrl、cookie 与终端状态永不持久化。 */
export function recoveryFromViews(
  views: Record<string, IdeViewState>,
): Record<string, IdeRecovery> {
  const recovery: Record<string, IdeRecovery> = {}
  for (const view of Object.values(views)) {
    if (view == null || !isCanonicalUuid(view.viewId)) {
      continue
    }
    const hasDaemon = view.daemonInstanceId != null && isCanonicalUuid(view.daemonInstanceId)
    const pending = view.pending
    if (!hasDaemon && pending == null) {
      continue
    }
    recovery[view.viewId] = {
      environmentId: view.environmentId,
      viewId: view.viewId,
      chatSpaceId: view.chatSpaceId,
      ...(hasDaemon ? { daemonInstanceId: view.daemonInstanceId } : {}),
      ...(hasDaemon && view.bindingEpoch != null ? { bindingEpoch: view.bindingEpoch } : {}),
      ...(view.directory == null ? {} : { directory: view.directory }),
      ...(pending == null ? {} : { pending }),
    }
  }
  return recovery
}

function usageViewFromPending(
  environmentId: string,
  pending: IdePendingClaim,
): ApplicationEventIdeUseView {
  switch (pending.action) {
    case 'create':
      return {
        environmentId,
        viewId: pending.viewId,
        claimId: pending.claimId,
        action: 'create',
        ...(pending.directory == null ? {} : { directory: pending.directory }),
      }
    case 'resume':
      return {
        environmentId,
        viewId: pending.viewId,
        claimId: pending.claimId,
        action: 'resume',
        expectedDaemonInstanceId: pending.expectedDaemonInstanceId,
        expectedBindingEpoch: pending.expectedBindingEpoch,
      }
    case 'recover': {
      const recover = {
        environmentId,
        viewId: pending.viewId,
        claimId: pending.claimId,
        action: 'recover' as const,
        originalClaimId: pending.originalClaimId,
        originalEventNodeId: pending.originalEventNodeId,
        originalConnectionId: pending.originalConnectionId,
      }
      const { expectedDaemonInstanceId, expectedBindingEpoch } = pending
      return expectedDaemonInstanceId == null ? recover : {
        ...recover,
        expectedDaemonInstanceId,
        ...(expectedBindingEpoch == null ? {} : { expectedBindingEpoch }),
      }
    }
  }
}

/** 使用证明只声明当前 tab 仍持有的 view 意图；已绑定项带 bindingEpoch，待确认项带 action。 */
export function buildUsageViews(
  views: Record<string, IdeViewState>,
  override?: {
    environmentId: string
    viewId: string
    claimId: string
    bindingEpoch?: string
  },
  currentIdentity?: Pick<ApplicationEventConnectionIdentity, 'eventNodeId' | 'connectionId'> | null,
): ApplicationEventIdeUseView[] {
  const result: ApplicationEventIdeUseView[] = []
  for (const [viewId, view] of Object.entries(views)) {
    const environmentId = view.environmentId
    if (!isCanonicalUuid(environmentId) || !isCanonicalUuid(view.viewId)) {
      continue
    }
    const isOverride = override?.environmentId === environmentId && override.viewId === viewId
    if (!isOverride && (view.status === 'gone' || view.status === 'detached')) {
      continue
    }
    if (!isOverride && view.status === 'error' && view.pending == null) {
      continue
    }
    const overrideBindingEpoch = isOverride ? override.bindingEpoch : undefined
    if (isOverride && overrideBindingEpoch != null) {
      if (isCanonicalUuid(override.claimId) && CANONICAL_POSITIVE_DECIMAL.test(overrideBindingEpoch)) {
        result.push({
          environmentId,
          viewId: view.viewId,
          claimId: override.claimId,
          bindingEpoch: overrideBindingEpoch,
        })
      }
      continue
    }
    if (
      !isOverride
      && view.status === 'ready'
      && view.pending == null
      && view.bindingEpoch != null
      && CANONICAL_POSITIVE_DECIMAL.test(view.bindingEpoch)
      && isCanonicalUuid(view.claimId)
    ) {
      result.push({
        environmentId,
        viewId: view.viewId,
        claimId: view.claimId,
        bindingEpoch: view.bindingEpoch,
      })
      continue
    }
    if (view.pending != null) {
      if (
        currentIdentity != null
        && (view.pending.eventNodeId !== currentIdentity.eventNodeId
          || view.pending.connectionId !== currentIdentity.connectionId)
      ) {
        continue
      }
      result.push(usageViewFromPending(environmentId, view.pending))
    }
  }
  return result
}

/** 会话互斥身份与当前连接绑定一致时，iframe 可以继续使用，不重新 bootstrap。 */
export function isBoundToConnection(
  view: IdeViewState | undefined,
  eventNodeId: string,
  connectionId: string,
): boolean {
  return view != null
    && view.status === 'ready'
    && view.entryUrl != null
    && view.eventNodeId === eventNodeId
    && view.connectionId === connectionId
}

/** 视图仍是同一个绑定（同 view、同实例、同 bindingEpoch）时，迟到的命令回执才有意义。 */
export function isSameBinding(
  current: IdeViewState | undefined,
  expected: Pick<IdeViewState, 'viewId' | 'daemonInstanceId' | 'bindingEpoch'>,
): boolean {
  return current != null
    && current.viewId === expected.viewId
    && current.daemonInstanceId === expected.daemonInstanceId
    && current.bindingEpoch === expected.bindingEpoch
}

/**
 * 只保留仍然存在的 environment 的视图。
 *
 * <p>返回 `null` 表示没有需要丢弃的视图，调用方据此跳过无意义的写入。
 */
export function retainAvailableViews(
  views: Record<string, IdeViewState>,
  available: Set<string>,
): Record<string, IdeViewState> | null {
  const next: Record<string, IdeViewState> = {}
  for (const [viewId, view] of Object.entries(views)) {
    if (available.has(view.environmentId)) {
      next[viewId] = view
    }
  }
  if (Object.keys(next).length === Object.keys(views).length) {
    return null
  }
  return next
}

/** 安全提取 Windows 或 POSIX 目录路径的末段名称；空或空白返回 undefined。 */
export function directoryBasename(directory: string | null | undefined): string | undefined {
  if (typeof directory !== 'string') {
    return undefined
  }
  const trimmed = directory.trim()
  if (!trimmed) {
    return undefined
  }
  const withoutTrailing = trimmed.replace(/[\\/]+$/, '')
  if (!withoutTrailing) {
    return trimmed[0] === '\\' ? '\\' : '/'
  }
  if (/^[A-Za-z]:$/.test(withoutTrailing)) {
    if (trimmed.includes('\\')) {
      return `${withoutTrailing}\\`
    }
    if (trimmed.includes('/')) {
      return `${withoutTrailing}/`
    }
    return withoutTrailing
  }
  const separatorIndex = Math.max(withoutTrailing.lastIndexOf('/'), withoutTrailing.lastIndexOf('\\'))
  const base = separatorIndex >= 0 ? withoutTrailing.slice(separatorIndex + 1) : withoutTrailing
  return base || undefined
}

export function formatVsCodePaneTitle(
  environmentName: string | null | undefined,
  directory: string | null | undefined,
): string {
  const env = typeof environmentName === 'string' ? environmentName.trim() : ''
  const dir = directoryBasename(directory)
  return ['VS Code', env, dir].filter(Boolean).join(' · ')
}
