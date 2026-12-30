import { rmSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import path from 'node:path'

import { TINY_PNG } from '../lib/fixtures.mjs'
import {
  canonicalUuid,
  createChatSpaceSession,
  deleteChatSpaceSession,
  getThreadSnapshot,
  listEnvironments,
  requireReadImageResource,
  submitTurn,
  waitForQuiescentAllowingTool,
  waitForQuiescentThread,
} from '../lib/harness.mjs'
import { assert, cid, expectHttpError, listResults } from '../lib/http.mjs'
import { uploadPng } from '../lib/image-attachment.mjs'
import { cleanupMockCatalog, provisionMockCatalog, requireReadyEnvironment, sseFrame } from '../lib/mock-catalog.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

registerCase({
  id: 'session.attachment_unknown_file',
  level: 'L1',
  title: '上传 Blob ID 不是文件访问凭据',
  docs: '无 Daemon：上传 PNG 至 READY；使用 blobId 作为 fileToken 验证三个读取入口均返回 400，使用未签发的 UUID 验证均返回 404。',
  async run(ctx) {
    const upload = await uploadPng(ctx)
    await expectFileError(ctx.call.bind(ctx), upload.blobId, { status: 400, code: 'validation' })
    await expectFileError(ctx.call.bind(ctx), cid(), { status: 404, code: 'not_found' })
  },
})

registerCase({
  id: 'session.attachment_sign_and_stream',
  level: 'L1',
  requires: ['tools'],
  title: '会话附件文件凭据、下载签名与同源流',
  docs: '通过 READY Environment 创建带首条 ATTACHMENT 的 ChatSpace 会话，从持久用户消息读取 fileToken，验证下载签名、预览签名和同源流；非成员无法读取 Thread，匿名持有令牌也不能读取文件。仅使用未配置的 seed Provider。',
  async run(ctx) {
    const environment = (await listEnvironments(ctx)).find((candidate) => candidate.status === 'READY')
    assert(environment, 'session attachment requires a READY Environment')
    assert(
      typeof environment.homeDirectory === 'string' && environment.homeDirectory.startsWith('/'),
      'READY Environment must expose an absolute homeDirectory for cwd validation',
    )
    const agents = listResults((await ctx.call('GET', '/api/platform/agents')).json)
    const agent = agents.find((candidate) => candidate.name === 'default-assistant' && candidate.driver === 'builtin')
    const models = listResults((await ctx.call('GET', '/api/platform/models')).json)
    const model = models.find((candidate) => candidate.id === agent?.defaultModelId && candidate.type === 'MODEL')
    const providers = listResults((await ctx.call('GET', '/api/platform/providers')).json)
    const provider = providers.find((candidate) => candidate.name === model?.providerName)
    assert(provider?.credential?.configured === false && !provider.baseUrl,
      'session attachment requires an unconfigured seed Provider')

    const spaceId = await ctx.createSpace(`e2e-attachment-${cid().slice(0, 8)}`)
    const placement = { environmentId: environment.id, cwd: environment.homeDirectory, agentId: agent.id }
    const upload = await uploadPng(ctx)
    let held
    let primaryError
    try {
      held = await createChatSpaceSession(ctx, spaceId, {
        ...placement,
        idempotencyKey: cid(),
        title: 'Image attachment',
        contents: [{ type: 'TEXT', text: 'Image attachment.' }, { type: 'ATTACHMENT', uploadId: upload.id }],
      })
      await waitForQuiescentThread(ctx, held.threadId)
      const { entries } = await getThreadSnapshot(ctx, held.threadId)
      const image = entries.map((entry) => entry.payload?.message)
        .filter((message) => message?.role === 'USER')
        .flatMap((message) => message.contents)
        .find((content) => content?.type === 'resource')
      const fileToken = canonicalUuid(image?.fileToken, 'uploaded PNG fileToken')
      await assertFilePngAccess(ctx, fileToken, 'uploaded PNG')
      const other = await ctx.createUser()
      await expectHttpError(() => other.call('GET', `/api/harness/threads/${held.threadId}`), {
        status: 404, code: 'not_found',
      })
      await expectFileError(ctx.callAnonymous, fileToken, { status: 401, code: 'unauthorized', reason: 'NOT_AUTHENTICATED' })
    } catch (error) {
      primaryError = error
    } finally {
      if (held) {
        try {
          await deleteChatSpaceSession(ctx, spaceId, held.sessionId)
        } catch (error) {
          primaryError ??= error
        }
      }
    }
    if (primaryError) throw primaryError
  },
})

registerCase({
  id: 'session.attachment_image_model_input',
  level: 'L1',
  requires: ['host-mock', 'tools'],
  title: '无工具 Agent 首轮直接收到用户上传的图片',
  docs: '上传 TINY_PNG 并作为 ATTACHMENT 发送，验证本机 OpenAI mock 的第一条请求包含原图字节。',
  async run(ctx) {
    const environment = await requireReadyEnvironment(ctx)
    const upload = await uploadPng(ctx)
    const marker = `attachment-${cid().slice(0, 8)}`
    const mock = new ImageMock({ marker, finalText: 'Image received.' })
    const catalog = {}
    const cleanup = {}
    let primaryError
    try {
      await provisionMockCatalog(ctx, catalog, mock, {
        name: marker,
        systemPrompt: 'Confirm receipt of the image.',
        tools: [],
        abilities: { inputModalities: ['TEXT', 'IMAGE'] },
      })
      cleanup.spaceId = await ctx.createSpace(`e2e-${marker}`)
      const session = await createChatSpaceSession(ctx, cleanup.spaceId, {
        environmentId: environment.id,
        cwd: environment.homeDirectory,
        agentId: catalog.agent.id,
        idempotencyKey: cid(),
        title: 'Uploaded image',
      })
      cleanup.sessionId = session.sessionId
      cleanup.threadId = session.threadId
      await submitImageTurn(ctx, session.threadId, catalog.agent.id, [
        { type: 'TEXT', text: marker }, { type: 'ATTACHMENT', uploadId: upload.id },
      ])
      await waitForQuiescentThread(ctx, session.threadId)
      assertModelPng(mock.requests[0])
    } catch (error) {
      primaryError = error
    } finally {
      const cleanupError = await cleanupMockCatalog(ctx, catalog, cleanup)
      primaryError ??= cleanupError
    }
    if (primaryError) throw primaryError
  },
})

registerCase({
  id: 'session.tool_read_image_sign_and_stream',
  level: 'L1',
  requires: ['host-mock', 'tools'],
  title: '模型 read 工具读图后的文件凭据、下载签名、预览签名与同源流',
  docs: '把 TINY_PNG 写入 DAEMON_ENV_ROOT，用本机 OpenAI SSE mock（声明 IMAGE 输入）触发一次 read，按需批准 WAITING_APPROVAL 后从工具结果取得 fileToken；验证后续模型请求包含原图字节、下载签名逐字节一致、预览签名返回 WebP、同源流返回 PNG，且匿名持有令牌返回 401、未签发令牌返回 404。',
  async run(ctx) {
    const envRoot = process.env.DAEMON_ENV_ROOT
    assert(envRoot, 'DAEMON_ENV_ROOT must be exported by scripts/dev/verify/e2e/lib.sh')
    const resolvedEnvRoot = path.resolve(envRoot)
    const suffix = cid().slice(0, 8)
    const fixturePath = path.resolve(resolvedEnvRoot, `e2e-attachment-${suffix}.png`)
    assert(path.isAbsolute(fixturePath), `fixture path must be absolute: ${fixturePath}`)

    const marker = `SESSION-ATTACHMENT-${suffix}`
    const finalText = `E2E_SESSION_ATTACHMENT_READ ${suffix}`
    const mock = new ImageMock({ marker, filePath: fixturePath, finalText })
    const catalog = {}
    let spaceId = null
    let held = null
    let threadId = null
    let primaryError = null

    try {
      writeFileSync(fixturePath, TINY_PNG)
      const environment = (await listEnvironments(ctx)).find(
        (candidate) =>
          candidate.status === 'READY' && (!ctx.daemonEnv || candidate.name === ctx.daemonEnv),
      )
      assert(environment, 'session tool read image requires a READY Environment')

      await provisionMockCatalog(ctx, catalog, mock, {
        name: `attachment-${suffix}`,
        systemPrompt: 'Read the requested image file with the read tool, then confirm.',
        tools: ['read'],
        outputLimit: 256,
        abilities: { inputModalities: ['TEXT', 'IMAGE'] },
      })

      spaceId = await ctx.createSpace(`e2e-read-image-${suffix}`)
      const placement = {
        environmentId: environment.id,
        cwd: resolvedEnvRoot,
        agentId: catalog.agent.id,
      }
      held = await createChatSpaceSession(ctx, spaceId, {
        ...placement,
        idempotencyKey: cid(),
        title: 'Tool read image',
        contents: null,
      })
      threadId = String(held.threadId)
      await submitImageTurn(ctx, threadId, catalog.agent.id, [{ type: 'TEXT', text: marker }])

      const finalThread = await waitForQuiescentAllowingTool(ctx, threadId, 'read', {
        timeoutMs: 60_000,
        intervalMs: 200,
      })
      assert(finalThread.status === 'IDLE', JSON.stringify(finalThread))

      const snapshot = await getThreadSnapshot(ctx, threadId)
      const entries = snapshot.entries || []
      assert(
        !entries.some((entry) => String(entry?.entryType || '').toUpperCase() === 'ASSISTANT_ERROR'),
        `unexpected ASSISTANT_ERROR during image read: ${JSON.stringify(entries)}`,
      )
      const { fileToken } = requireReadImageResource(entries)
      assertModelPng(mock.requests[1], 'call_1')
      await assertFilePngAccess(ctx, fileToken, 'read PNG')
      await expectFileError(ctx.callAnonymous, fileToken, { status: 401, code: 'unauthorized', reason: 'NOT_AUTHENTICATED' })
      await expectFileError(ctx.call.bind(ctx), cid(), { status: 404, code: 'not_found' })
    } catch (error) {
      primaryError = error
    } finally {
      try {
        rmSync(fixturePath, { force: true })
      } catch (error) {
        primaryError ??= error
      }
      const cleanupError = await cleanupMockCatalog(ctx, catalog, {
        spaceId,
        sessionId: held?.sessionId,
        threadId,
      })
      primaryError ??= cleanupError
    }
    if (primaryError != null) throw primaryError
  },
})

async function submitImageTurn(ctx, threadId, agentId, contents) {
  const { thread } = await getThreadSnapshot(ctx, threadId)
  await submitTurn(ctx, threadId, {
    idempotencyKey: cid(), expectedHeadEntryId: thread.headEntryId, agentId, contents,
  })
}

export function assertModelPng(request, toolCallId) {
  assert(request?.outcome === 'final', 'expected image model request')
  const { messages } = request.body
  const after = toolCallId
    ? messages.findIndex((message) => message.role === 'tool' && message.tool_call_id === toolCallId)
    : -1
  if (toolCallId) assert(after >= 0, 'missing read tool result in model request')
  const url = `data:image/png;base64,${TINY_PNG.toString('base64')}`
  assert(messages.slice(after + 1).some(({ role, content }) =>
    role === 'user' && Array.isArray(content)
      && content.some((part) => part.type === 'image_url' && part.image_url?.url === url),
  ), 'expected TINY_PNG image_url in model request')
}

function filePath(fileToken, operation = null) {
  return `/api/harness/files${operation ? `/${operation}` : ''}?fileToken=${encodeURIComponent(fileToken)}`
}

async function assertFilePngAccess(ctx, fileToken, sourceLabel) {
  for (const operation of ['download-url', 'preview-url']) {
    const { json: signed } = await ctx.call('POST', filePath(fileToken, operation))
    assert(
      signed.method === 'GET' && /^https?:\/\//.test(signed.url) && signed.headers,
      `invalid ${operation} signing response`,
    )
    const response = await fetch(signed.url, {
      headers: signed.headers,
      signal: AbortSignal.timeout(15_000),
    })
    assert(response.ok, `signed ${operation} returned HTTP ${response.status}`)
    const bytes = Buffer.from(await response.arrayBuffer())
    if (operation === 'download-url') {
      assert(bytes.equals(TINY_PNG), `signed download differs from ${sourceLabel}`)
    } else {
      assert(
        response.headers.get('content-type')?.startsWith('image/')
          && bytes.toString('latin1', 0, 4) === 'RIFF'
          && bytes.toString('latin1', 8, 12) === 'WEBP',
        'signed preview did not return a WebP image',
      )
    }
  }
  const stream = await ctx.call('GET', filePath(fileToken))
  assert(
    stream.status === 200
      && stream.headers.get('content-type') === 'image/png'
      && stream.text.startsWith('\uFFFDPNG'),
    'same-origin stream did not return the PNG',
  )
}

async function expectFileError(call, fileToken, problem) {
  for (const operation of ['download-url', 'preview-url']) {
    await expectHttpError(() => call('POST', filePath(fileToken, operation)), problem)
  }
  await expectHttpError(() => call('GET', filePath(fileToken)), problem)
}

/** 仅指定文件路径时，首轮返回一次 read 工具调用。 */
class ImageMock {
  constructor({ marker, filePath, finalText }) {
    this.marker = marker
    this.filePath = filePath
    this.finalText = finalText
    this.requests = []
    this.sockets = new Set()
    this.server = createServer((request, response) => {
      void this.handle(request, response)
    })
    this.server.on('connection', (socket) => {
      this.sockets.add(socket)
      socket.once('close', () => this.sockets.delete(socket))
    })
    this.listening = false
    this.base = null
    this.toolCallSent = false
  }

  async start() {
    await new Promise((resolve, reject) => {
      this.server.once('error', reject)
      this.server.listen(0, '127.0.0.1', () => {
        this.server.removeListener('error', reject)
        resolve()
      })
    })
    const address = this.server.address()
    assert(address && typeof address === 'object', 'mock server did not bind an address')
    this.base = `http://127.0.0.1:${address.port}`
    this.listening = true
  }

  baseUrl(suffix = '') {
    assert(this.base, 'mock server is not started')
    return `${this.base}${suffix}`
  }

  async handle(request, response) {
    if (request.method !== 'POST' || request.url !== '/v1/chat/completions') {
      response.writeHead(request.method === 'POST' ? 404 : 405, { Connection: 'close' })
      response.end()
      return
    }
    const body = JSON.parse(await readRequestBody(request))
    const messages = JSON.stringify(body.messages || [])
    const record = { index: this.requests.length + 1, body, outcome: null }
    this.requests.push(record)
    if (!messages.includes(this.marker)) {
      record.outcome = 'unexpected-request'
      response.writeHead(400, { 'Content-Type': 'application/json' })
      response.end(JSON.stringify({ error: { message: 'expected E2E marker in messages' } }))
      return
    }
    if (this.filePath && !this.toolCallSent) {
      this.toolCallSent = true
      record.outcome = 'tool-call'
      this.sendToolCall(response, body, record.index)
      return
    }
    record.outcome = 'final'
    this.sendText(response, body, this.finalText, record.index)
  }

  sendToolCall(response, body, requestIndex) {
    response.writeHead(200, {
      'Content-Type': 'text/event-stream',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive',
    })
    response.write(
      sseFrame({
        id: `e2e-read-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [
          {
            index: 0,
            delta: {
              role: 'assistant',
              tool_calls: [
                {
                  index: 0,
                  id: `call_${requestIndex}`,
                  type: 'function',
                  function: {
                    name: 'read',
                    arguments: JSON.stringify({ path: this.filePath }),
                  },
                },
              ],
            },
            finish_reason: null,
          },
        ],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-read-final-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-read-usage-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        usage: {
          prompt_tokens: 10,
          completion_tokens: 5,
          total_tokens: 15,
        },
      }),
    )
    response.end('data: [DONE]\n\n')
  }

  sendText(response, body, text, requestIndex) {
    response.writeHead(200, {
      'Content-Type': 'text/event-stream',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive',
    })
    response.write(
      sseFrame({
        id: `e2e-read-done-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: { role: 'assistant', content: text }, finish_reason: null }],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-read-done-final-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: {}, finish_reason: 'stop' }],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-read-done-usage-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        usage: {
          prompt_tokens: 10,
          completion_tokens: 5,
          total_tokens: 15,
        },
      }),
    )
    response.end('data: [DONE]\n\n')
  }

  async close() {
    for (const socket of this.sockets) socket.destroy()
    this.sockets.clear()
    if (!this.listening) return
    await new Promise((resolve, reject) => {
      this.server.close((error) => (error ? reject(error) : resolve()))
    })
    this.listening = false
  }
}

async function readRequestBody(request) {
  const chunks = []
  for await (const chunk of request) chunks.push(chunk)
  return Buffer.concat(chunks).toString('utf8')
}
