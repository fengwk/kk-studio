import { describe, expect, it } from 'vitest'
import { decodeServerMessage, type ApplicationEventSpaceResource } from './protocol'

const spaceId = '2014241484793662506'
const decode = (frame: unknown) => decodeServerMessage(JSON.stringify(frame))

describe('Space event frames', () => {
  it.each([
    [{ kind: 'space', id: spaceId } as const satisfies ApplicationEventSpaceResource],
    [{ kind: 'spaces' } as const satisfies ApplicationEventSpaceResource],
  ])('accepts changed with empty data and no cursor', (resource) => {
    const ack = { type: 'subscribed', resource, cursor: '0' }
    const event = { type: 'event', resource, name: 'changed', data: {} }
    expect(decode(ack)).toEqual(ack)
    expect(decode(event)).toEqual(event)
    expect(decode({ ...event, cursor: '0' })).toBeNull()
    expect(decode({ ...event, data: { id: spaceId } })).toMatchObject({
      type: 'error',
      resource,
      code: 'INVALID_EVENT_PAYLOAD',
    })
  })

  it('requires a canonical ID only on the per-space resource', () => {
    expect(decode({ type: 'subscribed', resource: { kind: 'space' }, cursor: '0' })).toBeNull()
    expect(decode({ type: 'subscribed', resource: { kind: 'spaces', id: spaceId }, cursor: '0' })).toBeNull()
  })
})
