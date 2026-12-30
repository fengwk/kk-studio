/**
 * Focused protocol tests for the deploy/test HTTP mock.
 *
 * Run from the repository root:
 *
 *     node --test deploy/test/mock/server.test.mjs
 */

import assert from 'node:assert/strict'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { buildServer } from './server.mjs'

/** Start a mock server on an ephemeral loopback port and return a request helper plus a cleanup. */
async function startMock(opencliBearerToken) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-mock-'))
  const routesPath = path.join(directory, 'routes.json')
  writeFileSync(routesPath, '{"routes": []}')
  const server = await buildServer(routesPath, { host: '127.0.0.1', port: 0, opencliBearerToken })
  const base = `http://127.0.0.1:${server.address().port}`
  return {
    async request(method, requestPath, body, headers = {}) {
      const response = await fetch(base + requestPath, { method, body, headers })
      return { status: response.status, headers: response.headers, payload: Buffer.from(await response.arrayBuffer()) }
    },
    async close() {
      server.closeAllConnections()
      await new Promise((resolve) => server.close(resolve))
      rmSync(directory, { recursive: true, force: true })
    },
  }
}

const postJson = (mock, requestPath, document, headers = {}) =>
  mock.request('POST', requestPath, JSON.stringify(document), { 'Content-Type': 'application/json', ...headers })

test('test intent: chat completions returns a deterministic OpenAI SSE stream', async () => {
  const mock = await startMock()
  try {
    const { status, headers, payload } = await postJson(mock, '/v1/chat/completions', {
      model: 'acceptance-stub',
      messages: [{ role: 'user', content: 'ping' }],
    })
    assert.equal(status, 200)
    assert.equal(headers.get('content-type'), 'text/event-stream')
    const body = payload.toString('utf8')
    assert.ok(body.endsWith('data: [DONE]\n\n'), body)

    const events = body.trim().split('\n\n')
    const chunks = events.slice(0, -1).map((event) => {
      assert.ok(event.startsWith('data: '), event)
      return JSON.parse(event.slice('data: '.length))
    })
    assert.ok(chunks.length >= 2)
    for (const chunk of chunks) {
      assert.equal(chunk.id, 'chatcmpl-acceptance-stub-1')
      assert.equal(chunk.object, 'chat.completion.chunk')
      assert.equal(chunk.model, 'acceptance-stub')
      assert.equal(chunk.choices.length, 1)
      assert.equal(chunk.choices[0].index, 0)
    }
    assert.equal(chunks[0].choices[0].delta.role, 'assistant')
    assert.equal(
      chunks.map((chunk) => chunk.choices[0].delta.content ?? '').join(''),
      'This is a deterministic offline acceptance stub response.',
    )
    assert.equal(chunks.at(-1).choices[0].finish_reason, 'stop')
    const usage = chunks.at(-1).usage
    assert.ok(Number.isInteger(usage.prompt_tokens) && usage.prompt_tokens > 0, JSON.stringify(usage))
    assert.ok(Number.isInteger(usage.completion_tokens) && usage.completion_tokens > 0, JSON.stringify(usage))
    assert.equal(usage.total_tokens, usage.prompt_tokens + usage.completion_tokens)
  } finally {
    await mock.close()
  }
})

test('test intent: chat completions echoes the request model', async () => {
  const mock = await startMock()
  try {
    const { status, payload } = await postJson(mock, '/v1/chat/completions', {
      model: 'custom-model',
      messages: [{ role: 'user', content: 'ping' }],
    })
    assert.equal(status, 200)
    const first = payload.toString('utf8').split('\n\n')[0].slice('data: '.length)
    assert.equal(JSON.parse(first).model, 'custom-model')
  } finally {
    await mock.close()
  }
})

test('test intent: chat completions rejects invalid JSON with a 500', async () => {
  const mock = await startMock()
  try {
    const { status, payload } = await mock.request('POST', '/v1/chat/completions', '{not json')
    assert.equal(status, 500)
    assert.ok(payload.toString('utf8').includes('chat completions mock failed'))
  } finally {
    await mock.close()
  }
})

test('test intent: chat completions only answers POST', async () => {
  const mock = await startMock()
  try {
    const { status, payload } = await mock.request('GET', '/v1/chat/completions')
    assert.equal(status, 404)
    assert.ok(payload.toString('utf8').includes('no mock route'))
  } finally {
    await mock.close()
  }
})

const TOKEN = 'synthetic-opencli-key'

test('test intent: the health check requires no auth', async () => {
  const mock = await startMock(TOKEN)
  try {
    const { status, headers, payload } = await mock.request('GET', '/health')
    assert.equal(headers.get('content-length'), String(payload.length))
    assert.equal(status, 200)
    assert.deepEqual(JSON.parse(payload), { status: 'ok' })
  } finally {
    await mock.close()
  }
})

test('OpenCLI probe rejects a missing or invalid bearer token', async () => {
  const mock = await startMock(TOKEN)
  try {
    const invalidHeaders = [
      {},
      { Authorization: 'Bearer wrong-token' },
      { Authorization: `Basic ${TOKEN}` },
      { Authorization: TOKEN },
    ]
    for (const headers of invalidHeaders) {
      const { status, payload } = await mock.request('GET', '/api/resources/dates', undefined, headers)
      assert.equal(status, 401)
      assert.deepEqual(JSON.parse(payload), { error: 'unauthorized' })
    }
  } finally {
    await mock.close()
  }
})

test('configured OpenCLI mock serves only the authenticated read-only probe', async () => {
  const mock = await startMock(TOKEN)
  try {
    const auth = { Authorization: `Bearer ${TOKEN}` }
    const probe = await mock.request('GET', '/api/resources/dates', undefined, auth)
    assert.equal(probe.status, 200)
    assert.equal(probe.headers.get('content-type'), 'application/json')
    assert.deepEqual(JSON.parse(probe.payload), { status: 200, code: 'OK', success: true, data: [] })
    assert.equal((await mock.request('POST', '/api/resources/dates', undefined, auth)).status, 404)
    assert.equal((await mock.request('POST', '/api/opencli/execute', undefined, auth)).status, 404)
  } finally {
    await mock.close()
  }
})

test('without a configured token the OpenCLI probe falls through to ordinary routing', async () => {
  const mock = await startMock()
  try {
    const probe = await mock.request('GET', '/api/resources/dates', undefined, { Authorization: `Bearer ${TOKEN}` })
    assert.equal(probe.status, 404)
    assert.equal(JSON.parse(probe.payload).error, 'no mock route')
  } finally {
    await mock.close()
  }
})

test('test intent: route with bodyIncludes takes precedence over built-in chat completions stub', async () => {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-mock-routes-'))
  const routesPath = path.join(directory, 'routes.json')
  writeFileSync(
    routesPath,
    JSON.stringify({
      routes: [
        {
          method: 'POST',
          path: '/v1/chat/completions',
          bodyIncludes: '"role":"tool"',
          headers: { 'Content-Type': 'text/event-stream', 'X-Trace': 'tool', 'content-Length': '1' },
          body: 'data: {"custom":"tool-result-response"}\n\ndata: [DONE]\n\n',
        },
        {
          method: 'POST',
          path: '/v1/chat/completions',
          bodyIncludes: 'call-tool-trigger',
          headers: { 'Content-Type': 'text/event-stream' },
          body: 'data: {"custom":"tool-call-response"}\n\ndata: [DONE]\n\n',
        },
      ],
    }),
  )
  const server = await buildServer(routesPath, { host: '127.0.0.1', port: 0 })
  const base = `http://127.0.0.1:${server.address().port}`
  try {
    // 1. Matches first route with tool result
    let res = await fetch(`${base}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ messages: [{ role: 'tool', content: 'ok' }] }),
    })
    assert.equal(res.status, 200)
    assert.equal(res.headers.get('content-type'), 'text/event-stream')
    assert.equal(res.headers.get('x-trace'), 'tool')
    assert.equal(res.headers.get('content-length'), null)
    let body = await res.text()
    assert.equal(body, 'data: {"custom":"tool-result-response"}\n\ndata: [DONE]\n\n')

    // 2. Matches second route with call-tool-trigger
    res = await fetch(`${base}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ messages: [{ role: 'user', content: 'please call-tool-trigger now' }] }),
    })
    assert.equal(res.status, 200)
    body = await res.text()
    assert.ok(body.includes('"custom":"tool-call-response"'))

    // 3. Fallback to built-in stub when neither route matches
    res = await fetch(`${base}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ messages: [{ role: 'user', content: 'hello regular' }] }),
    })
    assert.equal(res.status, 200)
    body = await res.text()
    assert.ok(body.includes('offline acceptance stub response.'))
  } finally {
    server.closeAllConnections()
    await new Promise((resolve) => server.close(resolve))
    rmSync(directory, { recursive: true, force: true })
  }
})
