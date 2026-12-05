import assert from 'node:assert/strict'
import test from 'node:test'
import { MuxEventSocket } from '../lib/mux-websocket.mjs'

class FakeCarrier extends EventTarget {
  constructor() {
    super()
    this.readyState = 0
    this.records = []
  }

  send(record) {
    this.records.push(new Uint8Array(record))
  }

  close() {
    this.readyState = 3
  }

  receive(record) {
    const bytes = new Uint8Array(record)
    this.dispatchEvent(new MessageEvent('message', { data: bytes.buffer }))
  }
}

function record(type, streamId, payload = new Uint8Array(), priority = 0, flags = 0) {
  const bytes = new Uint8Array(14 + payload.length)
  const view = new DataView(bytes.buffer)
  view.setUint16(0, 12 + payload.length)
  bytes[2] = 1
  bytes[3] = type
  bytes[4] = flags
  bytes[5] = priority
  view.setUint32(6, streamId)
  view.setUint32(10, payload.length)
  bytes.set(payload, 14)
  return bytes
}

function frameFields(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  return {
    type: bytes[3],
    flags: bytes[4],
    priority: bytes[5],
    streamId: view.getUint32(6),
    payload: bytes.subarray(14),
  }
}

test('E2E client opens the Mux events stream and applies the JSON u32 message boundary', () => {
  const carrier = new FakeCarrier()
  const socket = new MuxEventSocket(carrier)
  const received = []
  socket.addEventListener('message', event => received.push(JSON.parse(event.data)))
  carrier.dispatchEvent(new Event('open'))

  const open = frameFields(carrier.records[0])
  assert.equal(open.type, 0x01)
  assert.equal(open.priority, 1)
  assert.equal(open.streamId, 1)
  assert.deepEqual([...open.payload], [6, 101, 118, 101, 110, 116, 115])

  carrier.receive(record(0x02, 1))
  assert.equal(socket.readyState, 1)
  const sent = { type: 'subscribe', resource: { kind: 'thread', id: 'abc' } }
  socket.send(JSON.stringify(sent))
  const data = frameFields(carrier.records.at(-1))
  assert.equal(data.type, 0x00)
  assert.equal(data.priority, 1)
  assert.equal(data.streamId, 1)
  const messageLength = new DataView(data.payload.buffer, data.payload.byteOffset, data.payload.byteLength).getUint32(0)
  assert.equal(messageLength, data.payload.length - 4)
  assert.deepEqual(JSON.parse(new TextDecoder().decode(data.payload.subarray(4))), sent)

  const reply = new TextEncoder().encode(JSON.stringify({ type: 'subscribed', resource: sent.resource, cursor: '0' }))
  const payload = new Uint8Array(4 + reply.length)
  new DataView(payload.buffer).setUint32(0, reply.length)
  payload.set(reply, 4)
  carrier.receive(record(0x00, 1, payload))
  assert.deepEqual(received, [{ type: 'subscribed', resource: sent.resource, cursor: '0' }])
  assert.deepEqual(carrier.records.slice(-2).map(frame => frameFields(frame).streamId), [1, 0])
})

test('E2E client queues DATA in order until stream and connection credit is available', () => {
  const carrier = new FakeCarrier()
  const socket = new MuxEventSocket(carrier)
  carrier.dispatchEvent(new Event('open'))
  carrier.receive(record(0x02, 1))
  socket.outgoingWindow = 3
  socket.connectionWindow = 2

  socket.send('first')
  socket.send('second')
  assert.equal(carrier.records.filter(frame => frameFields(frame).type === 0x00).length, 1)
  assert.equal(frameFields(carrier.records.at(-1)).payload.length, 2)

  const update = (streamId, increment) => {
    const payload = new Uint8Array(4)
    new DataView(payload.buffer).setUint32(0, increment)
    carrier.receive(record(0x05, streamId, payload))
  }
  update(0, 5)
  update(1, 10)
  update(0, 5)
  update(1, 10)
  update(0, 7)

  const data = carrier.records.map(frameFields).filter(frame => frame.type === 0x00)
  assert.ok(data.length > 2)
  assert.ok(data.every(frame => frame.priority === 1))
  const payload = new Uint8Array(data.reduce((length, frame) => length + frame.payload.length, 0))
  let offset = 0
  for (const frame of data) {
    payload.set(frame.payload, offset)
    offset += frame.payload.length
  }
  const expected = ['first', 'second'].map(message => {
    const bytes = new TextEncoder().encode(message)
    const framed = new Uint8Array(4 + bytes.length)
    new DataView(framed.buffer).setUint32(0, bytes.length)
    framed.set(bytes, 4)
    return framed
  })
  assert.deepEqual([...payload], [...expected[0], ...expected[1]])
  assert.equal(socket.outgoingWindow, 4)
  assert.equal(socket.connectionWindow, 0)
})

test('E2E client emits one close after server FIN and delivers preceding application DATA', () => {
  const carrier = new FakeCarrier()
  const socket = new MuxEventSocket(carrier)
  const messages = []
  let closes = 0
  socket.addEventListener('message', event => messages.push(JSON.parse(event.data)))
  socket.addEventListener('close', () => closes++)
  carrier.dispatchEvent(new Event('open'))
  carrier.receive(record(0x02, 1))

  const message = { type: 'event', name: 'snapshot' }
  const encoded = new TextEncoder().encode(JSON.stringify(message))
  const appPayload = new Uint8Array(4 + encoded.length)
  new DataView(appPayload.buffer).setUint32(0, encoded.length)
  appPayload.set(encoded, 4)
  const dataRecord = record(0x00, 1, appPayload)
  const finRecord = record(0x03, 1)
  const ordered = new Uint8Array(dataRecord.length + finRecord.length)
  ordered.set(dataRecord)
  ordered.set(finRecord, dataRecord.length)
  carrier.receive(ordered)
  carrier.receive(record(0x03, 1))
  carrier.dispatchEvent(new Event('close'))

  assert.deepEqual(messages, [message])
  assert.equal(closes, 1)
  assert.equal(socket.readyState, 3)
})
