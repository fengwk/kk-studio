import { describe, expect, it } from 'vitest'
import type { EnvironmentIdeViewDTO } from '@/shared/api/generated/contracts'
import {
  buildOpenRequest,
  IdeProtocolError,
  normalizeIdeView,
  validateCommandView,
  validateIdeSessionTime,
  validateOpenResponse,
} from '@/features/environment/ide/ide-contract'
import type { IdePendingClaim } from '@/features/environment/ide/ide-session-state'

const ENV = 'a1000000-0000-4000-8000-000000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const CLAIM = 'e1000000-0000-4000-8000-000000000001'
const EVENT_NODE = 'f1000000-0000-4000-8000-000000000001'
const CONNECTION = 'f2000000-0000-4000-8000-000000000002'
const BROWSER = 'b1000000-0000-4000-8000-000000000001'
const CHAT_SPACE = 'a2000000-0000-4000-8000-000000000002'
const IDE_ORIGIN = `${new URL(window.location.origin).protocol}//ide.example.test:8443`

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
    daemonPublicKey: 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ',
    p2p: { stunUrls: ['stun:stun.example:3478'] },
    bindingEpoch: '10',
    directory: '/workspace/a|b',
    workspacePath: '/workspace/a|b',
    state: 'OPEN',
    requiresResume: false,
    entryUrl: null,
    entryExpiresAt: null,
    ...overrides,
  }
}

function openedView(overrides: Partial<EnvironmentIdeViewDTO> = {}): EnvironmentIdeViewDTO {
  return {
    ...view(),
    requiresResume: false,
    entryUrl: `${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t`,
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
  it('normalizes a wire null directory to the omitted no-directory view', () => {
    expect(normalizeIdeView({ ...view(), directory: null })).toEqual(viewWithoutDirectory())
  })

  it('preserves explicit null daemon connection fields from the generated response contract', () => {
    const request = buildOpenRequest(pending(), BROWSER)
    const response = openedView({ bindingEpoch: '11', daemonPublicKey: null, p2p: null })

    expect(validateOpenResponse(ENV, VIEW, request, response)).toMatchObject({
      daemonPublicKey: null,
      p2p: null,
    })
  })

  it('rejects a command receipt with control characters in its directory', () => {
    expect(() => validateCommandView(ENV, BROWSER, VIEW, malformedView({
      directory: '/workspace/\u0000a',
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
    expect(buildOpenRequest(pending(), BROWSER, CHAT_SPACE)).toHaveProperty('chatSpaceId', CHAT_SPACE)
    expect(resumeRequest).not.toHaveProperty('chatSpaceId')
    const response = openedView({ bindingEpoch: '13' })
    expect(validateOpenResponse(ENV, VIEW, resumeRequest, response)).toMatchObject({
      viewId: VIEW,
      daemonInstanceId: DAEMON,
      daemonPublicKey: 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ',
      p2p: { stunUrls: ['stun:stun.example:3478'] },
      bindingEpoch: '13',
      requiresResume: false,
      entryExpiresAt: 1767225630000,
    })
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, openedView())).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response,
      claimId: 'e2000000-0000-4000-8000-000000000002',
    })).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response,
      daemonInstanceId: 'd2000000-0000-4000-8000-000000000002',
    })).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response, daemonPublicKey: 'not-a-key',
    })).toThrow(IdeProtocolError)
    expect(() => validateOpenResponse(ENV, VIEW, resumeRequest, {
      ...response, p2p: { stunUrls: [4] } as never,
    })).toThrow(IdeProtocolError)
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
    const pendingRecover = {
      action: 'recover',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: EVENT_NODE,
      connectionId: CONNECTION,
      intentRevision: '15',
      originalClaimId: ORIG_CLAIM,
      originalEventNodeId: ORIG_NODE,
      originalConnectionId: ORIG_CONN,
      expectedDaemonInstanceId: DAEMON,
    } satisfies IdePendingClaim
    const recoverRequest = buildOpenRequest(pendingRecover, BROWSER)
    expect(recoverRequest).toHaveProperty('expectedDaemonInstanceId', DAEMON)
    expect(recoverRequest).not.toHaveProperty('expectedBindingEpoch')

    const recovered = openedView({
      eventNodeId: ORIG_NODE,
      connectionId: ORIG_CONN,
      claimId: ORIG_CLAIM,
      requiresResume: true,
      entryUrl: null,
      entryExpiresAt: null,
    })
    const needsResume = validateOpenResponse(ENV, VIEW, recoverRequest, recovered)
    expect(needsResume).toMatchObject({
      daemonInstanceId: DAEMON,
      bindingEpoch: '10',
      requiresResume: true,
    })
    expect(needsResume.entryUrl).toBeUndefined()

    const sameConnectionRequest = buildOpenRequest({
      ...pendingRecover,
      originalEventNodeId: EVENT_NODE,
      originalConnectionId: CONNECTION,
    }, BROWSER)
    const sameConnectionReceipt = openedView({ claimId: ORIG_CLAIM })
    expect(validateOpenResponse(ENV, VIEW, sameConnectionRequest, sameConnectionReceipt)).toMatchObject({
      claimId: ORIG_CLAIM,
      requiresResume: false,
      entryUrl: sameConnectionReceipt.entryUrl,
    })
    expect(() => validateOpenResponse(ENV, VIEW, sameConnectionRequest, {
      ...sameConnectionReceipt, requiresResume: true, entryUrl: null, entryExpiresAt: null,
    })).toThrow(IdeProtocolError)

    const invalidReceipts: Array<Partial<EnvironmentIdeViewDTO>> = [
      { claimId: CLAIM },
      { eventNodeId: EVENT_NODE },
      { connectionId: CONNECTION },
      { daemonInstanceId: 'd2000000-0000-4000-8000-000000000002' },
      { state: 'CLOSING' },
      { requiresResume: false, entryUrl: sameConnectionReceipt.entryUrl },
      { entryUrl: sameConnectionReceipt.entryUrl },
    ]
    for (const patch of invalidReceipts) {
      expect(() => validateOpenResponse(ENV, VIEW, recoverRequest, { ...recovered, ...patch })).toThrow(IdeProtocolError)
    }

    // 已知的 recover epoch 是结果的精确围栏，而不是下限。
    const exactRequest = buildOpenRequest({ ...pendingRecover, expectedBindingEpoch: '10' }, BROWSER)
    expect(exactRequest).toHaveProperty('expectedBindingEpoch', '10')
    expect(validateOpenResponse(ENV, VIEW, exactRequest, recovered).bindingEpoch).toBe('10')
    for (const bindingEpoch of ['9', '11']) {
      expect(() => validateOpenResponse(ENV, VIEW, exactRequest, { ...recovered, bindingEpoch })).toThrow(IdeProtocolError)
    }
  })

  it('accepts a zero-root OPEN receipt and command receipt without directory', () => {
    const request = buildOpenRequest(pending(), BROWSER)
    const entryUrl = `${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t`
    const nullDirectory: EnvironmentIdeViewDTO = {
      ...openedView({ entryUrl, bindingEpoch: '11' }),
      directory: null,
    }
    const omittedDirectory: EnvironmentIdeViewDTO = {
      ...viewWithoutDirectory({ bindingEpoch: '11' }),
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
