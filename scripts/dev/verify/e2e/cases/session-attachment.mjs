import { assert, cid, expectHttpError, listResults } from '../lib/http.mjs'
import { createChatSpaceSession, deleteChatSpaceSession, listEnvironments } from '../lib/harness.mjs'
import { TINY_PNG, uploadPng } from '../lib/image-attachment.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

registerCase({
  id: 'session.attachment_missing_session',
  level: 'L1',
  title: '私有 Blob 不因上传成功而可从不存在的会话访问',
  docs: '无 Daemon：上传 PNG 至 READY，使用真实 blobId 和未分配的 sessionId 请求下载签名、预览签名及同源流，均返回 404 not_found。',
  async run(ctx) {
    const upload = await uploadPng(ctx)
    const session = `/api/harness/sessions/${cid()}`
    await expectAttachmentNotFound(ctx, session, upload.blobId)
  },
})

registerCase({
  id: 'session.attachment_sign_and_stream',
  level: 'L1',
  requires: ['tools'],
  title: '会话附件持有关系、下载签名与同源流',
  docs: '通过 READY Environment 创建带首条 ATTACHMENT 的 ChatSpace 会话；验证下载签名、预览签名和同源流读取，无持有关系或非空间成员访问时三个入口均返回 404。仅使用未配置的 seed Provider。',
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
    let unrelated
    try {
      held = await createChatSpaceSession(ctx, spaceId, {
        ...placement,
        idempotencyKey: cid(),
        title: 'Image attachment',
        contents: [{ type: 'TEXT', text: 'Image attachment.' }, { type: 'ATTACHMENT', uploadId: upload.id }],
      })
      const session = `/api/harness/sessions/${held.sessionId}`
      for (const operation of ['download-url', 'preview-url']) {
        const { json: signed } = await ctx.call('POST', `${session}/blobs/${upload.blobId}/${operation}`)
        assert(signed.method === 'GET' && /^https?:\/\//.test(signed.url) && signed.headers, `invalid ${operation} signing response`)
        const response = await fetch(signed.url, { headers: signed.headers, signal: AbortSignal.timeout(15_000) })
        assert(response.ok, `signed ${operation} returned HTTP ${response.status}`)
        const bytes = Buffer.from(await response.arrayBuffer())
        if (operation === 'download-url') assert(bytes.equals(TINY_PNG), 'signed download differs from uploaded PNG')
        else assert(
          response.headers.get('content-type')?.startsWith('image/')
            && bytes.toString('latin1', 0, 4) === 'RIFF' && bytes.toString('latin1', 8, 12) === 'WEBP',
          'signed preview did not return a WebP image',
        )
      }
      const stream = await ctx.call('GET', `${session}/resources/${upload.blobId}`)
      assert(stream.status === 200 && stream.headers.get('content-type') === 'image/png' && stream.text.startsWith('\uFFFDPNG'),
        'same-origin stream did not return the PNG')

      await expectAttachmentNotFound(await ctx.createUser(), session, upload.blobId)
      unrelated = await createChatSpaceSession(ctx, spaceId, {
        ...placement, idempotencyKey: cid(), title: 'No attachment',
      })
      await expectAttachmentNotFound(ctx, `/api/harness/sessions/${unrelated.sessionId}`, upload.blobId)
    } finally {
      if (unrelated) await deleteChatSpaceSession(ctx, spaceId, unrelated.sessionId)
      if (held) await deleteChatSpaceSession(ctx, spaceId, held.sessionId)
    }
  },
})

async function expectAttachmentNotFound(ctx, session, blobId) {
  for (const operation of ['download-url', 'preview-url']) {
    await expectHttpError(() => ctx.call('POST', `${session}/blobs/${blobId}/${operation}`),
      { status: 404, code: 'not_found' })
  }
  await expectHttpError(() => ctx.call('GET', `${session}/resources/${blobId}`),
    { status: 404, code: 'not_found' })
}
