import { describe, expect, it } from 'vitest'
import { decodeServerMessage, INVALID_EVENT_PAYLOAD } from './protocol'

const resource = { kind: 'workspace', id: '780cbbd3-a765-45df-aec6-8048b6d8ce2a' }
const scheduleId = '11111111-2222-4333-8444-555555555555'
const thread = { id: scheduleId, title: 'Main', state: 'WAITING', reason: null, version: '9007199254740993', lastActivityAt: 123 }
const patch = { change: 'threads', treeVersion: '42', thread }
const decode = (frame: unknown) => decodeServerMessage(JSON.stringify(frame))

describe('workspace event frames', () => {
  it.each([
    ['tree', { treeVersion: '9007199254740993' }],
    ['threads', patch],
    ['space', { version: '0' }],
    ['schedules', {}],
    ['schedules', { scheduleId }],
  ])('decodes %s without a durable cursor', (name, data) => {
    const frame = { type: 'event', resource, name, data }
    expect(decode(frame)).toEqual(frame)
    expect(decode({ ...frame, cursor: '0' })).toBeNull()
  })

  it('rejects legacy, malformed, and overbroad thread summaries without closing the socket', () => {
    const malformed = [
      {},
      { ...patch, thread: { ...thread, version: 1 } },
      { ...patch, thread: { ...thread, messages: [] } },
      { ...patch, thread: { ...thread, state: 'UNKNOWN' } },
    ]
    for (const data of malformed) {
      expect(decode({ type: 'event', resource, name: 'threads', data }))
        .toMatchObject({ type: 'error', resource, code: INVALID_EVENT_PAYLOAD })
    }
  })

  it('accepts a workspace-list subscription and change without an ID or cursor', () => {
    const ownList = { kind: 'workspaces' }
    const ack = { type: 'subscribed', resource: ownList, cursor: '0' }
    const frame = { type: 'event', resource: ownList, name: 'changed', data: { change: 'workspaces' } }
    expect(decode(ack)).toEqual(ack)
    expect(decode(frame)).toEqual(frame)
    expect(decode({ ...ack, resource: { ...ownList, id: scheduleId } })).toBeNull()
    expect(decode({ ...frame, cursor: '0' })).toBeNull()
    expect(decode({ ...frame, resource: { kind: 'workspace', id: scheduleId } })).toBeNull()
    expect(decode({ ...frame, resource: { kind: 'chat-spaces' } }))
      .toMatchObject({ type: 'error', resource: { kind: 'chat-spaces' }, code: INVALID_EVENT_PAYLOAD })
    expect(decode({ ...frame, data: { change: 'chat-spaces' } }))
      .toMatchObject({ type: 'error', resource: ownList, code: INVALID_EVENT_PAYLOAD })
    expect(decode({ ...frame, data: { ...frame.data, id: scheduleId } }))
      .toMatchObject({ type: 'error', resource: ownList, code: INVALID_EVENT_PAYLOAD })
  })

  it('scopes bad payloads to the workspace and accepts only the hint ACK cursor', () => {
    expect(decode({ type: 'subscribed', resource: { kind: 'workspace' }, cursor: '0' })).toBeNull()
    expect(decode({ type: 'event', resource, name: 'tree', data: { treeVersion: '01' } }))
      .toMatchObject({ type: 'error', resource, code: INVALID_EVENT_PAYLOAD })
    expect(decode({ type: 'event', resource, name: 'schedules', data: { scheduleId: 'not-a-uuid' } }))
      .toMatchObject({ type: 'error', resource, code: INVALID_EVENT_PAYLOAD })
    expect(decode({ type: 'event', resource, name: 'schedules', data: { scheduleId, extra: 1 } }))
      .toMatchObject({ type: 'error', resource, code: INVALID_EVENT_PAYLOAD })
    const ack = { type: 'subscribed', resource, cursor: '0' }
    expect(decode(ack)).toEqual(ack)
    expect(decode({ ...ack, cursor: '1' })).toBeNull()
  })
})
