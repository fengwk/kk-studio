import assert from 'node:assert/strict'
import test from 'node:test'
import { cases } from '../cases/app-events.mjs'

const connected = {
  type: 'connected', heartbeatIntervalMillis: '15000',
  eventNodeId: '00000000-0000-4000-8000-000000000001',
  connectionId: '00000000-0000-4000-8000-000000000002',
}

function heartbeatProbe(firstFrame) {
  const socket = new EventTarget()
  socket.readyState = 1
  socket.close = (code) => { assert.equal(code, 1000); socket.readyState = 3 }
  const artifacts = []
  const result = cases.find(({ id }) => id === 'events.heartbeat_keepalive').run({
    openWebSocket(path) { assert.equal(path, '/ws/client'); return socket },
    writeArtifact(name, text) { artifacts.push([name, JSON.parse(text)]) },
  })
  for (const frame of [firstFrame, { type: 'heartbeat' }]) {
    socket.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(frame) }))
  }
  return { result, socket, artifacts }
}

test('heartbeat accepts UUID transport identities and a decimal interval, and closes on exit', async () => {
  const { result, socket, artifacts } = heartbeatProbe(connected)
  await result
  assert.equal(socket.readyState, 3)
  assert.equal(artifacts.length, 1)
  assert.equal(artifacts[0][0], 'heartbeat.json')
  assert.deepEqual(artifacts[0][1].frame, { type: 'heartbeat' })
})

test('heartbeat rejects business-ID transport identity and interval overflow', async () => {
  for (const [frame, error] of [
    [{ ...connected, eventNodeId: '7' }, /invalid connected identity/],
    [{ ...connected, heartbeatIntervalMillis: '9223372036854775808' }, /canonical non-negative decimal/],
  ]) {
    const { result, socket, artifacts } = heartbeatProbe(frame)
    await assert.rejects(result, error)
    assert.equal(socket.readyState, 3)
    assert.deepEqual(artifacts, [])
  }
})
