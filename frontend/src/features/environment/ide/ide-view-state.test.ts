import { describe, expect, it } from 'vitest'
import {
  buildUsageViews,
  computeIdeWorkbenchStage,
  directoryBasename,
  formatVsCodePaneTitle,
  initialViews,
  recoveryFromViews,
  type IdeViewState,
} from '@/features/environment/ide/ide-view-state'
import type { IdeRecovery } from '@/features/environment/ide/ide-session-state'

const ENV = 'a1000000-0000-4000-8000-000000000001'
const VIEW_A = 'c1000000-0000-4000-8000-000000000001'
const VIEW_B = 'c2000000-0000-4000-8000-000000000002'
const DAEMON_A = 'd1000000-0000-4000-8000-000000000001'
const DAEMON_B = 'd2000000-0000-4000-8000-000000000002'
const CLAIM_A = 'e1000000-0000-4000-8000-000000000001'
const CLAIM_B = 'e2000000-0000-4000-8000-000000000002'
const CHAT_SPACE = 'aa000000-0000-4000-8000-000000000001'

function recovery(viewId: string, daemonInstanceId: string): IdeRecovery {
  return { environmentId: ENV, viewId, chatSpaceId: CHAT_SPACE, daemonInstanceId, bindingEpoch: '2' }
}

function view(viewId: string, claimId: string, daemonInstanceId: string): IdeViewState {
  return {
    environmentId: ENV,
    viewId,
    chatSpaceId: CHAT_SPACE,
    mode: 'resume',
    status: 'ready',
    claimId,
    attempt: 0,
    daemonInstanceId,
    bindingEpoch: '2',
    iframeLoaded: true,
    workbenchReady: true,
    pendingShell: false,
    entryUrl: `/ide/${ENV}/${viewId}`,
  }
}

describe('multi-view state', () => {
  it('restores and persists distinct identities for views grouped in one Environment', () => {
    const restored = initialViews({
      [VIEW_A]: recovery(VIEW_A, DAEMON_A),
      [VIEW_B]: recovery(VIEW_B, DAEMON_B),
    })

    expect(Object.keys(restored)).toEqual([VIEW_A, VIEW_B])
    expect(restored[VIEW_A]?.environmentId).toBe(ENV)
    expect(restored[VIEW_B]?.environmentId).toBe(ENV)
    expect(recoveryFromViews(restored)).toEqual({
      [VIEW_A]: recovery(VIEW_A, DAEMON_A),
      [VIEW_B]: recovery(VIEW_B, DAEMON_B),
    })
  })

  it('keeps hidden ready views in usage proof and applies a claim override only to its view', () => {
    const views = {
      [VIEW_A]: view(VIEW_A, CLAIM_A, DAEMON_A),
      [VIEW_B]: view(VIEW_B, CLAIM_B, DAEMON_B),
    }
    expect(buildUsageViews(views)).toEqual([
      { environmentId: ENV, viewId: VIEW_A, claimId: CLAIM_A, bindingEpoch: '2' },
      { environmentId: ENV, viewId: VIEW_B, claimId: CLAIM_B, bindingEpoch: '2' },
    ])
    expect(buildUsageViews(views, {
      environmentId: ENV,
      viewId: VIEW_B,
      claimId: 'e3000000-0000-4000-8000-000000000003',
      bindingEpoch: '3',
    })).toEqual([
      { environmentId: ENV, viewId: VIEW_A, claimId: CLAIM_A, bindingEpoch: '2' },
      {
        environmentId: ENV,
        viewId: VIEW_B,
        claimId: 'e3000000-0000-4000-8000-000000000003',
        bindingEpoch: '3',
      },
    ])
  })

  it('emits pending action items only for the active connection and omits bindingEpoch on pending', () => {
    const NODE_A = 'f1000000-0000-4000-8000-000000000001'
    const CONN_A = 'f2000000-0000-4000-8000-000000000002'
    const CONN_B = 'f2000000-0000-4000-8000-000000000003'
    const views: Record<string, IdeViewState> = {
      [VIEW_A]: {
        ...view(VIEW_A, CLAIM_A, DAEMON_A),
        status: 'error',
        pending: {
          action: 'create',
          viewId: VIEW_A,
          claimId: CLAIM_A,
          eventNodeId: NODE_A,
          connectionId: CONN_A,
          directory: '/srv/app',
        },
      },
      [VIEW_B]: {
        ...view(VIEW_B, CLAIM_B, DAEMON_B),
        status: 'binding',
        pending: {
          action: 'resume',
          viewId: VIEW_B,
          claimId: CLAIM_B,
          eventNodeId: NODE_A,
          connectionId: CONN_B,
          expectedDaemonInstanceId: DAEMON_B,
          expectedBindingEpoch: '2',
        },
      },
    }
    expect(buildUsageViews(views, undefined, { eventNodeId: NODE_A, connectionId: CONN_B })).toEqual([
      {
        environmentId: ENV,
        viewId: VIEW_B,
        claimId: CLAIM_B,
        action: 'resume',
        expectedDaemonInstanceId: DAEMON_B,
        expectedBindingEpoch: '2',
      },
    ])
    expect(buildUsageViews(views, undefined, { eventNodeId: NODE_A, connectionId: CONN_A })).toEqual([
      {
        environmentId: ENV,
        viewId: VIEW_A,
        claimId: CLAIM_A,
        action: 'create',
        directory: '/srv/app',
      },
    ])
  })

  // 意图：覆盖 Win/POSIX 路径末段提取和窗格标题拼接，确保空/空白目录不产出后缀，Windows 驱动器与根路径安全。
  it('formats VS Code pane titles safely for POSIX and Windows paths and omits missing directories', () => {
    expect(directoryBasename(undefined)).toBeUndefined()
    expect(directoryBasename(null)).toBeUndefined()
    expect(directoryBasename('')).toBeUndefined()
    expect(directoryBasename('   ')).toBeUndefined()
    expect(directoryBasename('/home/dev/kk-studio')).toBe('kk-studio')
    expect(directoryBasename('/home/dev/kk-studio///')).toBe('kk-studio')
    expect(directoryBasename('/')).toBe('/')
    expect(directoryBasename('C:\\Users\\dev\\my repo\\')).toBe('my repo')
    expect(directoryBasename('D:/work/app/')).toBe('app')
    expect(directoryBasename('C:\\')).toBe('C:\\')
    expect(directoryBasename('C:/')).toBe('C:/')
    expect(directoryBasename('\\\\server\\share\\folder\\')).toBe('folder')
    expect(directoryBasename('\\\\server\\share\\')).toBe('share')

    expect(formatVsCodePaneTitle('prod-box', undefined)).toBe('VS Code · prod-box')
    expect(formatVsCodePaneTitle('prod-box', '   ')).toBe('VS Code · prod-box')
    expect(formatVsCodePaneTitle('prod-box', '/srv/projects/kk-studio/')).toBe('VS Code · prod-box · kk-studio')
    expect(formatVsCodePaneTitle('win-box', 'C:\\workspace\\demo-app\\')).toBe('VS Code · win-box · demo-app')
    expect(formatVsCodePaneTitle(undefined, '/srv/app')).toBe('VS Code · app')
    expect(formatVsCodePaneTitle(undefined, undefined)).toBe('VS Code')
  })

  it('tracks T0-T4 workbench stages separately and omits runtime cookie/timing fields from recovery', () => {
    const base = view(VIEW_A, CLAIM_A, DAEMON_A)
    expect(computeIdeWorkbenchStage({ ...base, entryUrl: undefined, iframeLoaded: false, workbenchReady: false })).toBe('opening')
    expect(computeIdeWorkbenchStage({ ...base, iframeLoaded: false, workbenchReady: false })).toBe('document-loading')
    expect(computeIdeWorkbenchStage({ ...base, iframeLoaded: true, workbenchReady: false })).toBe('workbench-loading')
    expect(computeIdeWorkbenchStage({ ...base, iframeLoaded: true, workbenchReady: true })).toBe('ready')
    expect(computeIdeWorkbenchStage({ ...base, iframeLoaded: true, workbenchReady: false, workbenchError: 'workbench-timeout' })).toBe('failed')
    expect(computeIdeWorkbenchStage({ ...base, iframeLoaded: true, workbenchReady: false, cookieStatus: 'expired' })).toBe('failed')

    const persisted = recoveryFromViews({
      [VIEW_A]: {
        ...base,
        cookieStatus: 'active',
        sessionExpiresAt: 1767229999000,
        timing: {
          action: 'resume',
          claimId: CLAIM_A,
          bindingEpoch: '2',
          t0: 10,
          t1: 20,
          t2: 30,
          t3: 40,
          t4: 50,
          totalMs: 40,
        },
      },
    })
    expect(persisted).toEqual({
      [VIEW_A]: recovery(VIEW_A, DAEMON_A),
    })
  })
})
