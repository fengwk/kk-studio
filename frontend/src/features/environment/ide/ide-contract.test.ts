import { describe, expect, it } from 'vitest'
import type {
  EnvironmentIdeViewDTO,
  EnvironmentIdeViewSnapshotDTO,
} from '@/shared/api/generated/contracts'
import type { EnvironmentIdeOpenedViewDTO } from '@/features/environment/ide/environment-ide-service'
import {
  buildOpenRequest,
  canonicalJson,
  IdeProtocolError,
  normalizeIdeView,
  validateCommandView,
  validateIdeSessionTime,
  validateOpenResponse,
  validateViewSnapshot,
  viewFingerprint,
} from '@/features/environment/ide/ide-contract'
import type { IdePendingClaim } from '@/features/environment/ide/ide-session-state'

const ENV = 'a1000000-0000-4000-8000-000000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const CLAIM = 'e1000000-0000-4000-8000-000000000001'
const EVENT_NODE = 'f1000000-0000-4000-8000-000000000001'
const CONNECTION = 'f2000000-0000-4000-8000-000000000002'
const BROWSER = 'b1000000-0000-4000-8000-000000000001'

const ORIG_CLAIM = 'e2000000-0000-4000-8000-000000000002'
const ORIG_NODE = 'f3000000-0000-4000-8000-000000000003'
const ORIG_CONN = 'f4000000-0000-4000-8000-000000000004'

function view(overrides: Partial<EnvironmentIdeViewDTO> = {}): EnvironmentIdeViewDTO {
  return {
    viewId: VIEW,
    environmentId: ENV,
    browserSessionId: BROWSER,
    eventNodeId: EVENT_NODE,
    connectionId: CONNECTION,
    claimId: CLAIM,
    daemonInstanceId: DAEMON,
    bindingEpoch: '10',
    directory: '/workspace/a|b',
    workspacePath: '/workspace/a|b',
    state: 'OPEN',
    ...overrides,
  }
}

function openedView(overrides: Partial<EnvironmentIdeOpenedViewDTO> = {}): EnvironmentIdeOpenedViewDTO {
  return {
    ...view(),
    requiresResume: false,
    entryUrl: `/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t`,
    entryExpiresAt: 1767225630000,
    ...overrides,
  }
}

/** 仅用于构造服务端畸形回执；正常 fixture 全部使用精确 DTO 类型。 */
function malformedView(patch: Record<string, unknown>): EnvironmentIdeViewDTO {
  return { ...view(), ...patch } as EnvironmentIdeViewDTO
}

/** 无目录 workspace 的 wire 视图：服务端省略 directory。 */
function viewWithoutDirectory(overrides: Partial<EnvironmentIdeViewDTO> = {}): EnvironmentIdeViewDTO {
  const wire: EnvironmentIdeViewDTO = { ...view() }
  delete wire.directory
  return { ...wire, ...overrides }
}

function snapshot(overrides: Partial<EnvironmentIdeViewSnapshotDTO> = {}): EnvironmentIdeViewSnapshotDTO {
  return {
    daemonInstanceId: DAEMON,
    revision: '20',
    view: view(),
    ...overrides,
  }
}

function pending(
  overrides: Partial<Extract<IdePendingClaim, { action: 'resume' }>> = {},
): Extract<IdePendingClaim, { action: 'resume' }> {
  return {
    action: 'resume',
    viewId: VIEW,
    claimId: CLAIM,
    eventNodeId: EVENT_NODE,
    connectionId: CONNECTION,
    intentRevision: '12',
    expectedBindingEpoch: '10',
    expectedDaemonInstanceId: DAEMON,
    ...overrides,
  }
}

describe('IDE contract validation', () => {
  it('canonical JSON is key-order independent and does not collide on path separators', () => {
    expect(canonicalJson({ b: 1, a: { d: 'x|y', c: ['p|q'] } }))
      .toBe(canonicalJson({ a: { c: ['p|q'], d: 'x|y' }, b: 1 }))
    expect(canonicalJson({ path: 'a|b' })).not.toBe(canonicalJson({ path: 'a', extra: 'b' }))
    expect(viewFingerprint(view())).toBe(viewFingerprint(view()))
    expect(viewFingerprint(view())).not.toBe(viewFingerprint(malformedView({
      directory: '/workspace/a',
      workspacePath: 'b',
    })))
  })

  it('accepts a canonical single-view snapshot with revision gaps and bindingEpoch <= revision', () => {
    const accepted = validateViewSnapshot(ENV, VIEW, BROWSER, snapshot())
    expect(accepted.revision).toBe('20')
    expect(accepted.daemonInstanceId).toBe(DAEMON)
    expect(accepted.view?.bindingEpoch).toBe('10')
  })

  it('normalizes a wire null directory and an omitted directory to the same no-directory view', () => {
    expect(normalizeIdeView({ ...view(), directory: null })).toEqual(viewWithoutDirectory())
    expect(viewFingerprint({ ...view(), directory: null }))
      .toBe(viewFingerprint(viewWithoutDirectory()))
    expect(viewFingerprint(viewWithoutDirectory())).not.toBe(viewFingerprint(view()))
  })

  /** 零根 workspace 没有目录；快照指纹不能因 wire 的 null/缺省写法而冲突。 */
  it('accepts a zero-root snapshot with a null or omitted directory', () => {
    const nullDirectory = validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: { ...view(), directory: null },
    }))
    const omittedDirectory = validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: viewWithoutDirectory(),
    }))
    expect(nullDirectory.view?.directory).toBeUndefined()
    expect(omittedDirectory.view?.directory).toBeUndefined()
    expect(omittedDirectory.view?.workspacePath).toBe('/workspace/a|b')
    expect(viewFingerprint(nullDirectory.view)).toBe(viewFingerprint(omittedDirectory.view))
  })

  it('rejects a present directory that is empty or contains control characters', () => {
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: malformedView({ directory: '' }),
    }))).toThrow(IdeProtocolError)
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: malformedView({ directory: '/workspace/\u0000a' }),
    }))).toThrow(IdeProtocolError)
    expect(() => validateCommandView(ENV, BROWSER, VIEW, malformedView({
      directory: '/workspace/\u0000a',
    }))).toThrow(IdeProtocolError)
  })

  it('rejects a snapshot whose binding epoch exceeds the revision or omits workspacePath', () => {
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      revision: '9',
    }))).toThrow(IdeProtocolError)
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: malformedView({ workspacePath: undefined }),
    }))).toThrow(IdeProtocolError)
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: malformedView({ workspacePath: '' }),
    }))).toThrow(IdeProtocolError)
  })

  it('rejects entryUrl in a pure read snapshot and mismatched daemon instance', () => {
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: malformedView({ entryUrl: '/ide/x' }),
    }))).toThrow(IdeProtocolError)
    expect(() => validateViewSnapshot(ENV, VIEW, BROWSER, snapshot({
      view: view({ daemonInstanceId: 'd2000000-0000-4000-8000-000000000002' }),
    }))).toThrow(IdeProtocolError)
  })

  it('requires a complete workspacePath in command receipts instead of falling back to directory', () => {
    expect(() => validateCommandView(ENV, BROWSER, VIEW, malformedView({
      workspacePath: undefined,
    }))).toThrow(IdeProtocolError)
    expect(() => validateCommandView(ENV, BROWSER, VIEW, malformedView({
      workspacePath: '',
    }))).toThrow(IdeProtocolError)
    expect(validateCommandView(ENV, BROWSER, VIEW, view())).toMatchObject({
      bindingEpoch: '10',
      daemonInstanceId: DAEMON,
      workspacePath: '/workspace/a|b',
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
    })
  })

  it('validates the frozen claim identity, instance and epoch on PUT receipts', () => {
    const resumeRequest = buildOpenRequest(pending(), BROWSER) as Extract<
      ReturnType<typeof buildOpenRequest>,
      { action: 'resume' }
    >
    const response = openedView()
    expect(validateOpenResponse(ENV, VIEW, resumeRequest, response)).toMatchObject({
      viewId: VIEW,
      daemonInstanceId: DAEMON,
      bindingEpoch: '10',
      requiresResume: false,
      entryExpiresAt: 1767225630000,
    })
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, openedView({
      claimId: 'e2000000-0000-4000-8000-000000000002',
    }))).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, openedView({
      daemonInstanceId: 'd2000000-0000-4000-8000-000000000002',
    }))).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, {
      ...resumeRequest,
      expectedBindingEpoch: '20',
    }, response)).toThrow(IdeProtocolError)
    // 规范 UUID 仍可能属于旧连接，不能把它发布为当前连接的授权。
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response, connectionId: 'f2000000-0000-4000-8000-000000000003',
    })).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response, eventNodeId: 'f1000000-0000-4000-8000-000000000003',
    })).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response, requiresResume: true, entryUrl: null, entryExpiresAt: null,
    })).toThrow(IdeProtocolError)
  })

  it('validates recover responses with requiresResume true or same-connection entryUrl', () => {
    const recoverRequest = buildOpenRequest({
      action: 'recover',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
      intentRevision: '15',
      originalClaimId: ORIG_CLAIM,
      originalEventNodeId: ORIG_NODE,
      originalConnectionId: ORIG_CONN,
    }, BROWSER)

    const needsResume = validateOpenResponse(ENV, VIEW, recoverRequest, openedView({
      eventNodeId: ORIG_NODE,
      connectionId: ORIG_CONN,
      claimId: ORIG_CLAIM,
      requiresResume: true,
      entryUrl: null,
      entryExpiresAt: null,
    }))
    expect(needsResume).toMatchObject({
      daemonInstanceId: DAEMON,
      bindingEpoch: '10',
      requiresResume: true,
    })
    expect(needsResume.entryUrl).toBeUndefined()

    const directEntry = validateOpenResponse(ENV, VIEW, recoverRequest, openedView({
      claimId: ORIG_CLAIM,
      requiresResume: false,
    }))
    expect(directEntry.requiresResume).toBe(false)
    expect(directEntry.claimId).toBe(ORIG_CLAIM)

    expect(() => validateOpenResponse(ENV, VIEW, recoverRequest, openedView({
      requiresResume: true,
      entryUrl: `/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t`,
      entryExpiresAt: 1767225630000,
    }))).toThrow(IdeProtocolError)
  })

  it('accepts a zero-root OPEN receipt and command receipt without directory', () => {
    const request = buildOpenRequest(pending(), BROWSER)
    const entryUrl = `/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t`
    const nullDirectory: EnvironmentIdeOpenedViewDTO = {
      ...openedView({ entryUrl }),
      directory: null,
    }
    const omittedDirectory: EnvironmentIdeOpenedViewDTO = {
      ...viewWithoutDirectory(),
      entryUrl,
      requiresResume: false,
      entryExpiresAt: 1767225630000,
    }

    for (const response of [nullDirectory, omittedDirectory]) {
      const opened = validateOpenResponse(ENV, VIEW, request, response)
      expect(opened.workspacePath).toBe('/workspace/a|b')
      expect(opened.directory).toBeUndefined()

      const commanded = validateCommandView(ENV, BROWSER, VIEW, response)
      expect(commanded.workspacePath).toBe('/workspace/a|b')
      expect(commanded.directory).toBeUndefined()
    }
  })

  it('requires persisted intentRevision before building PUT request and encodes discriminated actions', () => {
    expect(() => buildOpenRequest({
      action: 'create',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
    }, BROWSER)).toThrow(IdeProtocolError)

    const resume = buildOpenRequest(pending(), BROWSER)
    expect(resume).toEqual({
      action: 'resume',
      browserSessionId: BROWSER,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
      claimId: CLAIM,
      intentRevision: '12',
      expectedBindingEpoch: '10',
      expectedDaemonInstanceId: DAEMON,
    })

    const create = buildOpenRequest({
      action: 'create',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
      intentRevision: '13',
      directory: '/workspace/new',
    }, BROWSER)
    expect(create).toEqual({
      action: 'create',
      browserSessionId: BROWSER,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
      claimId: CLAIM,
      intentRevision: '13',
      directory: '/workspace/new',
    })

    const zeroRoot = buildOpenRequest({
      action: 'create',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
      intentRevision: '14',
      directory: null,
    }, BROWSER)
    expect(zeroRoot).not.toHaveProperty('directory')
  })

  it('validates __ide/session time payload strictly', () => {
    expect(validateIdeSessionTime({ serverTime: 1000, expiresAt: 5000 })).toEqual({
      serverTime: 1000,
      expiresAt: 5000,
    })
    expect(() => validateIdeSessionTime({ serverTime: 1000, expiresAt: 5000, extra: 1 })).toThrow(IdeProtocolError)
    expect(() => validateIdeSessionTime({ serverTime: 0, expiresAt: 5000 })).toThrow(IdeProtocolError)
  })
})
