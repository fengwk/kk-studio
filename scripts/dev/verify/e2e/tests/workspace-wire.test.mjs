import assert from 'node:assert/strict'
import test from 'node:test'

import {
  createChatSpaceBranch,
  createChatSpaceSession,
  getThreadSnapshot,
  setThreadYolo,
  stopThread,
} from '../lib/harness.mjs'
import { cid } from '../lib/http.mjs'
import { assertG2aSessionCreateBody } from '../ui/g2a.mjs'

const threadDto = (threadId) => ({
  threadId,
  sessionId: cid(),
  headEntryId: cid(),
  name: 'main',
  parentThreadId: null,
  version: '1',
  status: 'IDLE',
  executionControl: 'RUNNABLE',
  rootThreadId: threadId,
  yoloEnabled: false,
})

const branchReceipt = (overrides = {}) => ({
  sessionId: cid(),
  threadId: cid(),
  commandSequence: 2,
  controlId: cid(),
  ...overrides,
})

test('createChatSpaceSession sends explicit EXISTING workspaceMode with absolute cwd and validates inputs', async () => {
  const spaceId = cid()
  const agentId = cid()
  const environmentId = cid()
  const sessionId = cid()
  const threadId = cid()
  const idempotencyKey = cid()
  const calls = []
  const ctx = {
    async request(path, options) {
      calls.push({ path, ...options })
      if (options.method === 'PUT') return { status: 204, json: null }
      return {
        status: 200,
        json: { sessionId, threadId, initialCommandId: null, treeVersion: '1' },
      }
    },
  }
  await createChatSpaceSession(ctx, spaceId, {
    idempotencyKey,
    title: 'explicit cwd',
    environmentId,
    cwd: '/work/existing',
    agentId,
    // Caller cannot override the fixed EXISTING mode through an extra option.
    workspaceMode: 'MANAGED',
  })
  const createCall = calls.at(-1)
  assert.equal(createCall.method, 'POST')
  assert.equal(createCall.path, `/api/chat-spaces/${spaceId}/sessions`)
  assert.equal(createCall.headers['Idempotency-Key'], idempotencyKey)
  assert.deepEqual(createCall.body, {
    title: 'explicit cwd',
    groupId: null,
    environmentId,
    workspaceMode: 'EXISTING',
    cwd: '/work/existing',
    agentId,
    contents: null,
  })

  const before = calls.length
  await assert.rejects(
    createChatSpaceSession(ctx, spaceId, {
      idempotencyKey: cid(), title: 'relative', environmentId, cwd: 'work', agentId,
    }),
    /absolute path/,
  )
  assert.equal(calls.length, before, 'invalid cwd must fail before sharing assets or creating a session')
})

test('createChatSpaceBranch always sends useCurrentFiles:false with exactly one cut and validates receipt', async () => {
  const spaceId = cid()
  const sourceThreadId = cid()
  const turnEndEntryId = cid()
  const agentId = cid()
  const idempotencyKey = cid()
  const contents = [{ type: 'TEXT', text: 'branch from here' }]
  const receipt = branchReceipt()
  const calls = []
  const ctx = {
    async request(path, options) {
      calls.push({ path, ...options })
      return { status: 200, json: receipt }
    },
  }

  const result = await createChatSpaceBranch(ctx, spaceId, sourceThreadId, {
    idempotencyKey,
    title: 'branch',
    turnEndEntryId,
    contents,
    agentId,
    useCurrentFiles: true,
  })
  assert.equal(result, receipt)
  assert.deepEqual(calls[0], {
    path: `/api/chat-spaces/${spaceId}/threads/${sourceThreadId}/branches`,
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: { title: 'branch', turnEndEntryId, agentId, contents, useCurrentFiles: false },
  })

  const headCut = cid()
  await createChatSpaceBranch(ctx, spaceId, sourceThreadId, {
    idempotencyKey,
    title: 'head branch',
    expectedHeadEntryId: headCut,
    contents,
    agentId,
  })
  assert.deepEqual(calls[1].body, {
    title: 'head branch',
    expectedHeadEntryId: headCut,
    agentId,
    contents,
    useCurrentFiles: false,
  })
  assert.equal(Object.hasOwn(calls[1].body, 'turnEndEntryId'), false)

  const before = calls.length
  for (const invalid of [
    { turnEndEntryId, expectedHeadEntryId: cid() },
    { turnEndEntryId: null, expectedHeadEntryId: null },
    { turnEndEntryId, title: ' ' },
    { turnEndEntryId, contents: [] },
  ]) {
    await assert.rejects(createChatSpaceBranch(ctx, spaceId, sourceThreadId, {
      idempotencyKey: cid(), title: 'branch', contents, agentId, ...invalid,
    }))
  }
  assert.equal(calls.length, before, 'invalid branch requests must not reach HTTP')

  for (const badReceipt of [
    branchReceipt({ turnId: cid() }),
    { sessionId: receipt.sessionId, threadId: receipt.threadId, commandSequence: 2, turnId: cid() },
    { ...receipt, extra: true },
    { ...receipt, controlId: 'not-uuid' },
    { ...receipt, commandSequence: 0 },
  ]) {
    await assert.rejects(createChatSpaceBranch(
      { request: async () => ({ status: 200, json: badReceipt }) },
      spaceId,
      sourceThreadId,
      { idempotencyKey: cid(), title: 'branch', turnEndEntryId, contents, agentId },
    ))
  }
  await assert.rejects(
    createChatSpaceBranch(
      { request: async () => ({ status: 409, json: { code: 'conflict' } }) },
      spaceId,
      sourceThreadId,
      { idempotencyKey: cid(), title: 'branch', turnEndEntryId, contents, agentId },
    ),
    /HTTP 409/,
  )
})

test('getThreadSnapshot validates activeControlId and rejects legacy activeTurnId without null-field fallback', async () => {
  const threadId = cid()
  const controlId = cid()
  const snapshotWith = (extra) => ({ thread: threadDto(threadId), ...extra })
  for (const valid of [snapshotWith({}), snapshotWith({ activeControlId: null }), snapshotWith({ activeControlId: controlId })]) {
    const ctx = { call: async () => ({ json: valid }) }
    assert.deepEqual(await getThreadSnapshot(ctx, threadId), valid)
  }
  for (const invalid of [
    snapshotWith({ activeTurnId: controlId }),
    snapshotWith({ activeTurnId: controlId, activeControlId: controlId }),
    snapshotWith({ activeControlId: 'NOT-A-UUID' }),
  ]) {
    await assert.rejects(getThreadSnapshot({ call: async () => ({ json: invalid }) }, threadId))
  }
})

test('setThreadYolo and stopThread bind controlId strictly and require stopBoundaryEntryId on wire', async () => {
  const threadId = cid()
  const controlId = cid()
  const stopRequestId = cid()
  const yoloCalls = []
  const yoloCtx = {
    async call(method, path, body) {
      yoloCalls.push({ method, path, body })
      return { status: 200, json: threadDto(threadId) }
    },
  }
  await setThreadYolo(yoloCtx, threadId, { controlId, yoloEnabled: true })
  assert.deepEqual(yoloCalls, [{
    method: 'PUT',
    path: `/api/harness/threads/${threadId}/yolo`,
    body: { controlId, yoloEnabled: true },
  }])
  await assert.rejects(setThreadYolo(yoloCtx, threadId, { turnId: controlId, yoloEnabled: true }), /canonical UUID controlId/)
  assert.equal(yoloCalls.length, 1)

  const receipt = { threadId, stopRequestId, stopBoundaryEntryId: cid(), cancelledCommandCount: 0, cancelledInputs: [] }
  const stopBody = (r) => ({ status: 'STOPPED', thread: threadDto(threadId), stoppedThreads: [r] })
  const stopWith = (json) => ({
    call: async (method, path, body) => {
      assert.deepEqual(body, { controlId, stopRequestId, expectedVersion: '1' })
      return { status: 202, json }
    },
  })
  assert.equal((await stopThread(stopWith(stopBody(receipt)), threadId, { controlId, stopRequestId, expectedVersion: '1' })).status, 'STOPPED')
  const { stopBoundaryEntryId: _omit, ...missingBoundary } = receipt
  for (const badReceipt of [
    missingBoundary,
    { ...receipt, turnId: controlId },
    { ...receipt, stopBoundaryEntryId: 'bad' },
    { ...receipt, stopRequestId: cid() },
  ]) {
    await assert.rejects(stopThread(
      stopWith(stopBody(badReceipt)),
      threadId,
      { controlId, stopRequestId, expectedVersion: '1' },
    ))
  }
  await assert.rejects(
    stopThread(stopWith(stopBody(receipt)), threadId, { turnId: controlId, stopRequestId, expectedVersion: '1' }),
    /canonical UUID controlId/,
  )
})

test('assertG2aSessionCreateBody enforces UI EXISTING choice without contents or legacy fields', () => {
  const body = { title: 'G2a', environmentId: '9007199254740993', workspaceMode: 'EXISTING', cwd: '/work/dir', agentId: '9223372036854775807' }
  assert.doesNotThrow(() => assertG2aSessionCreateBody(body, '/work/dir'))
  assert.doesNotThrow(() => assertG2aSessionCreateBody({ ...body, cwd: '/work/dir/' }, '/work/dir'))
  for (const bad of [
    { ...body, workspaceMode: 'MANAGED' },
    { ...body, cwd: undefined },
    { ...body, cwd: '/work/other' },
    { ...body, contents: null },
    { ...body, turnId: cid() },
    { ...body, environmentId: cid() },
    { ...body, agentId: '0' },
    { ...body, agentId: '9223372036854775808' },
    { ...body, groupId: null },
  ]) {
    assert.throws(() => assertG2aSessionCreateBody(bad, '/work/dir'))
  }
})
