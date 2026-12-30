#!/usr/bin/env node
/** Small exact-route HTTP mock used by the isolated offline test stack. */

import { readFileSync } from 'node:fs'
import { createServer } from 'node:http'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { parseArgs } from 'node:util'

// Deterministic OpenAI Chat Completions stub: the offline smoke agent
// (default-assistant -> stub/acceptance-stub, created through the Catalog API) resolves to this endpoint through
// the Compose network alias (http://stub.local:8080/v1).
const CHAT_COMPLETIONS_STUB_TEXT = 'This is a deterministic offline acceptance stub response.'
const CHAT_COMPLETIONS_ID = 'chatcmpl-acceptance-stub-1'
const CHAT_COMPLETIONS_CREATED = 1700000000

/** A request or route configuration is invalid; reported to the client as a 500. */
class ValueError extends Error {}

export function loadRoutes(routesPath) {
  const document = JSON.parse(readFileSync(routesPath, 'utf8'))
  const routes = document.routes
  if (!Array.isArray(routes)) {
    throw new ValueError("routes.json must contain a 'routes' array")
  }
  for (const route of routes) {
    if (route === null || typeof route !== 'object' || Array.isArray(route)) {
      throw new ValueError('each route must be an object')
    }
    if (typeof route.method !== 'string' || typeof route.path !== 'string') {
      throw new ValueError("each route requires string 'method' and 'path'")
    }
    if (!route.path.startsWith('/')) {
      throw new ValueError("route paths must start with '/'")
    }
    if ('bodyIncludes' in route && typeof route.bodyIncludes !== 'string') {
      throw new ValueError("route 'bodyIncludes' must be a string")
    }
  }
  return routes
}

/** OpenAI Chat Completions SSE `data:` event for one streamed chunk. */
function chatCompletionsChunk(model, delta, finishReason, usage = null) {
  const chunk = {
    id: CHAT_COMPLETIONS_ID,
    object: 'chat.completion.chunk',
    created: CHAT_COMPLETIONS_CREATED,
    model,
    choices: [{ index: 0, delta, finish_reason: finishReason }],
  }
  if (usage !== null) {
    chunk.usage = usage
  }
  return `data: ${JSON.stringify(chunk)}\n\n`
}

/**
 * Deterministic OpenAI Chat Completions SSE body: role delta, content deltas, stop chunk, then the
 * `[DONE]` sentinel. Content chunks are derived from CHAT_COMPLETIONS_STUB_TEXT (4 words per chunk,
 * space-delimited). The terminal chunk carries complete usage, which the stream accumulator requires
 * before it accepts a successful completion.
 */
function chatCompletionsSse(model) {
  const words = CHAT_COMPLETIONS_STUB_TEXT.split(/\s+/)
  const pieces = []
  for (let index = 0; index < words.length; index += 4) {
    pieces.push(words.slice(index, index + 4).join(' '))
  }
  const contentDeltas = [
    ...pieces.slice(0, -1).map((piece) => ({ content: `${piece} ` })),
    { content: pieces.at(-1) },
  ]
  return [
    chatCompletionsChunk(model, { role: 'assistant', content: '' }, null),
    ...contentDeltas.map((delta) => chatCompletionsChunk(model, delta, null)),
    chatCompletionsChunk(model, {}, 'stop', {
      prompt_tokens: 1,
      completion_tokens: words.length,
      total_tokens: words.length + 1,
    }),
    'data: [DONE]\n\n',
  ].join('')
}

function readBody(request) {
  return new Promise((resolve, reject) => {
    const chunks = []
    request.on('data', (chunk) => chunks.push(chunk))
    request.on('end', () => resolve(Buffer.concat(chunks)))
    request.on('error', reject)
  })
}

class Mock {
  constructor(routesPath, opencliBearerToken) {
    this.routesPath = routesPath
    this.opencliBearerToken = opencliBearerToken
  }

  sendBytes(response, request, status, headers, body) {
    response.writeHead(status, { ...headers, 'Content-Length': body.length })
    response.end(request.method === 'HEAD' ? undefined : body)
  }

  sendJson(response, request, status, document) {
    this.sendBytes(response, request, status, { 'Content-Type': 'application/json' }, Buffer.from(JSON.stringify(document)))
  }

  /** Stream a body without Content-Length: the connection closes afterwards, so clients read until EOF. */
  sendSse(response, request, status, body, headers = {}) {
    response.setHeader('Content-Type', 'text/event-stream')
    response.setHeader('Cache-Control', 'no-cache')
    for (const [name, value] of Object.entries(headers)) {
      if (!['connection', 'content-length', 'transfer-encoding'].includes(name.toLowerCase())) {
        response.setHeader(name, value)
      }
    }
    response.writeHead(status, { Connection: 'close' })
    response.end(request.method === 'HEAD' ? undefined : body)
  }

  /** Built-in OpenAI Chat Completions stub: deterministic SSE stream for langchain4j's OpenAI streaming client. */
  handleChatCompletions(request, response, requestPath, body) {
    if (request.method !== 'POST' || requestPath !== '/v1/chat/completions') {
      return false
    }
    const document = body.length > 0 ? JSON.parse(body.toString('utf8')) : {}
    if (document === null || typeof document !== 'object' || Array.isArray(document)) {
      throw new ValueError('chat completions request must be a JSON object')
    }
    const model = typeof document.model === 'string' && document.model ? document.model : 'acceptance-stub'
    this.sendSse(response, request, 200, chatCompletionsSse(model))
    return true
  }

  async handle(request, response) {
    const requestPath = request.url.split(/[?#]/)[0]
    const body = await readBody(request)

    if (requestPath === '/health') {
      this.sendJson(response, request, 200, { status: 'ok' })
      return
    }

    let routes
    try {
      routes = loadRoutes(this.routesPath)
    } catch (error) {
      this.sendJson(response, request, 500, { error: `invalid route configuration: ${error.message}` })
      return
    }

    const bodyText = body.toString('utf8')
    const route = routes.find((candidate) => {
      if (candidate.method.toUpperCase() !== request.method || candidate.path !== requestPath) {
        return false
      }
      if (typeof candidate.bodyIncludes === 'string' && !bodyText.includes(candidate.bodyIncludes)) {
        return false
      }
      return true
    })

    if (route !== undefined) {
      const status = Number.parseInt(route.status ?? 200, 10)
      let headers = route.headers ?? {}
      if (headers === null || typeof headers !== 'object' || Array.isArray(headers)) {
        this.sendJson(response, request, 500, { error: 'route headers must be an object' })
        return
      }

      let routeBody
      if ('json' in route) {
        routeBody = Buffer.from(JSON.stringify(route.json))
        headers = { 'Content-Type': 'application/json', ...headers }
      } else {
        const bodyValue = route.body ?? ''
        if (typeof bodyValue !== 'string') {
          this.sendJson(response, request, 500, { error: 'route body must be a string' })
          return
        }
        routeBody = Buffer.from(bodyValue)
      }

      const contentType =
        Object.entries(headers).find(([k]) => k.toLowerCase() === 'content-type')?.[1] || ''
      if (typeof contentType === 'string' && contentType.startsWith('text/event-stream')) {
        this.sendSse(response, request, status, routeBody, headers)
      } else {
        this.sendBytes(response, request, status, headers, routeBody)
      }
      return
    }

    try {
      if (this.handleChatCompletions(request, response, requestPath, body)) {
        return
      }
    } catch (error) {
      this.sendJson(response, request, 500, { error: `chat completions mock failed: ${error.message}` })
      return
    }

    if (this.opencliBearerToken && request.method === 'GET' && requestPath === '/api/resources/dates') {
      if (request.headers.authorization !== `Bearer ${this.opencliBearerToken}`) {
        this.sendJson(response, request, 401, { error: 'unauthorized' })
      } else {
        this.sendJson(response, request, 200, { status: 200, code: 'OK', success: true, data: [] })
      }
      return
    }

    this.sendJson(response, request, 404, { error: 'no mock route', method: request.method, path: requestPath })
  }
}

/**
 * Create and start a configured mock server; tests pass port 0 for an ephemeral port.
 * Resolves once the server is listening.
 */
export async function buildServer(
  routesPath,
  { host = '0.0.0.0', port = 8080, opencliBearerToken } = {},
) {
  loadRoutes(routesPath)
  const mock = new Mock(routesPath, opencliBearerToken)
  const server = createServer((request, response) => {
    mock.handle(request, response).catch((error) => {
      response.destroy(error)
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(port, host, resolve)
  })
  return server
}

async function main() {
  const { values } = parseArgs({
    options: {
      routes: { type: 'string' },
      'opencli-bearer-token': { type: 'string' },
    },
  })
  if (!values.routes) {
    process.stderr.write('error: the following arguments are required: --routes\n')
    process.exit(2)
  }
  await buildServer(values.routes, { opencliBearerToken: values['opencli-bearer-token'] })
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  await main()
}
