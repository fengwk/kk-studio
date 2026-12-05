import { randomUUID } from 'node:crypto'

import { assert, assertExactFields, expectHttpError, listResults } from '../lib/http.mjs'
import { archiveWorkspaceSpace, createEmptyWorkspace, createWorkspaceSession, setWorkspaceMembership } from '../lib/harness.mjs'
import { uploadPng } from '../lib/image-attachment.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

export const workspaceCases = []
const registerCase = createCaseAdder(workspaceCases)

function key() {
  return randomUUID()
}

async function request(ctx, method, path, body, headers = {}) {
  return ctx.request(path, {
    method,
    ...(body === undefined ? {} : { body }),
    ...(Object.keys(headers).length === 0 ? {} : { headers }),
  })
}

async function json(ctx, method, path, body, headers = {}) {
  const response = await request(ctx, method, path, body, headers)
  assert(response.status >= 200 && response.status < 300,
    `${method} ${path}: expected success, got ${response.status}: ${response.text}`)
  return response.json
}

async function createCanvas(ctx, spaceId, title) {
  const tree = await json(ctx, 'GET', `/api/workspaces/${spaceId}/tree`)
  const folderId = tree.folders?.[0]?.id
  assert(folderId, `space ${spaceId} has no root folder: ${JSON.stringify(tree)}`)
  const idempotencyKey = key()
  const created = await json(ctx, 'POST', `/api/workspaces/${spaceId}/canvases`, {
    folderId,
    title,
    expectedTreeVersion: tree.treeVersion,
  }, { 'Idempotency-Key': idempotencyKey })
  assert(created.kind === 'CANVAS' && UUID.test(created.id), JSON.stringify(created))
  return created.id
}

async function createSession(ctx, spaceId, folderId, text) {
  return createWorkspaceSession(ctx, spaceId, {
    idempotencyKey: key(),
    folderId,
    message: [{ type: 'TEXT', text }],
  })
}

function openSpaceSocket(ctx) {
  const socket = ctx.openWebSocket('/ws/client')
  const frames = []
  socket.addEventListener('message', (event) => {
    try {
      frames.push(JSON.parse(String(event.data)))
    } catch {
      // Ignore non-JSON WebSocket frames.
    }
  })
  return { socket, frames }
}

async function waitForFrame(frames, predicate, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const index = frames.findIndex(predicate)
    if (index >= 0) return frames.splice(index, 1)[0]
    await new Promise((resolve) => setTimeout(resolve, 20))
  }
  throw new Error(`timed out waiting for WebSocket frame; received ${JSON.stringify(frames)}`)
}

async function waitForSocketOpen(socket) {
  if (socket.readyState === WebSocket.OPEN) return
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('WebSocket open timeout')), 5000)
    socket.addEventListener('open', () => { clearTimeout(timeout); resolve() }, { once: true })
    socket.addEventListener('error', () => { clearTimeout(timeout); reject(new Error('WebSocket connection failed')) }, { once: true })
  })
}

registerCase({
  id: 'workspace.schedule_immediate_run_paging',
  level: 'L1',
  title: '定时任务创建、立即运行与执行记录分页',
  docs: '使用默认 L1 offline/default-assistant 配置创建禁用的 ONCE 定时任务，连续立即运行六次；由另一名成员执行，验证首次提交、未收敛时跳过，并按服务端最新优先顺序核对 5+1 条记录及实际请求人',
  async run(ctx) {
    const spaceId = await ctx.createSpace(`e2e-schedule-${key().slice(0, 8)}`)
    const tree = await json(ctx, 'GET', `/api/workspaces/${spaceId}/tree`)
    const folderId = tree.folders?.[0]?.id
    assert(folderId, `space ${spaceId} has no root folder: ${JSON.stringify(tree)}`)

    const schedule = await json(ctx, 'POST', `/api/workspaces/${spaceId}/schedules`, {
      title: `e2e schedule ${key().slice(0, 8)}`,
      message: 'Reply with exactly: scheduled integration output',
      enabled: false,
      trigger: { type: 'ONCE', localDate: '2099-01-01', time: '12:00' },
      timeZone: 'UTC',
      target: { type: 'NEW_SESSION', folderId, agentName: 'default-assistant' },
    }, { 'Idempotency-Key': key() })
    assert(UUID.test(schedule.id), JSON.stringify(schedule))
    assert(schedule.enabled === false && schedule.runAsUserId === ctx.user.id, JSON.stringify(schedule))
    assert(schedule.trigger?.type === 'ONCE'
      && schedule.trigger.localDate === '2099-01-01'
      && schedule.trigger.time === '12:00', JSON.stringify(schedule.trigger))
    assert(schedule.target?.type === 'NEW_SESSION'
      && schedule.target.folderId === folderId
      && schedule.target.agentName === 'default-assistant', JSON.stringify(schedule.target))
    const listed = await json(ctx, 'GET', `/api/workspaces/${spaceId}/schedules`)
    assert(Array.isArray(listed) && listed.some((item) => item.id === schedule.id), JSON.stringify(listed))

    const runner = await ctx.createUser()
    await setWorkspaceMembership(ctx, spaceId, runner.user.id, true)
    const expectedRuns = []
    for (let index = 0; index < 6; index++) {
      const run = await json(runner, 'POST', `/api/workspaces/${spaceId}/schedules/${schedule.id}/runs`, undefined,
        { 'Idempotency-Key': key() })
      assert(UUID.test(run.id) && run.actorUserId === runner.user.id, JSON.stringify(run))
      if (index === 0) {
        assert(run.result === 'SUBMITTED', JSON.stringify(run))
      } else if (run.result === 'SKIPPED') {
        assert(run.reason === 'EXECUTION_NOT_SETTLED', JSON.stringify(run))
      } else {
        assert(run.result === 'SUBMITTED', JSON.stringify(run))
      }
      if (run.result === 'SUBMITTED') {
        assert(UUID.test(run.thread?.id) && UUID.test(run.thread?.sessionId), JSON.stringify(run.thread))
      } else {
        assert(run.thread == null, JSON.stringify(run.thread))
      }
      expectedRuns.push(run)
      // Keep the server's timestamp order unambiguous between manual runs.
      await new Promise((resolve) => setTimeout(resolve, 20))
    }

    const expectedIds = expectedRuns
      .toSorted((a, b) => b.scheduledAt - a.scheduledAt || b.id.localeCompare(a.id))
      .map((run) => run.id)
    const firstPage = await json(ctx, 'GET', `/api/workspaces/${spaceId}/schedules/${schedule.id}/runs`)
    assert(firstPage.items.length === 5, JSON.stringify(firstPage))
    assert(firstPage.olderCursor, JSON.stringify(firstPage))
    assert(firstPage.items.map((run) => run.id).join(',') === expectedIds.slice(0, 5).join(','),
      `newest-page IDs/order differ from manual run responses: ${JSON.stringify(firstPage.items.map((run) => run.id))}`)

    const olderPage = await json(ctx, 'GET',
      `/api/workspaces/${spaceId}/schedules/${schedule.id}/runs?before=${encodeURIComponent(firstPage.olderCursor)}`)
    assert(olderPage.items.length === 1, JSON.stringify(olderPage))
    assert(olderPage.olderCursor == null, JSON.stringify(olderPage))
    assert([...firstPage.items, ...olderPage.items].every((run) => run.actorUserId === runner.user.id),
      'paged runs must retain the requesting member as actor')
    assert(olderPage.items[0].id === expectedIds[5],
      `older-page ID differs from manual run responses: ${JSON.stringify(olderPage.items[0])}`)
    const repeatedFirstPage = await json(ctx, 'GET', `/api/workspaces/${spaceId}/schedules/${schedule.id}/runs`)
    assert(JSON.stringify(repeatedFirstPage) === JSON.stringify(firstPage), 'schedule page changed during read-only pagination')
    const afterRuns = await json(ctx, 'GET', `/api/workspaces/${spaceId}/schedules`)
    assert(afterRuns.find((item) => item.id === schedule.id)?.runAsUserId === ctx.user.id,
      'manual runs must not change the automatic execution account')
  },
})

registerCase({
  id: 'workspace.two_user_resource_isolation',
  level: 'L1',
  title: '双用户工作区资源、交互与实时订阅隔离',
  docs: '两个普通用户各自可访问自己的会话、画布及附件；跨用户访问资源、交互根或为附件签名返回 404，workspace 订阅被拒绝；无 ID 的 workspaces 订阅只接收与当前用户相关的分配、改名和归档提示，不含空间标识。',
  async run(ctx) {
    const first = await ctx.createUser()
    const second = await ctx.createUser()
    const firstSpace = await first.createSpace(`e2e-owner-a-${key().slice(0, 8)}`)
    const secondSpace = await second.createSpace(`e2e-owner-b-${key().slice(0, 8)}`)
    const firstTree = await json(first, 'GET', `/api/workspaces/${firstSpace}/tree`)
    const secondTree = await json(second, 'GET', `/api/workspaces/${secondSpace}/tree`)
    const upload = await uploadPng(first)
    const firstSession = await createWorkspaceSession(first, firstSpace, {
      idempotencyKey: key(),
      folderId: firstTree.folders[0].id,
      message: [{ type: 'TEXT', text: 'Owner A attachment.' }, { type: 'ATTACHMENT', uploadId: upload.id }],
    })
    const secondSession = await createSession(second, secondSpace, secondTree.folders[0].id, `owner-b-${key()}`)
    const firstCanvas = await createCanvas(first, firstSpace, 'owner-a canvas')
    const secondCanvas = await createCanvas(second, secondSpace, 'owner-b canvas')

    for (const [owner, spaceId, session, canvasId] of [
      [first, firstSpace, firstSession, firstCanvas],
      [second, secondSpace, secondSession, secondCanvas],
    ]) {
      const ownThread = await json(owner, 'GET', `/api/harness/threads/${session.threadId}`)
      assert(ownThread.thread?.threadId === session.threadId, JSON.stringify(ownThread))
      const ownCanvas = await json(owner, 'GET', `/api/canvas/canvases/${canvasId}`)
      assert(ownCanvas.document?.id === canvasId, JSON.stringify(ownCanvas))
      const ownInteractions = await json(owner, 'GET', `/api/harness/interactions?rootThreadId=${session.threadId}`)
      assert(Array.isArray(ownInteractions.items), JSON.stringify(ownInteractions))
      const ownTree = await json(owner, 'GET', `/api/workspaces/${spaceId}/tree`)
      assert(ownTree, 'owner could not read own space tree')
    }

    for (const [other, session, canvasId, spaceId] of [
      [second, firstSession, firstCanvas, firstSpace],
      [first, secondSession, secondCanvas, secondSpace],
    ]) {
      for (const [path, label] of [
        [`/api/harness/threads/${session.threadId}`, 'session thread'],
        [`/api/canvas/canvases/${canvasId}`, 'canvas'],
        [`/api/harness/interactions?rootThreadId=${session.threadId}`, 'interaction root'],
        [`/api/workspaces/${spaceId}/tree`, 'workspace tree'],
      ]) {
        const reason = label === 'workspace tree' ? 'WORKSPACE_NOT_FOUND' : 'RESOURCE_NOT_FOUND'
        await expectHttpError(() => other.call('GET', path), { status: 404, code: 'not_found', reason })
      }
    }

    const canvasUpload = await uploadPng(first)
    await json(first, 'POST', `/api/canvas/canvases/${firstCanvas}/commands`, {
      idempotencyKey: key(),
      commands: [{
        type: 'CREATE_NODE', nodeId: key(), name: 'Owner A attachment',
        transform: { x: 0, y: 0, width: 100, height: 100 },
        resources: [{ type: 'BLOB', name: 'tiny.png', uploadId: canvasUpload.id }],
      }],
    })
    for (const [holder, blobId] of [
      [`/api/harness/sessions/${firstSession.sessionId}`, upload.blobId],
      [`/api/canvas/canvases/${firstCanvas}`, canvasUpload.blobId],
    ]) {
      for (const operation of ['download-url', 'preview-url']) {
        const path = `${holder}/blobs/${blobId}/${operation}`
        const signed = await json(first, 'POST', path)
        assert(signed.method === 'GET' && signed.url, `owner could not sign ${operation}`)
        await expectHttpError(() => second.call('POST', path), {
          status: 404, code: 'not_found', reason: 'RESOURCE_NOT_FOUND',
        })
      }
    }

    const { socket: ownSocket, frames: ownFrames } = openSpaceSocket(first)
    const { socket: peerSocket, frames: peerFrames } = openSpaceSocket(second)
    try {
      await Promise.all([waitForSocketOpen(ownSocket), waitForSocketOpen(peerSocket)])
      ownSocket.send(JSON.stringify({ type: 'subscribe', resource: { kind: 'workspace', id: firstSpace } }))
      const ack = await waitForFrame(ownFrames, (frame) => frame?.type === 'subscribed'
        && frame?.resource?.kind === 'workspace' && frame?.resource?.id === firstSpace)
      assert(Object.keys(ack).sort().join(',') === 'cursor,resource,type'
        && Object.keys(ack.resource).sort().join(',') === 'id,kind'
        && ack.cursor === '0', JSON.stringify(ack))

      for (const [socket, frames] of [[ownSocket, ownFrames], [peerSocket, peerFrames]]) {
        socket.send(JSON.stringify({ type: 'subscribe', resource: { kind: 'workspaces' } }))
        const collectionAck = await waitForFrame(frames, (frame) => frame?.type === 'subscribed'
          && frame?.resource?.kind === 'workspaces')
        assert(Object.keys(collectionAck).sort().join(',') === 'cursor,resource,type'
          && Object.keys(collectionAck.resource).sort().join(',') === 'kind'
          && collectionAck.cursor === '0', JSON.stringify(collectionAck))
      }

      const assertCollectionInvalidation = async () => {
        const event = await waitForFrame(ownFrames, (frame) => frame?.type === 'event'
          && frame?.resource?.kind === 'workspaces')
        assert(Object.keys(event).sort().join(',') === 'data,name,resource,type'
          && Object.keys(event.resource).sort().join(',') === 'kind'
          && event.name === 'changed'
          && Object.keys(event.data).sort().join(',') === 'change'
          && event.data.change === 'workspaces', JSON.stringify(event))
        await new Promise((resolve) => setTimeout(resolve, 300))
        assert(!peerFrames.some((frame) => frame?.type === 'event'
          && frame?.resource?.kind === 'workspaces'),
        'another user must not receive this user’s workspaces invalidation')
      }

      const notifiedSpace = await first.createSpace(`e2e-notified-${key().slice(0, 8)}`)
      await assertCollectionInvalidation()
      const spaces = await json(first, 'GET', '/api/workspaces')
      const notifiedSummary = spaces.find((space) => space.id === notifiedSpace)
      assert(notifiedSummary?.version, `assigned Workspace missing from member list: ${JSON.stringify(spaces)}`)
      const renamed = await json(ctx, 'PATCH', `/api/admin/workspaces/${notifiedSpace}`, {
        title: `e2e-renamed-${key().slice(0, 8)}`,
        expectedVersion: notifiedSummary.version,
      })
      assert(renamed.version && renamed.title, JSON.stringify(renamed))
      await assertCollectionInvalidation()
      const archived = await json(ctx, 'PATCH', `/api/admin/workspaces/${notifiedSpace}`, {
        archived: true,
        expectedVersion: renamed.version,
      })
      assert(archived.archivedAt != null, JSON.stringify(archived))
      await assertCollectionInvalidation()
    } finally {
      ownSocket.close(1000, 'L1 isolation check complete')
      peerSocket.close(1000, 'L1 isolation check complete')
    }

    const { socket: deniedSocket, frames: deniedFrames } = openSpaceSocket(second)
    try {
      await waitForSocketOpen(deniedSocket)
      deniedSocket.send(JSON.stringify({ type: 'subscribe', resource: { kind: 'workspace', id: firstSpace } }))
      const denial = await waitForFrame(deniedFrames, (frame) => frame?.type === 'error')
      assert(Object.keys(denial).sort().join(',') === 'code,message,resource,type'
        && Object.keys(denial.resource ?? {}).sort().join(',') === 'id,kind'
        && denial.type === 'error'
        && denial.code === 'RESOURCE_NOT_FOUND'
        && denial.message === 'Resource not found'
        && denial.resource.kind === 'workspace'
        && denial.resource.id === firstSpace,
      `expected exact RESOURCE_NOT_FOUND subscription rejection, got ${JSON.stringify(denial)}`)
    } finally {
      if (deniedSocket.readyState === WebSocket.OPEN) deniedSocket.close(1000, 'L1 isolation check complete')
    }
  },
})

registerCase({
  id: 'workspace.shared_membership',
  level: 'L1',
  title: '工作空间共享、管理与内容权限分离、成员撤权',
  docs: '管理员创建零成员空间，显式分配 A、B；A 创建的画布由 B 读取和更新。非成员及未分配的管理员访问内容返回 404。撤销 A 后，其原会话无法读取或更新，B 仍可继续使用；列表实时通知只含失效标记。',
  async run(ctx) {
    const first = await ctx.createUser()
    const second = await ctx.createUser()
    const outsider = await ctx.createUser()
    const { id: workspaceId } = await createEmptyWorkspace(ctx, { title: `e2e-shared-${key()}` })
    const managementPath = `/api/admin/workspaces/${workspaceId}`
    const treePath = `/api/workspaces/${workspaceId}/tree`
    const { socket, frames } = openSpaceSocket(first)
    const ownListHasWorkspace = async (member) => {
      const spaces = listResults(await json(member, 'GET', '/api/workspaces'))
      return spaces.some((workspace) => workspace.id === workspaceId)
    }
    const assertListInvalidation = async () => {
      const event = await waitForFrame(frames, (frame) => frame?.type === 'event' && frame.resource?.kind === 'workspaces')
      assertExactFields(event, ['type', 'resource', 'name', 'data'], 'workspace list event')
      assertExactFields(event.resource, ['kind'], 'workspace list resource')
      assertExactFields(event.data, ['change'], 'workspace list event data')
      assert(event.name === 'changed' && event.data.change === 'workspaces', JSON.stringify(event))
    }
    const notFound = (reason) => ({ status: 404, code: 'not_found', reason })
    try {
      const managed = listResults(await json(ctx, 'GET', '/api/admin/workspaces'))
      assert(managed.some((workspace) => workspace.id === workspaceId), 'admin must see Workspace metadata')
      const members = listResults(await json(ctx, 'GET', `${managementPath}/members`))
      assert(members.length === 0, 'new Workspace must have no implicit members')
      assert(!(await ownListHasWorkspace(first)), 'Workspace must not be listed before assignment')

      await waitForSocketOpen(socket)
      socket.send(JSON.stringify({ type: 'subscribe', resource: { kind: 'workspaces' } }))
      const ack = await waitForFrame(frames, (frame) => frame?.type === 'subscribed' && frame.resource?.kind === 'workspaces')
      assertExactFields(ack.resource, ['kind'], 'workspace list subscription resource')
      await setWorkspaceMembership(ctx, workspaceId, first.user.id, true)
      await assertListInvalidation()
      await setWorkspaceMembership(ctx, workspaceId, second.user.id, true)
      assert(await ownListHasWorkspace(first) && await ownListHasWorkspace(second), 'both members must find the same Workspace')

      const canvasId = await createCanvas(first, workspaceId, 'Shared canvas')
      const canvasPath = `/api/canvas/canvases/${canvasId}`
      assert((await json(second, 'GET', canvasPath)).document?.id === canvasId, 'second member must see the first member’s canvas')
      for (const nonMember of [ctx, outsider]) {
        assert(!(await ownListHasWorkspace(nonMember)), 'unassigned account must not list the Workspace')
        await expectHttpError(() => nonMember.call('GET', treePath), notFound('WORKSPACE_NOT_FOUND'))
        await expectHttpError(() => nonMember.call('GET', canvasPath), notFound('RESOURCE_NOT_FOUND'))
      }

      const nodeId = key()
      const write = (member, id, name) => json(member, 'POST', `${canvasPath}/commands`, {
        idempotencyKey: key(),
        commands: [{
          type: 'CREATE_NODE', nodeId: id, name,
          transform: { x: 0, y: 0, width: 100, height: 100 },
          resources: [{ type: 'TEXT', name: 'Note', textContent: name }],
        }],
      })
      await write(second, nodeId, 'Shared note')
      const snapshot = await json(first, 'GET', canvasPath)
      assert(snapshot.nodes.some((node) => node.id === nodeId && node.name === 'Shared note'
        && node.resources.some((resource) => resource.textContent === 'Shared note')),
      'first member must see the second member’s update')

      await setWorkspaceMembership(ctx, workspaceId, first.user.id, false)
      await assertListInvalidation()
      assert(!(await ownListHasWorkspace(first)) && await ownListHasWorkspace(second), 'only the revoked member must lose the Workspace')
      await expectHttpError(() => first.call('GET', treePath), notFound('WORKSPACE_NOT_FOUND'))
      await expectHttpError(() => first.call('GET', canvasPath), notFound('RESOURCE_NOT_FOUND'))
      const rejectedNode = key()
      await expectHttpError(() => write(first, rejectedNode, 'Revoked write'), notFound('RESOURCE_NOT_FOUND'))
      const retainedNode = key()
      await write(second, retainedNode, 'Still assigned')
      const after = await json(second, 'GET', canvasPath)
      assert(after.nodes.some((node) => node.id === nodeId)
        && after.nodes.some((node) => node.id === retainedNode)
        && after.nodes.every((node) => node.id !== rejectedNode), 'revocation must preserve shared data and reject new writes by the removed member')
    } finally {
      socket.close(1000, 'L1 shared membership check complete')
      await archiveWorkspaceSpace(ctx, workspaceId)
    }
  },
})
