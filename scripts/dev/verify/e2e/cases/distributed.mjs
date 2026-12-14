import { randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { assert, assertDecimalVersion, assertExactFields, captureHttpError, expectHttpError, httpJson, sleep } from '../lib/http.mjs'
import {
  assertDistributedContext,
  ENV_A_ID,
  ENV_B_ID,
  ENV_C_ID,
  queryDistributedEnvironmentOwners,
  readDistributedReadyLease,
} from '../lib/distributed.mjs'
import { distributedRtcBrowserBaseUrl, runDistributedRtcBrowserProbe } from '../lib/distributed-rtc-browser.mjs'
import { createDurationTimer } from '../lib/time.mjs'
import { baseModelConfig, daemonConfigFixture, environmentCreateBody } from '../lib/fixtures.mjs'
import {
  archiveChatSpace,
  createChatSpaceSession,
  deleteChatSpaceSession,
  submitTurn,
} from '../lib/harness.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

const ENV_C_NAME = 'distributed-c'

async function createRelaySpace(ctx) {
  const space = await ctx.call('POST', '/api/chat-spaces', { title: `relay-${randomUUID()}` })
  assert(typeof space.json?.id === 'string', 'could not create a relay ChatSpace')
  await ctx.call('PUT', `/api/chat-spaces/${encodeURIComponent(space.json.id)}/environments/${ENV_B_ID}`)
  return space.json.id
}

function assertBrowserReceipt(space, operation, expectedEnvironment) {
  const rows = execFileSync('docker', [
    'exec', '-i', 'z0-distributed-stack-postgres-1', 'psql', '-XAt', '-v', 'ON_ERROR_STOP=1',
    '-U', 'kk_studio', '-d', 'kk_studio_distributed', '-v', `space=${space}`,
    '-v', `filename=rtc-probe-${operation.operationId}.txt`,
  ], {
    input: "SELECT id, environment_id FROM storage_upload WHERE upload_kind = 'TEMP' AND chat_space_id = :'space' AND filename = :'filename';",
    encoding: 'utf8', timeout: 10_000,
  }).trim()
  assert(rows === (expectedEnvironment ? `${operation.receipt}|${expectedEnvironment}` : ''),
    `unexpected persisted Temp receipt for ${operation.role}: ${rows}`)
}

function assertGrantedBrowserUpload(operation) {
  assert(operation?.fileGrants === 1 && operation.grantResults === 1 && operation.fileOpens === 1 && operation.acceptedOpens === 1
    && operation.results === 1 && /^[0-9a-f-]{36}$/.test(operation.receipt),
  `expected one grant request/result, accepted FILE OPEN and Temp receipt: ${JSON.stringify(operation)}`)
}

function distributedAppARegistration() {
  const [instanceId, ...other] = execFileSync('docker', [
    'exec', 'z0-distributed-stack-postgres-1', 'psql', '-XAt', '-v', 'ON_ERROR_STOP=1',
    '-U', 'kk_studio', '-d', 'kk_studio_distributed', '-c',
    "SELECT instance_id FROM cluster_node WHERE internal_url = 'https://daemon-ingress:8444' AND lease_until > now();",
  ], { encoding: 'utf8', timeout: 10_000 }).trim().split('\n')
  assert(instanceId && other.length === 0, 'expected exactly one live registration for app-a')
  return instanceId
}

registerCase({
  id: 'distributed-trusted-relay',
  title: 'Browser cross-node Relay FILE upload',
  level: 'L5',
  requires: ['distributed'],
  docs: '经 App A 的 /ws/client 向当前 READY 的 Daemon B 授权并上传 FILE；强制 P2P answer 失败后由 Relay 承载，验证一次 file-grant、一次 FILE OPEN 和 Temp 回执。',
  async run(ctx) {
    assertDistributedContext(ctx)
    const a = readDistributedReadyLease(ENV_A_ID)
    const b = readDistributedReadyLease(ENV_B_ID)
    assert(a && b && a.owner !== b.owner, 'expected distinct READY owners for daemon-a and daemon-b')
    const chatSpaceId = await createRelaySpace(ctx)
    const relay = await runDistributedRtcBrowserProbe({
      baseUrl: distributedRtcBrowserBaseUrl('a'), environmentId: ENV_B_ID, chatSpaceId, mode: 'fallback',
    })
    assertGrantedBrowserUpload(relay.measured)
    assertBrowserReceipt(chatSpaceId, relay.measured, ENV_B_ID)
    assert(relay.target.daemonInstanceId === b.daemonInstanceId, 'FILE grant must use the current Daemon B instance')
    assert(relay.route === 'Relay' && relay.answerFailures === 1 && relay.records === 0,
      'failed P2P answer must carry the FILE upload over Relay without DataChannel records')
    ctx.writeArtifact('relay.json', JSON.stringify(relay, null, 2))
  },
})

registerCase({
  id: 'distributed.z0_browser_daemon_rtc',
  title: 'Chromium DataChannel and relay uploads to Daemon B',
  level: 'L5',
  requires: ['distributed'],
  docs: 'Chromium 经 App A 的 /ws/client 分别验证到 Daemon B 的直接 P2P FILE 上传、强制 answer 失败后的 Relay 上传，以及 FILE 受理后关闭浏览器事件路由的一次性失败；每个操作恰好一次 file-grant 和结果/故障，并核对 B 当前 READY 实例及 Temp 回执。',
  async run(ctx) {
    assertDistributedContext(ctx)
    const leaseA = readDistributedReadyLease(ENV_A_ID)
    const leaseB = readDistributedReadyLease(ENV_B_ID)
    assert(leaseA && leaseB && leaseA.owner !== leaseB.owner, 'expected distinct READY owners on Studio A and B')
    const chatSpaceId = await createRelaySpace(ctx)
    const baseUrl = distributedRtcBrowserBaseUrl('a')
    const direct = await runDistributedRtcBrowserProbe({
      baseUrl, environmentId: ENV_B_ID, chatSpaceId, mode: 'direct',
    })
    const fallback = await runDistributedRtcBrowserProbe({
      baseUrl, environmentId: ENV_B_ID, chatSpaceId, mode: 'fallback',
    })
    const cut = await runDistributedRtcBrowserProbe({
      baseUrl, environmentId: ENV_B_ID, chatSpaceId, mode: 'cut-after-accepted',
    })
    for (const [label, result] of [['direct', direct], ['fallback', fallback]]) {
      assertGrantedBrowserUpload(result.measured)
      assertBrowserReceipt(chatSpaceId, result.measured, ENV_B_ID)
      assert(result.target.environmentId === ENV_B_ID, `${label}: grant must target daemon-b Environment`)
      assert(result.target.daemonInstanceId === leaseB.daemonInstanceId, `${label}: grant must target B's current Daemon instance`)
      assert(result.peerGrants.length > 0, `${label}: expected a P2P signaling grant`)
    }
    assert(direct.answers === 1 && direct.answerFailures === 0, 'direct P2P answer must be accepted exactly once')
    assert(direct.records > 0 && direct.route === 'P2P', 'direct upload must send Mux records over DataChannel')
    assert(fallback.answers === 1 && fallback.answerFailures === 1, 'fallback must have exactly one forced answer failure')
    assert(fallback.records === 0 && fallback.route === 'Relay', 'failed answer must fall back to Relay without RTC records')
    assert(direct.receipt !== fallback.receipt, 'independent uploads must publish distinct receipts')
    assertGrantedBrowserUpload(direct.warmup)
    assert(cut.fileGrants === 1 && cut.measured.grantResults === 1 && cut.fileOpens === 1 && cut.measured.acceptedOpens === 1,
      'cut transfer must request one grant and open exactly one accepted FILE')
    assert(cut.results === 0 && cut.receipt === null && cut.error && cut.visibleFailure,
      'cut transfer must show an error and publish no receipt')
    assertBrowserReceipt(chatSpaceId, cut.measured, null)
    assert(cut.target.environmentId === ENV_B_ID && cut.target.daemonInstanceId === leaseB.daemonInstanceId,
      'cut transfer must target B current READY instance')
    ctx.writeArtifact('z0-browser-daemon-rtc.json', JSON.stringify({
      targetInstanceId: leaseB.daemonInstanceId,
      direct,
      fallback,
      cut,
    }, null, 2))
  },
})

registerCase({
  id: 'distributed.z0_browser_target_change',
  title: 'Chromium fresh grant after target instance change',
  level: 'L5',
  requires: ['distributed'],
  docs: 'Chromium 获得 Environment B 的授权后停在 FILE OPEN 前；由 Daemon C 接替 B，原请求收到 TARGET_CHANGED，不打开 FILE 或产生 Temp 回执；用新 operationId 和 file-grant 指向 C 的实例后上传成功。',
  async run(ctx) {
    assertDistributedContext(ctx)
    const old = readDistributedReadyLease(ENV_B_ID)
    assert(old, 'Daemon B must start READY')
    const chatSpaceId = await createRelaySpace(ctx)
    const barrier = Promise.withResolvers()
    const release = Promise.withResolvers()
    const probe = runDistributedRtcBrowserProbe({
      baseUrl: distributedRtcBrowserBaseUrl('a'), environmentId: ENV_B_ID, chatSpaceId, mode: 'target-change',
      beforeFileOpen: async target => {
        assert(target.daemonInstanceId === old.daemonInstanceId, 'initial grant must name the original B instance')
        barrier.resolve()
        await release.promise
      },
    })
    void probe.catch(error => barrier.reject(error))
    let stopped = false
    try {
      await barrier.promise
      stopped = true
      ctx.runDistributedCommand('replace-daemon-b')
      let moved
      for (let attempt = 0; attempt < 60; attempt++) {
        moved = readDistributedReadyLease(ENV_B_ID)
        if (moved && moved.daemonInstanceId !== old.daemonInstanceId) break
        await sleep(1000)
      }
      assert(moved && moved.daemonInstanceId !== old.daemonInstanceId, 'Daemon C did not become READY for Environment B')
      release.resolve()
      const result = await probe
      assert(result.fileGrants === 2, `expected one stale and one fresh file-grant, got ${result.fileGrants}`)
      assert(result.staleTargetChanged && result.stale.fileGrants === 1 && result.stale.grantResults === 1
        && result.stale.fileOpens === 0 && result.stale.receipt === null && result.stale.results === 0,
      'stale operation must fail as not started, without FILE OPEN, replay, or a receipt')
      assertGrantedBrowserUpload(result.fresh)
      assert(result.fresh.operationId !== result.stale.operationId, 'fresh upload requires a new operation ID')
      assertBrowserReceipt(chatSpaceId, result.stale, null)
      assertBrowserReceipt(chatSpaceId, result.fresh, ENV_B_ID)
      assert(result.originalTarget.daemonInstanceId === old.daemonInstanceId,
        'the original operation must retain only its stale instance target')
      assert(result.target.environmentId === ENV_B_ID && result.target.daemonInstanceId === moved.daemonInstanceId,
        'successful fresh grant must target C current instance on B')
      ctx.writeArtifact('z0-browser-target-change.json', JSON.stringify({
        oldInstanceId: old.daemonInstanceId, newInstanceId: moved.daemonInstanceId, result,
      }, null, 2))
    } finally {
      release.resolve()
      await probe.catch(() => {})
      if (stopped) ctx.runDistributedCommand('restore-daemon-b')
    }
  },
})

async function createDistributedSession(ctx, suffix, agent, message, environmentId = ENV_C_ID) {
  const spaceId = await ctx.createSpace(`e2e-dist-${suffix}`)
  const created = await createChatSpaceSession(ctx, spaceId, {
    idempotencyKey: randomUUID(),
    title: `e2e-dist-${suffix}`,
    environmentId,
    cwd: '/workspace',
    agentId: agent.id,
    contents: null,
  })
  const threadPath = `/api/harness/threads/${encodeURIComponent(created.threadId)}`
  const { json: snapshot } = await ctx.call('GET', threadPath)
  assert(snapshot?.thread?.threadId === created.threadId, `read distributed Thread: ${JSON.stringify(snapshot)}`)
  assert(typeof snapshot.thread.headEntryId === 'string', `distributed Thread has no head: ${JSON.stringify(snapshot)}`)
  const idempotencyKey = randomUUID()
  const response = await ctx.request(`${threadPath}/turns`, {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: {
      expectedHeadEntryId: snapshot.thread.headEntryId,
      agentId: agent.id,
      contents: [{ type: 'TEXT', text: message }],
    },
  })
  assert(response.status === 200, `start distributed Turn status ${response.status}: ${JSON.stringify(response.json)}`)
  const receipt = response.json
  assert(receipt?.sessionId === created.sessionId, `start distributed Turn returned wrong Session: ${JSON.stringify(receipt)}`)
  assert(receipt?.threadId === created.threadId, `start distributed Turn returned wrong Thread: ${JSON.stringify(receipt)}`)
  assert(typeof receipt?.turnId === 'string', `start distributed Turn returned no turnId: ${JSON.stringify(receipt)}`)
  const yolo = await ctx.call('PUT', `${threadPath}/yolo`, {
    turnId: receipt.turnId,
    yoloEnabled: true,
  })
  assert(yolo.status === 200, `set thread yolo status ${yolo.status}: ${JSON.stringify(yolo.json)}`)
  return { spaceId, sessionId: created.sessionId, threadId: created.threadId }
}

async function cleanupDistributedSession(ctx, session) {
  if (!session?.spaceId) return
  try {
    if (session.sessionId) {
      await deleteChatSpaceSession(ctx, session.spaceId, session.sessionId)
    }
  } catch {
    // Best-effort cleanup must not replace the case result.
  }
  await archiveChatSpace(ctx, session.spaceId).catch(() => undefined)
}

/**
 * DB 网络断开期间的 DB 权威读必须失败：具体 4xx/5xx 由应用错误映射决定，
 * 关键是绝不回退本机 websocket 返回 200。
 */
async function expectDatabaseFailClosed(fn) {
  const error = await captureHttpError(fn)
  assert(
    error.status >= 400,
    `DB loss must fail closed instead of serving the local websocket, got ${error.status}`,
  )
  return error
}

async function waitForEnvironmentReady(callNode, node, envId, maxAttempts = 60) {
  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    try {
      const res = await callNode(node, 'GET', `/api/platform/environments/${encodeURIComponent(envId)}`)
      const environment = res.json
      if (environment?.ready === true && environment?.status === 'READY') {
        return environment
      }
    } catch {
      // transient startup / reconnecting
    }
    await sleep(500)
  }
  throw new Error(`environment '${envId}' on node '${node}' did not reach READY within timeout`)
}

/**
 * 确定性地将 distributed-c 路由放到指定目标节点（缺省为 'a'）。
 * 若当前持有者为对端节点，通过优雅停止（drain）对端节点立即主动释放路由租约，
 * 引导 daemon-ingress 将 daemon-c 重连至目标节点，随后重启对端节点；
 * 全程利用产品自身优雅排空，避免异节点准入等待约 60s 路由宽限期。
 */
export async function ensureDistributedCRouteOwner(ctx, targetNode = 'a') {
  const otherNode = targetNode === 'a' ? 'b' : 'a'
  try {
    ctx.runDistributedCommand('start-app-a')
  } catch {}
  try {
    ctx.runDistributedCommand('start-app-b')
  } catch {}
  await waitForEnvironmentReady(ctx.callNode, 'a', ENV_A_ID, 60)
  await waitForEnvironmentReady(ctx.callNode, 'b', ENV_B_ID, 60)

  for (let attempt = 0; attempt < 30; attempt++) {
    const { envCOwner, statusC } = queryDistributedEnvironmentOwners()
    if (envCOwner === targetNode && statusC === 'READY') {
      return targetNode
    }
    if (envCOwner === otherNode && statusC === 'READY') {
      ctx.runDistributedCommand(`stop-app-${otherNode}`)
      await waitForEnvironmentReady(ctx.callNode, targetNode, ENV_C_ID, 60)
      ctx.runDistributedCommand(`start-app-${otherNode}`)
      await waitForEnvironmentReady(
        ctx.callNode,
        otherNode,
        otherNode === 'a' ? ENV_A_ID : ENV_B_ID,
        60,
      )
      return targetNode
    }
    await sleep(500)
  }
  return targetNode
}

registerCase({
  id: 'distributed.shared_state',
  level: 'L5',
  title: '双节点共享状态：跨节点 Environment 创建/编辑/绑定码签发 CAS/删除与 404',
  requires: ['distributed'],
  docs: '在 node A 创建临时 Environment，在 node B 读取并签发一次性 bind code（不推进 version）；再次在 node A 签发使待兑换码替换，错误 expectedVersion 返回 409；node B 以当前 version PUT 完整 note+relayOnly+daemonConfig，node A 读取共享的新 version/note/config；向同一 PUT path 携带非法 name 得 400 validation 且不写入；再跨节点删除并在两节点验证 404；finally 尽力清理，禁止将绑定码写入 artifact/log',
  async run(ctx) {
    assertDistributedContext(ctx)

    const envName = `dist-shared-${randomUUID().slice(0, 8)}`
    let createdId = null
    let latestVersion = null

    try {
      // 1. 在 node A 创建临时 Environment
      const createRes = await ctx.callNode(
        'a',
        'POST',
        '/api/platform/environments',
        environmentCreateBody(envName),
      )
      const created = createRes.json
      assert(created?.id, 'expected created environment id')
      assert(created.name === envName, `expected name ${envName}, got ${created.name}`)
      assert(!Object.hasOwn(created, 'registrationToken'), 'create response must not expose a registration token')
      assertDecimalVersion(created.version, 'created.version')
      createdId = created.id
      latestVersion = created.version

      // 2. 在 node B 读取并验证一致性（注意 registrationToken 不暴露）
      const getBRes = await ctx.callNode('b', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`)
      const fromB = getBRes.json
      assert(fromB.id === createdId, 'node B get: id mismatch')
      assert(fromB.name === envName, 'node B get: name mismatch')
      assert(fromB.version === latestVersion, 'node B get: version mismatch')
      assert(!fromB.registrationToken, 'GET must never expose registrationToken')

      // 3. Bind-code issuance is owner-scoped and deliberately does not advance the config CAS version.
      const bindCodeOnB = await ctx.callNode(
        'b',
        'POST',
        `/api/platform/environments/${encodeURIComponent(createdId)}/bind-codes`,
        { expectedVersion: latestVersion },
      )
      assert(typeof bindCodeOnB.json?.code === 'string' && bindCodeOnB.json.code.length > 0, 'node B bind-code response must include code')
      assert(bindCodeOnB.json.expiresAt != null, 'node B bind-code response must include expiresAt')
      assert(!Object.hasOwn(bindCodeOnB.json, 'registrationToken'), 'bind-code response must not expose a registration token')
      assert(bindCodeOnB.json.version === undefined, 'bind-code issuance must not return a changed card version')

      const replacementCodeOnA = await ctx.callNode(
        'a',
        'POST',
        `/api/platform/environments/${encodeURIComponent(createdId)}/bind-codes`,
        { expectedVersion: latestVersion },
      )
      assert(typeof replacementCodeOnA.json?.code === 'string' && replacementCodeOnA.json.code.length > 0, 'node A bind-code response must include code')
      assert(replacementCodeOnA.json.code !== bindCodeOnB.json.code, 'new bind code must replace the previous pending code')
      await expectHttpError(
        () => ctx.callNode(
          'a',
          'POST',
          `/api/platform/environments/${encodeURIComponent(createdId)}/bind-codes`,
          { expectedVersion: '999999' },
        ),
        { status: 409, code: 'version_conflict' },
      )

      // 4b. node B 用最新 version PUT 完整 note+relayOnly+daemonConfig，node A 必须看到共享的新配置
      const updatedNote = 'distributed edited note'
      const updatedConfig = daemonConfigFixture({ proxyUrl: 'http://127.0.0.1:7891' })
      const updateOnBRes = await ctx.callNode(
        'b',
        'PUT',
        `/api/platform/environments/${encodeURIComponent(createdId)}`,
        { expectedVersion: latestVersion, note: updatedNote, relayOnly: false, daemonConfig: updatedConfig },
      )
      const updatedOnB = updateOnBRes.json
      assert(updatedOnB.name === envName, 'node B update: name must stay immutable')
      assert(updatedOnB.note === updatedNote, 'node B update: note mismatch')
      assert(updatedOnB.relayOnly === false, 'node B update: relayOnly mismatch')
      assert(updatedOnB.version !== latestVersion, 'node B update: version must advance')
      assertDecimalVersion(updatedOnB.version, 'updatedOnB.version')
      latestVersion = updatedOnB.version

      const getAfterUpdateRes = await ctx.callNode(
        'a',
        'GET',
        `/api/platform/environments/${encodeURIComponent(createdId)}`,
      )
      const afterUpdateOnA = getAfterUpdateRes.json
      assert(afterUpdateOnA.name === envName, 'node A after update: name must stay immutable')
      assert(afterUpdateOnA.version === latestVersion, 'node A after update: version mismatch')
      assert(afterUpdateOnA.note === updatedNote, 'node A after update: note mismatch')
      assert(afterUpdateOnA.relayOnly === false, 'node A after update: relayOnly mismatch')
      assertExactFields(
        afterUpdateOnA.daemonConfig,
        ['bashExecutable', 'lsp', 'proxyUrl', 'builtinAgentsMdPaths', 'localAgent'],
        'node A after update daemonConfig',
      )
      assert(
        afterUpdateOnA.daemonConfig.bashExecutable === updatedConfig.bashExecutable,
        'node A after update: bashExecutable mismatch',
      )
      assert(
        afterUpdateOnA.daemonConfig.proxyUrl === updatedConfig.proxyUrl,
        'node A after update: proxyUrl mismatch',
      )
      assert(
        JSON.stringify(afterUpdateOnA.daemonConfig.lsp) === JSON.stringify(updatedConfig.lsp),
        'node A after update: lsp mismatch',
      )

      // 4c. PUT 不接受 name：同一 PUT path 携带真实更新 body + 非法 name 必须 400 validation 且不写入
      await expectHttpError(
        () =>
          ctx.callNode(
            'a',
            'PUT',
            `/api/platform/environments/${encodeURIComponent(createdId)}`,
            {
              expectedVersion: latestVersion,
              note: updatedNote,
              relayOnly: false,
              daemonConfig: updatedConfig,
              name: `${envName}-renamed`,
            },
          ),
        { status: 400, code: 'validation' },
      )
      const getARes = await ctx.callNode('a', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`)
      const fromA = getARes.json
      assert(fromA.name === envName, 'node A verify: name must stay immutable')
      assert(fromA.version === latestVersion, 'node A verify: version mismatch')
      assert(fromA.note === updatedNote, 'node A verify: note must stay unchanged after rejected rename')
      assert(
        fromA.daemonConfig?.proxyUrl === updatedConfig.proxyUrl,
        'node A verify: config must stay unchanged after rejected rename',
      )

      // 5. 跨节点删除（在 node B 发起）前先归档，再按权威版本删除。
      await ctx.callNode(
        'b',
        'POST',
        `/api/platform/environments/${encodeURIComponent(createdId)}/archive`,
        { expectedVersion: latestVersion },
      )
      const archivedOnB = await ctx.callNode('b', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`)
      latestVersion = archivedOnB.json.version
      await ctx.callNode(
        'b',
        'DELETE',
        `/api/platform/environments/${encodeURIComponent(createdId)}?expectedVersion=${encodeURIComponent(latestVersion)}`,
      )
      await expectHttpError(
        () => ctx.callNode('a', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`),
        { status: 404, code: 'not_found' },
      )
      await expectHttpError(
        () => ctx.callNode('b', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`),
        { status: 404, code: 'not_found' },
      )

      // 6. 记录安全 artifact（禁止写入一次性 registrationToken）
      ctx.writeArtifact(
        'shared-state-crud.json',
        JSON.stringify(
          {
            id: createdId,
            immutableName: envName,
            rotated: true,
            finalVersion: latestVersion,
            deleted: true,
          },
          null,
          2,
        ),
      )
      createdId = null
    } finally {
      // 尽力清理临时 Environment
      if (createdId) {
        try {
          const probe = await ctx.callNode('a', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`)
          const environment = probe.json
          if (environment?.version) {
            let current = environment
            if (!current.archivedAt) {
              await ctx.callNode(
                'a',
                'POST',
                `/api/platform/environments/${encodeURIComponent(createdId)}/archive`,
                { expectedVersion: current.version },
              )
              current = (await ctx.callNode('a', 'GET', `/api/platform/environments/${encodeURIComponent(createdId)}`)).json
            }
            await ctx.callNode(
              'a',
              'DELETE',
              `/api/platform/environments/${encodeURIComponent(createdId)}?expectedVersion=${encodeURIComponent(current.version)}`,
            )
          }
        } catch {
          // best-effort cleanup
        }
      }
    }
  },
})

registerCase({
  id: 'distributed.lease_routing',
  level: 'L5',
  title: '双节点租约路由：DB 权威投影跨节点一致',
  requires: ['distributed'],
  docs: '固定环境 distributed-a=33333333-3333-3333-3333-333333333333 连 app-a，distributed-b=44444444-4444-4444-4444-444444444444 连 app-b；两个 App 都投影两者 READY，且同一 Environment 在两个节点上的 id/name/version/status/ready/userName/homeDirectory/capabilities 逐项一致（路由事实来自 DB，不依赖本机 websocket），coding capability 列表包含 enabled 的 fs.read',
  async run(ctx) {
    assertDistributedContext(ctx)

    // 1. 两个 App 都必须投影两者 READY
    const environmentAOnA = await waitForEnvironmentReady(ctx.callNode, 'a', ENV_A_ID)
    const environmentBOnA = await waitForEnvironmentReady(ctx.callNode, 'a', ENV_B_ID)
    const environmentAOnB = await waitForEnvironmentReady(ctx.callNode, 'b', ENV_A_ID)
    const environmentBOnB = await waitForEnvironmentReady(ctx.callNode, 'b', ENV_B_ID)

    assert(
      environmentAOnA.ready && environmentBOnA.ready && environmentAOnB.ready && environmentBOnB.ready,
      'all four projections must be ready',
    )

    // 2. 跨节点投影必须逐字段一致：DB 是唯一路由权威，node B 读取 env A 时不得回退本机连接。
    for (const [label, fromA, fromB] of [
      ['env A', environmentAOnA, environmentAOnB],
      ['env B', environmentBOnA, environmentBOnB],
    ]) {
      assert(fromA.id === fromB.id, `${label}: id must match across nodes`)
      assert(fromA.name === fromB.name, `${label}: name must match across nodes`)
      assert(fromA.version === fromB.version, `${label}: version must match across nodes`)
      assert(
        fromA.status === fromB.status && fromA.ready === fromB.ready,
        `${label}: status/ready must match across nodes`,
      )
      // 宿主事实来自连接行保留的最近一次 READY payload：DB 是唯一路由权威，本机 socket 不参与。
      assert(
        typeof fromA.homeDirectory === 'string' && fromA.homeDirectory.length > 0,
        `${label}: homeDirectory must be projected cross-node`,
      )
      assert(
        fromA.homeDirectory === fromB.homeDirectory && fromA.userName === fromB.userName,
        `${label}: host facts must come from DB routing, not the caller's local socket`,
      )
      // live 投影的原子能力来自权威能力目录。
      const capabilityKey = (environment) =>
        (environment.capabilities || [])
          .map((capability) => `${capability.name}:${capability.enabled}`)
          .sort()
          .join(',')
      assert(
        capabilityKey(fromA) === capabilityKey(fromB),
        `${label}: capability projection must match across nodes: ${capabilityKey(fromA)} != ${capabilityKey(fromB)}`,
      )
      assert(
        (fromA.capabilities || []).some(
          (capability) => capability.name === 'fs.read' && capability.enabled === true,
        ),
        `${label}: coding capabilities must enable fs.read, got ${capabilityKey(fromA)}`,
      )
    }

    ctx.writeArtifact(
      'lease-routing.json',
      JSON.stringify(
        {
          envA: { onA: environmentAOnA, onB: environmentAOnB },
          envB: { onA: environmentBOnA, onB: environmentBOnB },
        },
        null,
        2,
      ),
    )
  },
})

registerCase({
  id: 'distributed.db_loss_fail_closed',
  level: 'L5',
  title: 'DB loss fail-closed 与有界 recovery',
  requires: ['distributed'],
  docs: '先验证 node A 投影 env A READY；通过受限白名单调 disconnect-db-a 断开 node A DB 网络；断网后 node A 的 DB 权威读路径必须失败（HTTP 4xx/5xx，而不是回退本机 websocket 返回 200）；finally 无条件 reconnect-db-a，随后有界轮询 node A 与 node B 都恢复 READY 且宿主事实（userName/homeDirectory）与断网前一致（证明 DB-authoritative route 恢复）',
  async run(ctx) {
    assertDistributedContext(ctx)
    assert(
      typeof ctx.runDistributedCommand === 'function',
      'ctx.runDistributedCommand is required for fault injection',
    )

    // 1. 先证明 node A 与 node B 都能读取 env A 的 DB 权威投影
    const preEnvironmentA = await waitForEnvironmentReady(ctx.callNode, 'a', ENV_A_ID)
    const preEnvironmentAOnB = await waitForEnvironmentReady(ctx.callNode, 'b', ENV_A_ID)
    assert(
      preEnvironmentA.homeDirectory === preEnvironmentAOnB.homeDirectory,
      `pre-check: cross-node host fact mismatch: ${JSON.stringify({
        onA: preEnvironmentA.homeDirectory,
        onB: preEnvironmentAOnB.homeDirectory,
      })}`,
    )

    // 2. 故障注入：断开 node A DB 网络，验证 node A 不会用本机 websocket 绕过 DB 返回成功
    let dbLossError = null
    let dbLossDurationMs = null
    try {
      ctx.runDistributedCommand('disconnect-db-a')

      const elapsed = createDurationTimer()
      dbLossError = await expectDatabaseFailClosed(() =>
        ctx.callNode(
          'a',
          'GET',
          `/api/platform/environments/${encodeURIComponent(ENV_A_ID)}`,
          undefined,
          10_000,
        ),
      )
      dbLossDurationMs = elapsed()
    } finally {
      // 3. finally 无条件恢复 node A DB 网络连接
      ctx.runDistributedCommand('reconnect-db-a')
    }

    // 4. 有界轮询 node A 与 node B 都恢复 DB 权威 READY 投影
    const recoveredOnA = await waitForEnvironmentReady(ctx.callNode, 'a', ENV_A_ID, 60)
    const recoveredOnB = await waitForEnvironmentReady(ctx.callNode, 'b', ENV_A_ID, 60)
    assert(recoveredOnA?.status === 'READY', 'node A failed to recover READY status')
    assert(
      recoveredOnA.homeDirectory === preEnvironmentA.homeDirectory,
      `node A homeDirectory must recover to the same DB-authoritative value: ${
        recoveredOnA.homeDirectory
      } != ${preEnvironmentA.homeDirectory}`,
    )
    assert(
      recoveredOnB.homeDirectory === preEnvironmentA.homeDirectory,
      `node B must observe the recovered route: ${recoveredOnB.homeDirectory} != ${preEnvironmentA.homeDirectory}`,
    )

    ctx.writeArtifact(
      'recovery-summary.json',
      JSON.stringify(
        {
          dbLossStatus: dbLossError?.status ?? null,
          dbLossDurationMs,
          recoveredOnA: { status: recoveredOnA.status, homeDirectory: recoveredOnA.homeDirectory },
          recoveredOnB: { status: recoveredOnB.status, homeDirectory: recoveredOnB.homeDirectory },
        },
        null,
        2,
      ),
    )
  },
})

async function getThreadSnapshotFromNode(callNode, node, threadId) {
  const { json } = await callNode(node, 'GET', `/api/harness/threads/${encodeURIComponent(threadId)}`)
  return json
}

async function updateDistributedSettings(ctx, patch, description) {
  const { json: settings } = await ctx.call('GET', '/api/platform/settings')
  const update = await ctx.call('PUT', '/api/platform/settings', {
    tool: settings.tool,
    aiRuntime: settings.aiRuntime,
    environment: settings.environment,
    backendNetwork: { ...settings.backendNetwork, ...patch.backendNetwork },
    storageMedia: settings.storageMedia,
    mux: { ...settings.mux, ...patch.mux },
    advanced: settings.advanced,
    expectedVersion: settings.version,
  })
  assert(update.status === 200, `update ${description} status ${update.status}: ${JSON.stringify(update.json)}`)
  return settings
}

async function setDistributedOutboundAllowlist(ctx, allowedPrivateDestinations) {
  const original = await updateDistributedSettings(ctx, {
    backendNetwork: { allowedPrivateDestinations },
  }, 'outbound allowlist')
  return original.backendNetwork.allowedPrivateDestinations
}

async function setupDistributedHarness(ctx, suffix, options = {}) {
  const providerRes = await ctx.callNode('a', 'POST', '/api/platform/providers', {
    name: `e2e-dist-prov-${suffix}`,
    description: 'Distributed test provider',
    providerType: 'openai',
    baseUrl: 'http://stub.local:8080/v1',
    credential: { operation: 'SET', value: `e2e-dist-${suffix}` },
    modelCallTimeoutMillis: '60000',
    modelCallIdleTimeoutMillis: '30000',
  })
  const provider = providerRes.json
  assert(provider?.name, 'provider creation failed')

  const modelRes = await ctx.callNode('a', 'POST', '/api/platform/models', {
    type: 'MODEL',
    providerName: provider.name,
    name: `e2e-dist-model-${suffix}`,
    modelId: options.modelId ?? 'gpt-4o',
    description: 'Distributed test model',
    config: baseModelConfig({
      limit: { context: 4096, output: 512 },
      abilities: { tools: true, reasoning: false, inputModalities: ['TEXT'] },
      variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
    }),
  })
  const model = modelRes.json
  assert(model?.name, 'model creation failed')

  const agentRes = await ctx.callNode('a', 'POST', '/api/platform/agents', {
    name: `e2e-dist-agent-${suffix}`,
    description: 'Distributed test agent',
    systemPrompt: options.systemPrompt ?? 'You are an agent with shell tools.',
    driver: 'builtin',
    defaultModelId: model.id,
    variant: 'default',
    tools: ['shell'],
    skills: [],
    subagentIds: [],
    launchArgs: [],
  })
  const agent = agentRes.json
  assert(agent?.id && agent?.name, 'agent creation failed')

  return { provider, model, agent }
}

registerCase({
  id: 'distributed.host_preparation_non_owner',
  level: 'L5',
  title: 'Non-owner Session creation and Builtin host preparation',
  requires: ['distributed'],
  docs: '核验 distributed-a 的 READY 租约 owner 与 cluster_node 中 app-a 的登记实例一致；从 app-b 以独立认证请求创建空 Session，再显式向 app-b 提交 Builtin turn（两个写请求均带 Idempotency-Key）；轮询并从 B、A 验证同一 Thread 持久到达 IDLE/TURN_END，最后确认 READY 租约代次未变。',
  async run(ctx) {
    assertDistributedContext(ctx)
    const leaseBefore = readDistributedReadyLease(ENV_A_ID)
    const nodeA = distributedAppARegistration()
    assert(leaseBefore?.owner === nodeA, 'distributed-a READY owner must match app-a cluster registration')
    const onB = {
      request: (path, { method = 'GET', body, timeoutMs, headers } = {}) =>
        httpJson(ctx.baseUrls.b, method, path, body, timeoutMs, headers),
    }

    const suffix = randomUUID().slice(0, 8)
    let harness = null
    let session = null
    const originalAllowlist = await setDistributedOutboundAllowlist(ctx, 'stub.local')
    try {
      harness = await setupDistributedHarness(ctx, `host-prep-${suffix}`, {
        systemPrompt: 'Answer the user briefly. Do not call tools.',
      })
      const spaceId = await ctx.createSpace(`e2e-host-preparation-${suffix}`)
      session = { spaceId }
      const { sessionId, threadId } = await createChatSpaceSession(onB, spaceId, {
        title: `e2e-host-preparation-${suffix}`,
        environmentId: ENV_A_ID,
        cwd: '/workspace',
        agentId: harness.agent.id,
        idempotencyKey: randomUUID(),
      })
      session = { spaceId, sessionId, threadId }
      const threadPath = `/api/harness/threads/${encodeURIComponent(threadId)}`
      const initial = await ctx.callNode('b', 'GET', threadPath)
      const turn = await submitTurn(onB, threadId, {
        expectedHeadEntryId: initial.json?.thread?.headEntryId,
        agentId: harness.agent.id,
        contents: [{ type: 'TEXT', text: 'Reply with the deterministic acceptance response.' }],
        idempotencyKey: randomUUID(),
      })
      assert(turn.sessionId === sessionId, 'node B returned a turn for the wrong Session')

      let closed = null
      for (let attempt = 0; attempt < 120; attempt++) {
        const snapshot = await ctx.callNode('b', 'GET', threadPath)
        assert(snapshot.status === 200, `poll Thread through node B status ${snapshot.status}`)
        const ends = (snapshot.json?.entries ?? []).filter((entry) => entry.entryType === 'TURN_END')
        if (snapshot.json?.thread?.status === 'IDLE' && ends.at(-1)?.payload?.continueModel === false) {
          closed = snapshot.json
          break
        }
        await sleep(500)
      }
      assert(closed, 'Builtin turn did not durably close on node B')
      const assistantText = (closed.entries ?? [])
        .filter((entry) => entry.entryType === 'MESSAGE' && entry.payload?.message?.role === 'ASSISTANT')
        .flatMap((entry) => entry.payload.message.contents ?? [])
        .filter((content) => content.type === 'text')
        .map((content) => content.text ?? '')
        .join('')
      assert(assistantText.includes('This is a deterministic offline acceptance stub response.'),
        `Builtin response did not come from deterministic default mock: ${assistantText}`)

      const fromA = await ctx.callNode('a', 'GET', threadPath)
      assert(fromA.status === 200, `read closed Thread through node A status ${fromA.status}`)
      assert(fromA.json?.thread?.status === 'IDLE'
        && fromA.json.thread.headEntryId === closed.thread.headEntryId,
      `node A did not observe the same durable head: ${JSON.stringify(fromA.json?.thread)}`)
      const leaseAfter = readDistributedReadyLease(ENV_A_ID)
      const nodeAAfter = distributedAppARegistration()
      assert(leaseAfter?.owner === leaseBefore.owner
        && leaseAfter.generation === leaseBefore.generation
        && leaseAfter.daemonInstanceId === leaseBefore.daemonInstanceId,
      `distributed-a READY route changed during case: before=${JSON.stringify(leaseBefore)} after=${JSON.stringify(leaseAfter)}`)
      assert(nodeAAfter === nodeA, 'app-a cluster registration changed during the case')
      ctx.writeArtifact('host-preparation-non-owner.json', JSON.stringify({
        owner: leaseBefore,
        session,
        turn,
        closedThreadStatus: closed.thread.status,
        assistantText,
      }, null, 2))
    } finally {
      try {
        await cleanupDistributedSession(ctx, session)
      } finally {
        try {
          if (harness) await cleanupDistributedHarness(ctx, harness)
        } finally {
          await setDistributedOutboundAllowlist(ctx, originalAllowlist)
        }
      }
    }
  },
})

async function cleanupDistributedHarness(ctx, { agent, model, provider }) {
  if (agent?.name) {
    for (const node of ['a', 'b']) {
      try {
        const path = `/api/platform/agents/${encodeURIComponent(agent.name)}`
        const { json: listed } = await ctx.callNode(node, 'GET', '/api/platform/agents')
        const current = listed.find((item) => item.name === agent.name)
        if (!current) break
        if (current.archived !== true) {
          await ctx.callNode(node, 'POST', `${path}/archive?expectedVersion=${encodeURIComponent(current.version)}`)
        }
        const { json: archived } = await ctx.callNode(node, 'GET', '/api/platform/agents')
        const finalAgent = archived.find((item) => item.name === agent.name)
        await ctx.callNode(node, 'DELETE', `${path}?expectedVersion=${encodeURIComponent(finalAgent.version)}`)
        break
      } catch {
        // Retry on the other node; both nodes share the same database.
      }
    }
  }
  if (model?.name) {
    try {
      await ctx.callNode(
        'a',
        'DELETE',
        `/api/platform/models/${encodeURIComponent(model.name)}?expectedVersion=${encodeURIComponent(model.version)}`,
      )
    } catch {
      try {
        await ctx.callNode(
          'b',
          'DELETE',
          `/api/platform/models/${encodeURIComponent(model.name)}?expectedVersion=${encodeURIComponent(model.version)}`,
        )
      } catch {
        // best effort
      }
    }
  }
  if (provider?.name) {
    try {
      await ctx.callNode(
        'a',
        'DELETE',
        `/api/platform/providers/${encodeURIComponent(provider.name)}?expectedVersion=${encodeURIComponent(provider.version)}`,
      )
    } catch {
      try {
        await ctx.callNode(
          'b',
          'DELETE',
          `/api/platform/providers/${encodeURIComponent(provider.name)}?expectedVersion=${encodeURIComponent(provider.version)}`,
        )
      } catch {
        // best effort
      }
    }
  }
}

function extractToolExecution(snapshot) {
  if (snapshot?.toolInvocations?.length > 0) {
    const t = snapshot.toolInvocations[0]
    return {
      id: t.id,
      status: t.status,
      result: t.result,
      attempt: t.attempt,
    }
  }
  for (let i = (snapshot?.entries?.length || 0) - 1; i >= 0; i--) {
    const entry = snapshot.entries[i]
    if (entry.entryType !== 'MESSAGE') continue
    let payload = null
    try {
      payload = entry.payload
    } catch {
      continue
    }
    if (payload?.message?.role === 'TOOL') {
      const toolResult = payload.message.contents?.find((c) => c.type === 'tool_result')
      const metadata = payload.toolResultMetadata
      const text = toolResult?.contents?.map((c) => c.text || '').join('') || ''
      return {
        id: metadata?.invocationId || toolResult?.toolCallId,
        status: metadata?.status || (toolResult?.error ? 'FAILED' : 'SUCCEEDED'),
        result: text,
        attempt: metadata?.attempt ?? 1,
      }
    }
  }
  return null
}

async function restoreDistributedStack(ctx) {
  try {
    ctx.runDistributedCommand('start-app-a')
  } catch {
    // ignore if already started
  }
  try {
    ctx.runDistributedCommand('start-app-b')
  } catch {
    // ignore if already started
  }
  await waitForEnvironmentReady(ctx.callNode, 'a', ENV_A_ID, 120)
  await waitForEnvironmentReady(ctx.callNode, 'b', ENV_B_ID, 120)
  // 确定性地将 distributed-c 路由恢复到 node a
  await ensureDistributedCRouteOwner(ctx, 'a')
}

async function runZ0CliEnvExec(ctx, leaseA, leaseB) {
  const suffix = randomUUID().slice(0, 8)
  let harness = null
  let session = null
  let allowlistCaptured = false
  let originalAllowedPrivateDestinations
  try {
    originalAllowedPrivateDestinations = await setDistributedOutboundAllowlist(ctx, 'stub.local')
    allowlistCaptured = true
    harness = await setupDistributedHarness(ctx, suffix, {
      modelId: 'kk-studio-z0-env-exec-cp',
      systemPrompt: 'For the exact Z0 trigger, call the shell tool exactly once with the configured end-to-end check command. Do not modify the command or make other tool calls.',
    })
    session = await createDistributedSession(
      ctx,
      `z0-cli-${suffix}`,
      harness.agent,
      'KK_STUDIO_Z0_DISTRIBUTED_CLI_ENV_EXEC_CP_TRIGGER: perform the real kk-cli env exec and env cp acceptance check from daemon-a to daemon-b.',
      ENV_A_ID,
    )

    let terminalSnapshot = null
    for (let attempt = 0; attempt < 120; attempt++) {
      const snapshot = await getThreadSnapshotFromNode(ctx.callNode, 'a', session.threadId)
      const turnEnds = (snapshot.entries ?? []).filter((entry) => entry.entryType === 'TURN_END')
      const latestTurnEnd = turnEnds.at(-1)
      if (snapshot.thread?.status === 'IDLE' && latestTurnEnd?.payload?.continueModel === false) {
        terminalSnapshot = snapshot
        break
      }
      await sleep(500)
    }
    assert(terminalSnapshot, 'Z0 CLI shell turn did not reach a terminal state')
    ctx.writeArtifact('terminal-snapshot.json', JSON.stringify(terminalSnapshot, null, 2))
    const settings = await ctx.call('GET', '/api/platform/settings')
    ctx.writeArtifact('outbound-policy.json', JSON.stringify({
      allowedPrivateDestinations: settings.json?.backendNetwork?.allowedPrivateDestinations,
    }, null, 2))
    const toolCalls = (terminalSnapshot.entries ?? []).flatMap((entry) =>
      entry.entryType === 'MESSAGE' && entry.payload?.message?.role === 'ASSISTANT'
        ? (entry.payload.message.contents ?? []).filter((content) => content.type === 'tool_call')
        : [],
    )
    const toolResults = (terminalSnapshot.entries ?? []).flatMap((entry) =>
      entry.entryType === 'MESSAGE' && entry.payload?.message?.role === 'TOOL'
        ? (entry.payload.message.contents ?? []).filter((content) => content.type === 'tool_result')
        : [],
    )
    assert(toolCalls.length === 1, `expected one tool call: ${JSON.stringify(toolCalls)}`)
    assert(toolResults.length === 1, `expected one tool result: ${JSON.stringify(toolResults)}`)
    const toolCall = toolCalls[0]
    assert(toolCall.toolName === 'shell', `must exercise the actual shell tool, got ${toolCall.toolName}`)
    const invocation = extractToolExecution(terminalSnapshot)
    assert(invocation, 'shell tool result is missing')
    assert(invocation.status === 'SUCCEEDED', `shell invocation failed: ${JSON.stringify(invocation)}`)
    assert(toolResults[0].toolCallId === toolCall.toolCallId, 'shell tool result belongs to a different call')
    const finalAssistantText = (terminalSnapshot.entries ?? [])
      .filter((entry) => entry.entryType === 'MESSAGE' && entry.payload?.message?.role === 'ASSISTANT')
      .flatMap((entry) => entry.payload.message.contents ?? [])
      .filter((content) => content.type === 'text')
      .map((content) => content.text ?? '')
      .join('\n')
    assert(finalAssistantText.includes('Z0 cross-node kk-cli env exec and env cp completed successfully.'),
      `mock final response was not received: ${finalAssistantText}`)
    const result = String(invocation.result ?? '')
    for (const expected of [
      'Z0_CLI_ENV_EXEC_SOURCE=',
      'Z0_CLI_ENV_EXEC_ONCE=true',
      'Z0_CLI_CP_JSON=',
      '"status":"COMPLETE"',
      'Z0_CLI_TARGET_BYTES_VERIFIED=true',
      'Z0_CLI_SOURCE_RETAINED=true',
    ]) {
      assert(result.includes(expected), `shell result missing ${expected}: ${result}`)
    }
    const summary = {
      modelId: harness.model.modelId,
      nodeOwners: { daemonA: leaseA.owner, daemonB: leaseB.owner },
      toolName: toolCall.toolName,
      status: invocation.status,
      result,
    }
    ctx.writeArtifact('z0-cli-env-exec-cp.json', JSON.stringify(summary, null, 2))
    return summary
  } finally {
    try {
      await cleanupDistributedSession(ctx, session)
    } finally {
      try {
        if (harness) await cleanupDistributedHarness(ctx, harness)
      } finally {
        if (allowlistCaptured) {
          await setDistributedOutboundAllowlist(ctx, originalAllowedPrivateDestinations)
        }
      }
    }
  }
}

registerCase({
  id: 'distributed.z0_cli_env_exec_cp',
  level: 'L5',
  title: 'Deterministic cross-node kk-cli env exec and env cp',
  requires: ['distributed'],
  docs: '真实 kk-cli 经 A、B 两台不同 READY Daemon 执行 env exec 和 env cp。免费 mock 驱动真实 shell 工具；核对命令只执行一次、复制返回 COMPLETE 回执、目标字节与源文件一致且源文件保留。不推断或断言 P2P/Relay 承载；直接与回落路径由 distributed.z0_browser_daemon_rtc 覆盖。',
  async run(ctx) {
    assertDistributedContext(ctx)
    const leaseA = readDistributedReadyLease(ENV_A_ID)
    const leaseB = readDistributedReadyLease(ENV_B_ID)
    assert(leaseA && leaseB && leaseA.owner !== leaseB.owner,
      'daemon-a and daemon-b must have distinct READY node owners')
    await runZ0CliEnvExec(ctx, leaseA, leaseB)
  },
})

registerCase({
  id: 'distributed.graceful_drain_handover',
  level: 'L5',
  title: '双节点滚动发布优雅排空与工具挂接接管',
  requires: ['distributed'],
  docs: '在 distributed-c 上运行 sleep 20 && echo handover-done；工具进入 RUNNING 后优雅停止持有节点（SIGTERM）；验证对端节点重新挂接并在 attempt=1 下交付 SUCCEEDED，全程无 UNKNOWN，unconfirmedExecutions 最终为空',
  async run(ctx) {
    assertDistributedContext(ctx)
    await ensureDistributedCRouteOwner(ctx, 'a')
    const { envCOwner } = queryDistributedEnvironmentOwners()
    const ownerNode = envCOwner || 'a'
    const takeoverNode = ownerNode === 'a' ? 'b' : 'a'

    const suffix = randomUUID().slice(0, 8)
    let harness = null
    let session = null
    let runError = null
    let originalAllowedPrivateDestinations
    let allowlistCaptured = false
    try {
      originalAllowedPrivateDestinations = await setDistributedOutboundAllowlist(ctx, 'stub.local')
      allowlistCaptured = true
      harness = await setupDistributedHarness(ctx, suffix)
      session = await createDistributedSession(
        ctx,
        `handover-${suffix}`,
        harness.agent,
        'Please run sleep 20 && echo handover-done on the environment.',
      )
      const { threadId } = session

      let toolId = null
      for (let i = 0; i < 60; i++) {
        const snap = await getThreadSnapshotFromNode(ctx.callNode, ownerNode, threadId)
        const tool = snap.toolInvocations?.[0]
        if (tool && tool.status === 'RUNNING') {
          toolId = tool.id
          break
        }
        await sleep(500)
      }
      assert(toolId, 'tool invocation did not enter RUNNING')

      // 优雅停止当前持有节点：触发排空、release claim 并让出路由租约
      ctx.runDistributedCommand(`stop-app-${ownerNode}`)

      let finalSnapshot = null
      let finalTool = null
      let sawUnknown = false
      let lastSnapshotSummary = null
      let lastReadError = null
      for (let i = 0; i < 90; i++) {
        try {
          const snap = await getThreadSnapshotFromNode(ctx.callNode, takeoverNode, threadId)
          const tool = extractToolExecution(snap)
          lastSnapshotSummary = {
            threadStatus: snap.thread?.status,
            executionControl: snap.thread?.executionControl,
            toolInvocations: snap.toolInvocations,
            tool,
            unconfirmedExecutions: snap.unconfirmedExecutions,
          }
          lastReadError = null
          if (tool?.status === 'UNKNOWN' || snap.toolInvocations?.some((t) => t.status === 'UNKNOWN')) {
            sawUnknown = true
          }
          if (snap.thread.status === 'IDLE' && tool?.status === 'SUCCEEDED') {
            finalSnapshot = snap
            finalTool = tool
            break
          }
        } catch (error) {
          lastReadError = error.message
          // 对端节点可能正在处理重连与状态同步
        }
        await sleep(1000)
      }

      if (!finalSnapshot) {
        ctx.writeArtifact('handover-last-snapshot.json', JSON.stringify({ lastSnapshotSummary, lastReadError }, null, 2))
      }
      assert(finalSnapshot, `thread did not reach quiescence on takeover node ${takeoverNode}: ${JSON.stringify({ lastSnapshotSummary, lastReadError })}`)
      assert(!sawUnknown, 'must not observe UNKNOWN during graceful drain handover')

      assert(finalTool?.status === 'SUCCEEDED', `expected tool status SUCCEEDED, got ${finalTool?.status}`)
      assert(
        JSON.stringify(finalTool?.result).includes('handover-done'),
        `expected result to contain handover-done: ${JSON.stringify(finalTool?.result)}`,
      )
      assert(finalTool?.attempt === 1, `expected attempt 1, got ${finalTool?.attempt}`)
      assert(
        Array.isArray(finalSnapshot.unconfirmedExecutions) && finalSnapshot.unconfirmedExecutions.length === 0,
        `expected unconfirmedExecutions to be empty, got: ${JSON.stringify(finalSnapshot.unconfirmedExecutions)}`,
      )

      ctx.writeArtifact(
        'graceful-drain-handover.json',
        JSON.stringify(
          {
            toolInvocation: finalTool,
            unconfirmedExecutions: finalSnapshot.unconfirmedExecutions,
            threadStatus: finalSnapshot.thread.status,
          },
          null,
          2,
        ),
      )
    } catch (err) {
      runError = err
      console.error('[graceful_drain_handover] Inner error:', err)
      throw err
    } finally {
      try {
        await restoreDistributedStack(ctx)
      } catch (restoreErr) {
        if (runError) {
          console.error(
            '[graceful_drain_handover] Suppressing restore error because of inner error:',
            restoreErr,
          )
          throw runError
        }
        throw restoreErr
      } finally {
        await cleanupDistributedSession(ctx, session)
        if (harness) await cleanupDistributedHarness(ctx, harness)
        if (allowlistCaptured) {
          await setDistributedOutboundAllowlist(ctx, originalAllowedPrivateDestinations)
        }
      }
    }
  },
})

registerCase({
  id: 'distributed.crash_failover',
  level: 'L5',
  title: '双节点崩溃故障接管与租约超时恢复',
  requires: ['distributed'],
  docs: '在 distributed-c 上运行 sleep 20 && echo handover-done；工具进入 RUNNING 后强杀持有节点（SIGKILL）；验证租约超时后对端节点接管并交付 SUCCEEDED，被杀节点的 TOOL 退出事实保持未确认留在 unconfirmedExecutions 中',
  async run(ctx) {
    assertDistributedContext(ctx)
    await ensureDistributedCRouteOwner(ctx, 'a')
    const { envCOwner } = queryDistributedEnvironmentOwners()
    const ownerNode = envCOwner || 'a'
    const takeoverNode = ownerNode === 'a' ? 'b' : 'a'

    const suffix = randomUUID().slice(0, 8)
    let harness = null
    let session = null
    let runError = null
    let originalAllowedPrivateDestinations
    let allowlistCaptured = false
    try {
      originalAllowedPrivateDestinations = await setDistributedOutboundAllowlist(ctx, 'stub.local')
      allowlistCaptured = true
      harness = await setupDistributedHarness(ctx, suffix)
      session = await createDistributedSession(
        ctx,
        `crash-${suffix}`,
        harness.agent,
        'Please run sleep 20 && echo handover-done on the environment.',
      )
      const { threadId } = session

      let ownerExecutionId = null
      for (let i = 0; i < 60; i++) {
        const snap = await getThreadSnapshotFromNode(ctx.callNode, ownerNode, threadId)
        const tool = snap.toolInvocations?.[0]
        const ownerExit = snap.unconfirmedExecutions.find((exit) =>
          exit.kind === 'TOOL' && exit.turnId != null && exit.turnId === snap.activeTurnId,
        )
        if (tool?.status === 'RUNNING' && tool.attempt === 1 && ownerExit) {
          ownerExecutionId = ownerExit.executionId
          break
        }
        await sleep(500)
      }
      assert(ownerExecutionId, 'missing first RUNNING attempt and its TOOL execution summary')

      // 强杀当前持有节点（不排空，不释放租约与 Work）
      // 崩溃接管用例受 Environment 路由断线宽限期约束（被杀节点的路由未主动释放，
      // 必须等待约 60s 的 lease/grace 超时结束后，接管节点才能在 DB 层面成功抢占 acquire 租约并接管）；
      // 加上工具自身 sleep 20s 及调度接管收尾，等待上限设置为 150s 以留足安全裕度，
      // 绝不为了加速而修改产品租约与宽限期配置。
      ctx.runDistributedCommand(`kill-app-${ownerNode}`)

      let finalSnapshot = null
      let finalTool = null
      for (let i = 0; i < 150; i++) {
        try {
          const snap = await getThreadSnapshotFromNode(ctx.callNode, takeoverNode, threadId)
          const tool = extractToolExecution(snap)
          // 接管节点在租约过期后重新挂接，并在同一 attempt=1 下交付 SUCCEEDED 结果
          if (tool && tool.status === 'SUCCEEDED' && JSON.stringify(tool.result).includes('handover-done')) {
            finalSnapshot = snap
            finalTool = tool
            break
          }
        } catch {
          // 等待租约过期与接管
        }
        await sleep(1000)
      }

      assert(finalSnapshot, `node ${takeoverNode} did not deliver tool result after crash failover`)

      assert(finalTool?.status === 'SUCCEEDED', `expected tool status SUCCEEDED, got ${finalTool?.status}`)
      assert(
        JSON.stringify(finalTool?.result).includes('handover-done'),
        `expected result to contain handover-done: ${JSON.stringify(finalTool?.result)}`,
      )

      // 【退出事实模型预期（Exit Fact Model Invariant）】：
      // 崩溃节点被 SIGKILL 终止，无真实退出凭据，故被杀节点的 TOOL 代次严格保持 UNCONFIRMED；
      // 根据 ThreadSnapshot 的四态投影，未确认代次且无活跃本地流程时状态为 EXIT_PENDING，不虚构收敛为 IDLE。
      const unconfirmed = finalSnapshot.unconfirmedExecutions || []
      assert(
        unconfirmed.some((e) => e.kind === 'TOOL' && e.executionId === ownerExecutionId),
        `expected unconfirmedExecutions to retain killed node TOOL fact: ${JSON.stringify(unconfirmed)}`,
      )
      assert(
        finalSnapshot.thread.status === 'EXIT_PENDING',
        `expected thread to remain EXIT_PENDING while unconfirmed facts exist, got ${finalSnapshot.thread.status}`,
      )

      ctx.writeArtifact(
        'crash-failover.json',
        JSON.stringify(
          {
            toolInvocation: finalTool,
            unconfirmedExecutions: finalSnapshot.unconfirmedExecutions,
            threadStatus: finalSnapshot.thread.status,
          },
          null,
          2,
        ),
      )
    } catch (err) {
      runError = err
      console.error('[crash_failover] Inner error:', err)
      throw err
    } finally {
      try {
        await restoreDistributedStack(ctx)
      } catch (restoreErr) {
        if (runError) {
          console.error(
            '[crash_failover] Suppressing restore error because of inner error:',
            restoreErr,
          )
          throw runError
        }
        throw restoreErr
      } finally {
        await cleanupDistributedSession(ctx, session)
        if (harness) await cleanupDistributedHarness(ctx, harness)
        if (allowlistCaptured) {
          await setDistributedOutboundAllowlist(ctx, originalAllowedPrivateDestinations)
        }
      }
    }
  },
})

registerCase({
  id: 'distributed.daemon_restart_unknown',
  level: 'L5',
  title: '双节点远端 Daemon 重启崩溃恢复收敛为 UNKNOWN',
  requires: ['distributed'],
  docs: '在 distributed-c 上运行 sleep 20 && echo handover-done；确认 TOOL 与 REMOTE 退出事实均已登记且 REMOTE 未确认后，SIGKILL 并重启 daemon-c（丢失内存 journal）；验证 RECOVER_NOT_FOUND 使工具收敛为 UNKNOWN，REMOTE 事实保持 UNCONFIRMED 且 Thread 为 EXIT_PENDING',
  async run(ctx) {
    assertDistributedContext(ctx)
    await ensureDistributedCRouteOwner(ctx, 'a')
    const { envCOwner } = queryDistributedEnvironmentOwners()
    const ownerNode = envCOwner || 'a'

    const suffix = randomUUID().slice(0, 8)
    let harness = null
    let session = null
    let runError = null
    let originalAllowedPrivateDestinations
    let allowlistCaptured = false
    try {
      originalAllowedPrivateDestinations = await setDistributedOutboundAllowlist(ctx, 'stub.local')
      allowlistCaptured = true
      harness = await setupDistributedHarness(ctx, suffix)
      session = await createDistributedSession(
        ctx,
        `restart-${suffix}`,
        harness.agent,
        'Please run sleep 20 && echo handover-done on the environment.',
      )
      const { threadId } = session

      let toolId = null
      let remoteExecutionId = null
      for (let i = 0; i < 60; i++) {
        const snap = await getThreadSnapshotFromNode(ctx.callNode, ownerNode, threadId)
        const tool = snap.toolInvocations?.[0]
        const exits = snap.unconfirmedExecutions || []
        const remote = exits.find((exit) => exit.kind === 'REMOTE')
        if (tool && tool.status === 'RUNNING' && remote) {
          toolId = tool.id
          remoteExecutionId = remote.executionId
          break
        }
        await sleep(500)
      }
      assert(toolId, 'tool invocation did not enter RUNNING')
      assert(remoteExecutionId, 'remote execution was not registered before daemon crash')

      // SIGKILL daemon-c so it cannot report an execution exit before its in-memory journal is lost.
      // 等待上限与准入时间依据：
      // 1. 同节点重连（daemon-ingress 首选 app-a，即原 owner 节点）：
      //    原节点命中 environment_connection.owner_node_id = excluded.owner_node_id，
      //    无需等待 60s 路由断开宽限期，在 1 秒内即可完成准入（日志核实：18:28:01 被 app-a 准入）。
      // 2. 跨节点重连（若发生网络漂移由 app-b 接管）：
      //    非原 owner 节点必须等待 60s 宽限期（lease_until 到期）才能抢占路由并准入。
      // 因此轮询上限设置为 90s，足以覆盖同节点快速恢复（~1-5s）及跨节点宽限期超时（~60-70s）。
      ctx.runDistributedCommand('crash-restart-daemon-c')

      let finalSnapshot = null
      let finalTool = null
      for (let i = 0; i < 90; i++) {
        try {
          const snap = await getThreadSnapshotFromNode(ctx.callNode, ownerNode, threadId)
          const tool = extractToolExecution(snap)
          if (tool?.status === 'UNKNOWN' && (snap.toolInvocations?.length || 0) === 0) {
            finalSnapshot = snap
            finalTool = tool
            break
          }
        } catch {
          // waiting for recovery failure
        }
        await sleep(1000)
      }

      assert(finalSnapshot, 'thread did not converge with UNKNOWN tool status after daemon restart')
      assert(finalTool?.status === 'UNKNOWN', `expected tool status UNKNOWN, got ${finalTool?.status}`)

      // 【退出事实模型预期（Exit Fact Model Invariant）】：
      // Daemon 重启导致内存 journal 丢失，RECOVER 遇 NOT_FOUND，根据 X5 设计 §5 规则，远端代次严格保持 UNCONFIRMED（证据不足）。
      // ThreadActivityEvaluator 在未确认代次存在时投影为 EXIT_PENDING，直到显式 abandon 才解除阻塞。
      const unconfirmed = finalSnapshot.unconfirmedExecutions || []
      assert(
        unconfirmed.some((e) => e.kind === 'REMOTE' && e.executionId === remoteExecutionId),
        `expected unconfirmedExecutions to retain restarted daemon REMOTE fact: ${JSON.stringify(unconfirmed)}`,
      )
      assert(
        finalSnapshot.thread.status === 'EXIT_PENDING',
        `expected thread to remain EXIT_PENDING while unconfirmed facts exist, got ${finalSnapshot.thread.status}`,
      )

      ctx.writeArtifact(
        'daemon-restart-unknown.json',
        JSON.stringify(
          {
            toolInvocation: finalTool,
            unconfirmedExecutions: finalSnapshot.unconfirmedExecutions,
            threadStatus: finalSnapshot.thread.status,
          },
          null,
          2,
        ),
      )
    } catch (err) {
      runError = err
      console.error('[daemon_restart_unknown] Inner error:', err)
      throw err
    } finally {
      try {
        await restoreDistributedStack(ctx)
      } catch (restoreErr) {
        if (runError) {
          console.error(
            '[daemon_restart_unknown] Suppressing restore error because of inner error:',
            restoreErr,
          )
          throw runError
        }
        throw restoreErr
      } finally {
        await cleanupDistributedSession(ctx, session)
        if (harness) await cleanupDistributedHarness(ctx, harness)
        if (allowlistCaptured) {
          await setDistributedOutboundAllowlist(ctx, originalAllowedPrivateDestinations)
        }
      }
    }
  },
})
