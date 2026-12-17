import { beforeEach, describe, expect, it, vi } from 'vitest'
import { request } from '@/shared/api/client'
import { IdeProtocolError } from './ide-contract'
import type { IdeViewState } from './ide-view-state'
import {
  classifyInventoryView,
  listEnvironmentIdeViews,
  parseEnvironmentIdeInventoryViews,
} from './ide-views-inventory'

vi.mock('@/shared/api/client', () => ({ request: vi.fn() }))

const CHAT_SPACE = 'aa000000-0000-4000-8000-000000000001'
const requestMock = vi.mocked(request)

function makeLocalView(overrides: Partial<IdeViewState> = {}): IdeViewState {
  return {
    environmentId: 'env-1',
    viewId: 'view-1',
    chatSpaceId: CHAT_SPACE,
    mode: 'resume',
    status: 'ready',
    claimId: 'claim-1',
    attempt: 1,
    daemonInstanceId: 'daemon-1',
    bindingEpoch: '3',
    iframeLoaded: true,
    workbenchReady: true,
    cookieStatus: 'idle',
    pendingShell: false,
    ...overrides,
  }
}

describe('ide-views-inventory', () => {
  beforeEach(() => {
    requestMock.mockReset()
  })

  // 意图：验证通过生成路由读取指定环境视图清单，并归一化返回结构。
  it('fetches and parses server inventory views from the generated route', async () => {
    const controller = new AbortController()
    requestMock.mockResolvedValueOnce([
      { viewId: 'view-1', directoryName: 'repo-a', state: 'OPEN', releaseDeferred: false },
      { viewId: 'view-2', directoryName: '   ', state: 'CLOSING', releaseDeferred: true },
      { viewId: 'view-3', directoryName: null, state: 'OPEN', releaseDeferred: true },
    ])

    const result = await listEnvironmentIdeViews('env/1', controller.signal)

    expect(requestMock).toHaveBeenCalledWith(
      'GET /api/ide/environments/{environmentId}/views',
      { path: { environmentId: 'env/1' } },
      { signal: controller.signal },
    )
    expect(result).toEqual([
      { viewId: 'view-1', directoryName: 'repo-a', state: 'OPEN', releaseDeferred: false },
      { viewId: 'view-2', directoryName: null, state: 'CLOSING', releaseDeferred: true },
      { viewId: 'view-3', directoryName: null, state: 'OPEN', releaseDeferred: true },
    ])
  })

  // 意图：验证服务端响应字段越界或形状异常时立即抛出 IdeProtocolError，避免 UI 误判或静默降级。
  it('rejects malformed inventory payloads with IdeProtocolError', () => {
    expect(() => parseEnvironmentIdeInventoryViews(null)).toThrow(IdeProtocolError)
    expect(() => parseEnvironmentIdeInventoryViews([{ viewId: '', state: 'OPEN', releaseDeferred: false }])).toThrow(
      IdeProtocolError,
    )
    expect(() =>
      parseEnvironmentIdeInventoryViews([
        { viewId: 'view-1', directoryName: 123, state: 'OPEN', releaseDeferred: false },
      ]),
    ).toThrow(IdeProtocolError)
    expect(() =>
      parseEnvironmentIdeInventoryViews([
        { viewId: 'view-1', directoryName: null, state: 'UNKNOWN', releaseDeferred: false },
      ]),
    ).toThrow(IdeProtocolError)
    expect(() =>
      parseEnvironmentIdeInventoryViews([
        { viewId: 'view-1', directoryName: null, state: 'OPEN', releaseDeferred: 'yes' },
      ]),
    ).toThrow(IdeProtocolError)
  })

  // 意图：验证当前标签页仅按既有绑定状态开放重试/恢复/正常关闭；无本地证明或已分离视图不越权操作。
  it('classifies current-tab capabilities vs other-tab read-only isolation', () => {
    const serverOpen = {
      viewId: 'view-1',
      directoryName: 'app',
      state: 'OPEN' as const,
      releaseDeferred: false,
    }
    const serverClosing = {
      viewId: 'view-1',
      directoryName: 'app',
      state: 'CLOSING' as const,
      releaseDeferred: true,
    }

    // Missing from local views -> other tab
    expect(classifyInventoryView(serverOpen, 'env-1', {})).toMatchObject({
      ownership: 'other-tab',
      canRetry: false,
      canResume: false,
      canNormalClose: false,
    })

    // Detached or gone or different environment -> other tab (no client proof bypass)
    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ status: 'detached' }),
      }),
    ).toMatchObject({ ownership: 'other-tab', canRetry: false, canResume: false, canNormalClose: false })

    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ status: 'gone' }),
      }),
    ).toMatchObject({ ownership: 'other-tab', canRetry: false, canResume: false, canNormalClose: false })

    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ environmentId: 'env-2' }),
      }),
    ).toMatchObject({ ownership: 'other-tab', canRetry: false, canResume: false, canNormalClose: false })

    // Current tab ready -> resume + normal close, no retry
    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ status: 'ready' }),
      }),
    ).toMatchObject({
      ownership: 'current-tab',
      canRetry: false,
      canResume: true,
      canNormalClose: true,
      isClosing: false,
    })

    // Current tab error -> retry + resume + normal close (when bound)
    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ status: 'error', errorMessage: 'IDE_CONTROL_UNAVAILABLE' }),
      }),
    ).toMatchObject({
      ownership: 'current-tab',
      canRetry: true,
      canResume: true,
      canNormalClose: true,
    })

    // An in-use view can only be explicitly resumed after its previous claim is released.
    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ status: 'waiting-release' }),
      }),
    ).toMatchObject({
      ownership: 'current-tab',
      canRetry: false,
      canResume: true,
      canNormalClose: false,
    })

    // Current tab reconciling (e.g. sessionStorage restored) -> resume only until bound ready
    expect(
      classifyInventoryView(serverOpen, 'env-1', {
        'view-1': makeLocalView({ status: 'reconciling' }),
      }),
    ).toMatchObject({
      ownership: 'current-tab',
      canRetry: false,
      canResume: true,
      canNormalClose: false,
    })

    // Current tab when server says CLOSING -> read-only closing state
    expect(
      classifyInventoryView(serverClosing, 'env-1', {
        'view-1': makeLocalView({ status: 'ready' }),
      }),
    ).toMatchObject({
      ownership: 'current-tab',
      canRetry: false,
      canResume: false,
      canNormalClose: false,
      isClosing: true,
    })
  })
})
