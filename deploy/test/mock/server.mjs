#!/usr/bin/env node
/** Small exact-route HTTP mock used by the isolated Canvas test stack. */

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

const EXECUTION_PATH = /^\/api\/executions\/([A-Za-z0-9-]+)$/
const EXECUTION_CANCEL_PATH = /^\/api\/executions\/([A-Za-z0-9-]+)\/cancel$/

/** 与本仓库适配器一致的 OpenCLI 命令声明：只接受真实 CLI 的连字符选项。 */
const OPENCLI_FAKE_COMMANDS = new Map([
  [
    'chatgpt-agent/ask',
    {
      options: ['session', 'timeout', 'file', 'op'],
      requiredOptions: [],
      positionals: ['prompt'],
      requiredPositionals: 1,
    },
  ],
  [
    'jimeng-agent/video',
    {
      options: [
        'workspace',
        'image',
        'video',
        'audio',
        'prompt',
        'duration',
        'ratio',
        'model-version',
        'retry',
        'submit',
        'asset-id',
        'max-credits',
      ],
      requiredOptions: ['workspace', 'ratio', 'model-version'],
      positionals: [],
      requiredPositionals: 0,
    },
  ],
  [
    'jimeng-agent/status',
    {
      options: ['workspace', 'search-key', 'download', 'type', 'limit', 'max-pages', 'op'],
      requiredOptions: ['workspace', 'search-key'],
      positionals: [],
      requiredPositionals: 0,
    },
  ],
])

/** Parse argv against the declared hyphenated command contract; reject undeclared options before any execution exists. */
function parseOpenCliArgv(argv) {
  if (!Array.isArray(argv) || argv.length < 2) {
    throw new ValueError('argv must start with <site> <command>')
  }
  const [site, name] = argv
  if (typeof site !== 'string' || site.length === 0 || typeof name !== 'string' || name.length === 0) {
    throw new ValueError('argv site and command must not be blank')
  }
  const key = `${site}/${name}`
  const command = OPENCLI_FAKE_COMMANDS.get(key)
  if (command === undefined) {
    throw new ValueError(`unsupported OpenCLI command: ${key}`)
  }
  const options = new Map()
  const positionals = []
  let cursor = 2
  while (cursor < argv.length) {
    const token = argv[cursor]
    if (typeof token !== 'string' || token.length === 0) {
      throw new ValueError(`argv token at position ${cursor} must be a non-empty string`)
    }
    if (token === '--') {
      throw new ValueError('literal -- separator is not supported')
    }
    if (token.startsWith('--')) {
      const equals = token.indexOf('=')
      const optionName = equals > 0 ? token.slice(2, equals) : token.slice(2)
      if (!command.options.includes(optionName)) {
        throw new ValueError(`undeclared OpenCLI option: --${optionName}`)
      }
      let value
      if (equals > 0) {
        value = token.slice(equals + 1)
        cursor += 1
      } else {
        if (cursor + 1 >= argv.length) {
          throw new ValueError(`OpenCLI option requires a value: --${optionName}`)
        }
        value = argv[cursor + 1]
        cursor += 2
      }
      if (typeof value !== 'string' || value.length === 0) {
        throw new ValueError(`OpenCLI option value must be a non-empty string: --${optionName}`)
      }
      options.set(optionName, value)
      continue
    }
    if (token.startsWith('-')) {
      throw new ValueError(`undeclared OpenCLI option: ${token}`)
    }
    positionals.push(token)
    cursor += 1
  }
  if (positionals.length > command.positionals.length) {
    throw new ValueError(`unexpected positional argument for ${key}`)
  }
  if (positionals.length < command.requiredPositionals) {
    throw new ValueError(`missing required positional argument for ${key}`)
  }
  for (const required of command.requiredOptions) {
    if (!options.has(required)) {
      throw new ValueError(`missing required OpenCLI option: --${required}`)
    }
  }
  return { key, options, positionals }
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
  constructor(routesPath, opencliFakeFixtures, opencliBearerToken) {
    this.routesPath = routesPath
    this.opencliFakeFixtures = opencliFakeFixtures
    this.opencliBearerToken = opencliBearerToken
    this.executionCounter = 0
    this.uploadCounter = 0
    this.executions = new Map()
    this.resources = new Map()
  }

  sendBytes(response, request, status, headers, body) {
    response.writeHead(status, { ...headers, 'Content-Length': body.length })
    response.end(request.method === 'HEAD' ? undefined : body)
  }

  sendJson(response, request, status, document) {
    this.sendBytes(response, request, status, { 'Content-Type': 'application/json' }, Buffer.from(JSON.stringify(document)))
  }

  /** Stream a body without Content-Length: the connection closes afterwards, so clients read until EOF. */
  sendSse(response, request, status, body) {
    response.writeHead(status, {
      'Content-Type': 'text/event-stream',
      'Cache-Control': 'no-cache',
      Connection: 'close',
    })
    response.end(request.method === 'HEAD' ? undefined : body)
  }

  result(response, request, data, status = 200, bodyStatus = status) {
    this.sendJson(response, request, status, {
      status: bodyStatus,
      code: bodyStatus === 201 ? 'CREATED' : 'OK',
      success: true,
      data,
    })
  }

  pendingExecution(id, argv, timeoutMillis) {
    return {
      id,
      instanceId: 'fake-instance',
      instanceCode: 'primary',
      commandKey: `${argv[0]}/${argv[1]}`,
      site: argv[0],
      siteSession: null,
      reuseInstance: false,
      argv,
      status: 'PENDING',
      exitCode: null,
      stdout: null,
      stdoutTruncated: false,
      stderr: null,
      stderrTruncated: false,
      errorMessage: null,
      timeoutMillis: Number.isFinite(timeoutMillis) ? timeoutMillis : 1000,
      queuedMillis: 0,
      durationMillis: 0,
      resources: null,
      queuedAt: '2026-01-01T00:00:00.000Z',
      startedAt: null,
      finishedAt: null,
    }
  }

  completedExecution(pending, stdout, resources) {
    return {
      ...pending,
      status: 'SUCCEEDED',
      exitCode: 0,
      stdout,
      stderr: '',
      durationMillis: 1,
      resources,
      startedAt: '2026-01-01T00:00:00.000Z',
      finishedAt: '2026-01-01T00:00:00.001Z',
    }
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

  isOpencliFakeRequest(request, requestPath) {
    const { method } = request
    if (method === 'POST' && (requestPath === '/api/resources/uploads' || requestPath === '/api/opencli/execute')) {
      return true
    }
    if (method === 'GET' && EXECUTION_PATH.test(requestPath)) {
      return true
    }
    if (method === 'POST' && EXECUTION_CANCEL_PATH.test(requestPath)) {
      return true
    }
    return method === 'GET' && (this.resources.has(requestPath) || requestPath.startsWith('/api/resources/fake/'))
  }

  mediaResource(executionId, fileName, mimeType, fixture) {
    const resourcePath = `/api/resources/fake/${executionId}/${fileName}`
    const media = readFileSync(path.join(this.opencliFakeFixtures, fixture))
    this.resources.set(resourcePath, [mimeType, media])
    return [
      {
        fileName,
        mimeType,
        size: media.length,
        contentUrl: `${resourcePath}?inline=true`,
        downloadUrl: resourcePath,
      },
    ]
  }

  handleOpencliFake(request, response, requestPath, body) {
    if (this.opencliFakeFixtures === null || !this.isOpencliFakeRequest(request, requestPath)) {
      return false
    }
    if ((request.headers.authorization ?? '') !== `Bearer ${this.opencliBearerToken}`) {
      this.sendJson(response, request, 401, { error: 'unauthorized' })
      return true
    }
    const { method } = request

    if (method === 'POST' && requestPath === '/api/resources/uploads') {
      const disposition = /Content-Disposition:[^\r\n]*filename="([^"]+)"/.exec(body.toString('latin1'))
      const filename = disposition ? Buffer.from(disposition[1], 'latin1').toString('utf8') : 'resource.bin'
      this.uploadCounter += 1
      this.result(
        response,
        request,
        { items: [{ resourcePath: `/resources/fake/upload-${this.uploadCounter}/${filename}` }] },
        201,
      )
      return true
    }

    if (method === 'POST' && requestPath === '/api/opencli/execute') {
      let payload
      try {
        payload = JSON.parse(body.toString('utf8'))
      } catch (error) {
        this.sendJson(response, request, 400, { error: `invalid execute body: ${error.message}` })
        return true
      }
      if (payload === null || typeof payload !== 'object' || Array.isArray(payload)) {
        this.sendJson(response, request, 400, { error: 'execute body must be a JSON object' })
        return true
      }
      let parsed
      try {
        parsed = parseOpenCliArgv(payload.argv)
      } catch (error) {
        if (error instanceof ValueError) {
          this.sendJson(response, request, 400, { error: error.message })
          return true
        }
        throw error
      }
      const { argv } = payload
      this.executionCounter += 1
      const executionId = `fake-${this.executionCounter}`
      let resources = []
      let stdout
      if (parsed.key === 'chatgpt-agent/ask') {
        resources = this.mediaResource(executionId, 'output.png', 'image/png', 'tiny.png')
        stdout = '[]'
      } else if (parsed.key === 'jimeng-agent/video') {
        const submitted = parsed.options.get('submit') === '1'
        const assetId = parsed.options.get('asset-id') ?? '0123456789abcdef'
        stdout = JSON.stringify([
          { status: submitted ? 'submitted' : 'prepared', submitted, 'asset-id': assetId },
        ])
      } else if (parsed.key === 'jimeng-agent/status') {
        resources = this.mediaResource(executionId, 'output.mp4', 'video/mp4', 'tiny.mp4')
        stdout = JSON.stringify([
          {
            status: 'ready',
            workspace: parsed.options.get('workspace'),
            'search-key': parsed.options.get('search-key'),
            downloaded: true,
          },
        ])
      }
      const pending = this.pendingExecution(executionId, argv, payload.timeoutMillis)
      this.executions.set(executionId, {
        pending,
        completed: this.completedExecution(pending, stdout, resources),
      })
      this.result(response, request, pending, 202, 200)
      return true
    }

    const executionMatch = EXECUTION_PATH.exec(requestPath)
    if (method === 'GET' && executionMatch) {
      this.respondExecution(response, request, executionMatch[1])
      return true
    }

    const cancelMatch = EXECUTION_CANCEL_PATH.exec(requestPath)
    if (method === 'POST' && cancelMatch) {
      this.respondExecution(response, request, cancelMatch[1])
      return true
    }

    if (method === 'GET' && this.resources.has(requestPath)) {
      const [mediaType, media] = this.resources.get(requestPath)
      this.sendBytes(response, request, 200, { 'Content-Type': mediaType }, media)
      return true
    }
    return false
  }

  respondExecution(response, request, executionId) {
    const entry = this.executions.get(executionId)
    if (entry === undefined) {
      this.sendJson(response, request, 404, { error: 'execution not found' })
    } else {
      this.result(response, request, entry.completed)
    }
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
        this.sendSse(response, request, status, routeBody.toString('utf8'))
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

    try {
      if (this.handleOpencliFake(request, response, requestPath, body)) {
        return
      }
    } catch (error) {
      this.sendJson(response, request, 500, { error: `opencli fake failed: ${error.message}` })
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
  opencliFakeFixtures = null,
  opencliBearerToken = 'synthetic-opencli-key',
  { host = '0.0.0.0', port = 8080 } = {},
) {
  loadRoutes(routesPath)
  const mock = new Mock(routesPath, opencliFakeFixtures, opencliBearerToken)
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
      'opencli-fake-fixtures': { type: 'string' },
      'opencli-bearer-token': { type: 'string', default: 'synthetic-opencli-key' },
    },
  })
  if (!values.routes) {
    process.stderr.write('error: the following arguments are required: --routes\n')
    process.exit(2)
  }
  await buildServer(values.routes, values['opencli-fake-fixtures'] ?? null, values['opencli-bearer-token'])
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  await main()
}
