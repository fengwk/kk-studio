import { describe, expect, it } from 'vitest'
import { ApiError } from '@/shared/api/client'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { IdeProtocolError } from '@/features/environment/ide/ide-contract'
import type { IdePendingClaim } from '@/features/environment/ide/ide-session-state'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'
import {
  classifyIdeClaimFailure,
  convertPendingForConnection,
  createPendingClaim,
  renewRecoverPending,
  resumePendingClaim,
  toRecoverPending,
  type IdeClaimFailure,
  type IdeClaimStage,
} from '@/features/environment/ide/ide-claim'

const ENV = 'a1000000-0000-4000-8000-000000000001'
const CHAT_SPACE = 'aa000000-0000-4000-8000-000000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const CLAIM = 'e9000000-0000-4000-8000-000000000009'
const NEW_CLAIM = 'e9000000-0000-4000-8000-000000000011'
const ORIGINAL_CLAIM = 'e9000000-0000-4000-8000-000000000010'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const NODE_A = 'e1000000-0000-4000-8000-000000000001'
const NODE_B = 'e1000000-0000-4000-8000-000000000002'
const CONN_A = 'f1000000-0000-4000-8000-000000000001'
const CONN_B = 'f1000000-0000-4000-8000-000000000002'
const IDENTITY_A = { eventNodeId: NODE_A, connectionId: CONN_A }
const IDENTITY_B = { eventNodeId: NODE_B, connectionId: CONN_B }

function createIntent(intentRevision?: string): Extract<IdePendingClaim, { action: 'create' }> {
  return {
    action: 'create',
    viewId: VIEW,
    claimId: CLAIM,
    eventNodeId: NODE_A,
    connectionId: CONN_A,
    ...(intentRevision == null ? {} : { intentRevision }),
  }
}

function resumeIntent(intentRevision?: string): Extract<IdePendingClaim, { action: 'resume' }> {
  return {
    action: 'resume',
    viewId: VIEW,
    claimId: CLAIM,
    eventNodeId: NODE_A,
    connectionId: CONN_A,
    expectedDaemonInstanceId: DAEMON,
    expectedBindingEpoch: '4',
    ...(intentRevision == null ? {} : { intentRevision }),
  }
}

function recoverIntent(extra: Record<string, unknown> = {}): Extract<IdePendingClaim, { action: 'recover' }> {
  return {
    action: 'recover',
    viewId: VIEW,
    claimId: CLAIM,
    eventNodeId: NODE_A,
    connectionId: CONN_A,
    originalClaimId: ORIGINAL_CLAIM,
    originalEventNodeId: NODE_A,
    originalConnectionId: CONN_A,
    ...extra,
  } as Extract<IdePendingClaim, { action: 'recover' }>
}

function viewState(overrides: Partial<IdeViewState> = {}): IdeViewState {
  return {
    environmentId: ENV,
    viewId: VIEW,
    chatSpaceId: CHAT_SPACE,
    mode: 'create',
    status: 'binding',
    claimId: CLAIM,
    attempt: 1,
    daemonInstanceId: DAEMON,
    bindingEpoch: '3',
    iframeLoaded: false,
    workbenchReady: false,
    ...overrides,
  }
}

describe('classifyIdeClaimFailure', () => {
  const cases: Array<{
    name: string
    error: unknown
    stage: IdeClaimStage
    pending: IdePendingClaim
    allowRebind: boolean
    expected: IdeClaimFailure
  }> = [
    {
      name: 'protocol error drops unconfirmed create intent',
      error: new IdeProtocolError('protocol ack mismatch'),
      stage: 'ack',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'protocol-error', message: 'protocol ack mismatch', keepPending: false },
    },
    {
      name: 'protocol error keeps persisted create intent',
      error: new IdeProtocolError('bad response'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'protocol-error', message: 'bad response', keepPending: true },
    },
    {
      name: 'protocol error keeps recover intent',
      error: new IdeProtocolError('bad recover'),
      stage: 'ack',
      pending: recoverIntent(),
      allowRebind: true,
      expected: { kind: 'protocol-error', message: 'bad recover', keepPending: true },
    },
    {
      name: 'VIEW_IN_USE on open resume 409 waits for release',
      error: new ApiError('in use', 409, 'conflict', undefined, 'VIEW_IN_USE'),
      stage: 'open',
      pending: resumeIntent(),
      allowRebind: true,
      expected: { kind: 'waiting-release' },
    },
    {
      name: 'VIEW_IN_USE on ack phase does not wait for release',
      error: new ApiError('in use', 409, 'conflict', undefined, 'VIEW_IN_USE'),
      stage: 'ack',
      pending: resumeIntent(),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'VIEW_IN_USE', intent: 'keep' },
    },
    {
      name: 'VIEW_IN_USE on open create does not wait for release',
      error: new ApiError('in use', 409, 'conflict', undefined, 'VIEW_IN_USE'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'VIEW_IN_USE', intent: 'keep' },
    },
    {
      name: 'DAEMON_NOT_READY waits for daemon',
      error: new ApiError('daemon starting', 503, 'unavailable', undefined, 'DAEMON_NOT_READY'),
      stage: 'open',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'waiting-daemon' },
    },
    {
      name: 'VIEW_GONE ends the view',
      error: new ApiError('gone', 404, 'not_found', undefined, 'VIEW_GONE'),
      stage: 'open',
      pending: resumeIntent(),
      allowRebind: true,
      expected: { kind: 'view-gone' },
    },
    {
      name: 'VIEW_OWNED_BY_OTHER_SESSION detaches the view',
      error: new ApiError('owned', 409, 'conflict', undefined, 'VIEW_OWNED_BY_OTHER_SESSION'),
      stage: 'open',
      pending: resumeIntent(),
      allowRebind: true,
      expected: { kind: 'owned-by-other-session' },
    },
    {
      name: 'STALE_BINDING with rebind recovers instead of replaying',
      error: new ApiError('stale', 409, 'conflict', undefined, 'STALE_BINDING'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'recover' },
    },
    {
      name: 'STALE_BINDING without persisted revision still recovers',
      error: new ApiError('stale', 409, 'conflict', undefined, 'STALE_BINDING'),
      stage: 'open',
      pending: resumeIntent(),
      allowRebind: true,
      expected: { kind: 'recover' },
    },
    {
      name: 'IDE_OUTCOME_UNKNOWN recovers even with persisted revision',
      error: new ApiError('unknown', 503, 'unavailable', undefined, 'IDE_OUTCOME_UNKNOWN', 'unknown-detail'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'recover' },
    },
    {
      name: 'IDE_OUTCOME_UNKNOWN without rebind terminates keeping recover intent',
      error: new ApiError('unknown', 503, 'unavailable', undefined, 'IDE_OUTCOME_UNKNOWN', 'unknown-detail'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: false,
      expected: { kind: 'failed', status: 'error', errorMessage: 'unknown-detail', intent: 'recover' },
    },
    {
      name: 'timeout with persisted revision replays the same PUT once',
      error: new ApiError('Request timeout', undefined, 'timeout'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'replay-once' },
    },
    {
      name: 'timeout without persisted revision recovers',
      error: new ApiError('Request timeout', undefined, 'timeout'),
      stage: 'open',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'recover' },
    },
    {
      name: 'timeout with rebind disabled terminates keeping pending',
      error: new ApiError('Request timeout', undefined, 'timeout'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: false,
      expected: { kind: 'failed', status: 'error', errorMessage: 'Request timeout', intent: 'keep' },
    },
    {
      name: 'unclassified 404 on open is outcome unknown and replays once',
      error: new ApiError('Not Found', 404, 'not_found'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'replay-once' },
    },
    {
      name: 'unclassified 404 on open without persisted revision recovers',
      error: new ApiError('Not Found', 404, 'not_found'),
      stage: 'open',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'recover' },
    },
    {
      name: 'unclassified 404 on ack terminates as error',
      error: new ApiError('Not Found', 404, 'not_found'),
      stage: 'ack',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'Not Found', intent: 'keep' },
    },
    {
      name: 'STALE_BINDING on ack terminates keeping recover intent',
      error: new ApiError('stale', 409, 'conflict', undefined, 'STALE_BINDING'),
      stage: 'ack',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: undefined, intent: 'recover' },
    },
    {
      name: 'CLAIM_CONFLICT clears pending intent',
      error: new ApiError('claim taken', 409, 'conflict', undefined, 'CLAIM_CONFLICT'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'CLAIM_CONFLICT', intent: 'clear' },
    },
    {
      name: 'IDE_CAPACITY_EXCEEDED clears pending intent',
      error: new ApiError('capacity', 429, 'too_many', undefined, 'IDE_CAPACITY_EXCEEDED'),
      stage: 'open',
      pending: resumeIntent(),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'capacity', intent: 'clear' },
    },
    {
      name: 'IDE_ORIGIN_UNAVAILABLE is a known failure not unknown',
      error: new ApiError('origin', 503, 'unavailable', undefined, 'IDE_ORIGIN_UNAVAILABLE'),
      stage: 'open',
      pending: createIntent('5'),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'IDE_ORIGIN_UNAVAILABLE', intent: 'keep' },
    },
    {
      name: 'non-API error is outcome unknown and keeps pending on ack',
      error: new Error('random failure'),
      stage: 'ack',
      pending: createIntent(),
      allowRebind: true,
      expected: { kind: 'failed', status: 'error', errorMessage: 'random failure', intent: 'keep' },
    },
  ]

  it.each(cases)('$name', ({ error, stage, pending, allowRebind, expected }) => {
    expect(classifyIdeClaimFailure(error, stage, pending, allowRebind)).toEqual(expected)
  })
})

describe('pending intent conversion and construction', () => {
  it('keeps the pending intent unchanged when the connection matches', () => {
    const pending = createIntent('5')
    expect(convertPendingForConnection(pending, viewState(), IDENTITY_A)).toBe(pending)
  })

  it('re-registers unacknowledged create on a new connection', () => {
    const pending = createIntent()
    expect(convertPendingForConnection(pending, viewState(), IDENTITY_B)).toEqual({
      action: 'create',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: NODE_B,
      connectionId: CONN_B,
    })
  })

  it('re-registers unacknowledged resume with its target fence on a new connection', () => {
    const pending = resumeIntent()
    expect(convertPendingForConnection(pending, viewState(), IDENTITY_B)).toEqual({
      ...resumeIntent(),
      eventNodeId: NODE_B,
      connectionId: CONN_B,
    })
  })

  it('converts acknowledged create on a new connection into read-only recover', () => {
    const converted = convertPendingForConnection(createIntent('5'), viewState(), IDENTITY_B)
    expect(isCanonicalUuid(converted.claimId)).toBe(true)
    expect(converted.claimId).not.toBe(CLAIM)
    expect(converted).toEqual({
      action: 'recover',
      viewId: VIEW,
      claimId: converted.claimId,
      eventNodeId: NODE_B,
      connectionId: CONN_B,
      originalClaimId: CLAIM,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
      expectedDaemonInstanceId: DAEMON,
      expectedBindingEpoch: '3',
    })
  })

  it('converts existing recover into a fresh recover keeping the original fence', () => {
    const pending = recoverIntent({ intentRevision: '5', expectedDaemonInstanceId: DAEMON, expectedBindingEpoch: '2' })
    const converted = convertPendingForConnection(pending, viewState({ bindingEpoch: '9' }), IDENTITY_B)
    expect(converted).toEqual({
      action: 'recover',
      viewId: VIEW,
      claimId: converted.claimId,
      eventNodeId: NODE_B,
      connectionId: CONN_B,
      originalClaimId: ORIGINAL_CLAIM,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
      expectedDaemonInstanceId: DAEMON,
      expectedBindingEpoch: '2',
    })
    expect(converted.claimId).not.toBe(CLAIM)
  })

  it('toRecoverPending keeps resume input epoch out of the recover fence', () => {
    const fromResume = toRecoverPending(resumeIntent(), viewState(), IDENTITY_A)
    expect(fromResume).toEqual({
      action: 'recover',
      viewId: VIEW,
      claimId: fromResume.claimId,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      originalClaimId: CLAIM,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
      expectedDaemonInstanceId: DAEMON,
    })
    expect(fromResume).not.toHaveProperty('expectedBindingEpoch')

    const fromCreate = toRecoverPending(
      createIntent(),
      viewState({ daemonInstanceId: undefined, bindingEpoch: undefined }),
      IDENTITY_A,
    )
    expect(fromCreate).toEqual({
      action: 'recover',
      viewId: VIEW,
      claimId: fromCreate.claimId,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      originalClaimId: CLAIM,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
    })
    expect(fromCreate).not.toHaveProperty('expectedDaemonInstanceId')
    expect(fromCreate).not.toHaveProperty('expectedBindingEpoch')
  })

  it('constructs create and resume intents verbatim', () => {
    expect(createPendingClaim(VIEW, CLAIM, IDENTITY_A, '/srv/work')).toEqual({
      action: 'create',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      directory: '/srv/work',
    })
    expect(createPendingClaim(VIEW, CLAIM, IDENTITY_A, null)).toEqual({
      action: 'create',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
    })
    expect(createPendingClaim(VIEW, CLAIM, IDENTITY_A)).not.toHaveProperty('directory')
    expect(resumePendingClaim(VIEW, CLAIM, IDENTITY_B, DAEMON, '4')).toEqual({
      action: 'resume',
      viewId: VIEW,
      claimId: CLAIM,
      eventNodeId: NODE_B,
      connectionId: CONN_B,
      expectedDaemonInstanceId: DAEMON,
      expectedBindingEpoch: '4',
    })
  })

  it('renews a recover intent with a new claimId and no intentRevision', () => {
    const pending = recoverIntent({ intentRevision: '5', expectedDaemonInstanceId: DAEMON })
    const renewed = renewRecoverPending(pending, NEW_CLAIM)
    expect(renewed).toEqual({
      action: 'recover',
      viewId: VIEW,
      claimId: NEW_CLAIM,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      originalClaimId: ORIGINAL_CLAIM,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
      expectedDaemonInstanceId: DAEMON,
    })
    expect(renewed).not.toHaveProperty('intentRevision')
    expect(pending.intentRevision).toBe('5')
  })
})
