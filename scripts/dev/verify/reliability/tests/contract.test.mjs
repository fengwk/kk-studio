import assert from 'node:assert/strict'
import test from 'node:test'

import { assertChatSpaceSessionPlacement } from '../../e2e/lib/harness.mjs'
import { HttpError } from '../../e2e/lib/http.mjs'
import { CASES, TOOL_NAMES, VARIANT } from '../matrix.mjs'
import {
  assertThreadSettings,
  createReliabilitySession,
  createReliabilitySpace,
  prepareCase,
  startReliabilityTurn,
  stopReliabilityTurn,
} from '../run-agent-matrix.mjs'

const testCase = CASES.find(({ id }) => id === 'm3-pi-investigate')
const { model } = testCase
const spaceId = '9007199254740993'
const environmentId = '102'
const agent = { id: '103', name: 'reliability-probe', defaultModelId: '104' }
const created = { sessionId: '105', threadId: '106' }
const controlId = '107'
const threadPath = `/api/harness/threads/${created.threadId}`
const uuid = /^[0-9a-f-]{36}$/

for (const anchor of ['pi', 'pi-base']) {
  const repair = CASES.find((item) => item.anchor === anchor && item.taskClass === 'repair')
  const target = repair.targetTestArgs.at(-1)
  const ok = { code: 0, stdout: '', stderr: '', timedOut: false, signal: null }
  // Synthetic Vitest records, not captured output from either anchor.
  const pi = anchor === 'pi'
  const title = pi
    ? 'buildSessionContext > with compaction > buildContextEntries returns compaction-aware entries including custom entries'
    : 'createFindToolDefinition native fd path > uses full-path matching for slash patterns and relativizes fd output'
  const otherTitle = pi
    ? 'buildSessionContext > with compaction > multiple compactions uses latest'
    : 'createFindToolDefinition native fd path > preserves trailing spaces in matched file names'
  const diff = pi
    ? '[\n  "6",\n  "4",\n  "5",\n+ "6",\n  "7",\n  "8",\n]'
    : '[\n  "--",\n- "/fixture/work/pkg/src/*.ts",\n+ "/fixture/work/pkg/*/src/*.ts",\n  "/fixture/work/pkg",\n]'
  const otherDiff = pi
    ? '[\n  "compactionSummary",\n+ "compactionSummary",\n  "user",\n  "assistant",\n]'
    : '[\n  "--",\n- "/fixture/work/pkg/src/*.ts",\n+ "*/src/*.ts",\n  "/fixture/work/pkg",\n]'
  const assertion = `AssertionError: expected arrays to deeply equal\n\n- Expected\n+ Received\n\n${diff}\n\n ❯ ${target}:42:3`
  const failed = { ...ok, code: 1, stderr: ` FAIL  ${target} > ${title}\n${assertion}` }
  function docker(result, baseline = ok) {
    let seeded = false
    return {
      reset: () => ok,
      installDependencies: () => ok,
      gitStatus: () => ({ ...ok, stdout: seeded ? ` M ${repair.sourcePath}\n` : '' }),
      inspectFiles: () => ({ files: [{
        exists: true, path: repair.sourcePath,
        counts: { [repair.correctSnippet]: 1, [repair.defectSnippet]: 0 },
      }] }),
      seedDefect: () => { seeded = true },
      runTargetTest: () => seeded ? result : baseline,
    }
  }
  test(`${anchor} repair confirms a new target assertion failure`, async () => {
    const check = await prepareCase(docker(failed), repair)
    assert.equal(check.targetTest.exitCode, 1)
  })
  test(`${anchor} repair ignores source coordinates and temporary roots`, async () => {
    const stderr = failed.stderr.replace(':42:3', ':987:21').replaceAll('/fixture/work', '/different root')
    const check = await prepareCase(docker({ ...failed, stderr }), repair)
    assert.equal(check.targetTest.exitCode, 1)
  })
  for (const [reason, result, baseline] of [
    ['timeout', { ...failed, timedOut: true }],
    ['signal', { ...failed, signal: 'SIGTERM' }],
    ['compose error', { ...failed, stderr: 'service is not running' }],
    ['startup error', { ...failed, stderr: `npm test -- ${target}\nError: cannot load module` }],
    ['other assertion', { ...failed, stderr: 'AssertionError: mismatch\n ❯ other.test.ts:42:3' }],
    ['another case in the same file', { ...failed, stderr: failed.stderr.replace(title, otherTitle) }],
    ['another assertion in the same case', { ...failed, stderr: failed.stderr.replace(diff, otherDiff) }],
    ['another matcher in the same case', {
      ...failed, stderr: ` FAIL  ${target} > ${title}\nAssertionError: expected to contain --full-path\n ❯ ${target}:51:4`,
    }],
    ['missing case identity', { ...failed, stderr: assertion }],
    ['unrelated case file', { ...failed, stderr: ` FAIL  other.test.ts > fixture\n${assertion}` }],
    ['separate failures', {
      ...failed,
      stderr: failed.stderr.replace(`❯ ${target}`, `FAIL  ${target} > startup\nTypeError: broken fixture\n ❯ ${target}`),
    }],
    ['another assertion followed by a target caller', {
      ...failed,
      stderr: failed.stderr.replace(`❯ ${target}`, `❯ other.test.ts:42:3\n ❯ ${target}`),
    }],
    ['existing failure', failed, failed],
    ['unexpected pass', ok],
  ]) {
    test(`${anchor} repair rejects ${reason}`, async () => {
      await assert.rejects(prepareCase(docker(result, baseline), repair), { category: 'setup' })
    })
  }
}

function thread(overrides = {}) {
  return {
    ...created,
    headEntryId: '108',
    version: '3',
    name: 'main',
    parentThreadId: null,
    rootThreadId: created.threadId,
    yoloEnabled: false,
    branchSettings: {
      agentId: agent.id,
      agentName: agent.name,
      driver: 'builtin',
      execution: null,
      modelName: model.modelName,
      variant: VARIANT,
    },
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    ...overrides,
  }
}

test('reliability selects only the model-visible filesystem and shell tools', () => {
  assert.deepEqual(TOOL_NAMES, ['read', 'write', 'edit', 'shell', 'grep', 'find'])
})

test('reliability shares assets and creates an empty Session in the case directory', async () => {
  const spacePath = `/api/chat-spaces/${spaceId}`
  const placement = { environmentId, cwd: testCase.casePath }
  const session = { id: created.sessionId, ...placement, workspaceMode: 'EXISTING', threads: [{ id: created.threadId, title: 'main', cwd: placement.cwd }] }
  let storedSession = session
  const calls = []
  const ctx = {
    async call(method, path, body) {
      calls.push(`${method} ${path}`)
      if (method === 'POST' && path === '/api/chat-spaces') {
        assert.deepEqual(Object.keys(body), ['title'])
        assert.match(body.title, /^reliability-m3-pi-investigate-[0-9a-f]{8}$/)
        return { status: 200, json: { id: spaceId, title: body.title, version: '0' } }
      }
      if (method === 'GET' && path === `${spacePath}/tree`) {
        return { status: 200, json: { groups: [], sessions: [storedSession] } }
      }
      assert.fail(`unexpected call ${method} ${path}`)
    },
    async request(path, { method, body, headers }) {
      calls.push(`${method} ${path}`)
      if (method === 'PUT' && [ `${spacePath}/agents/${agent.id}`, `${spacePath}/environments/${environmentId}` ].includes(path)) {
        return { status: 204, json: null }
      }
      assert.equal(`${method} ${path}`, `POST ${spacePath}/sessions`)
      assert.match(headers['Idempotency-Key'], uuid)
      assert.deepEqual(body, {
        title: `reliability-${testCase.id}`,
        groupId: null,
        ...placement,
        workspaceMode: 'EXISTING',
        agentId: agent.id,
        contents: null,
      })
      return { status: 200, json: created }
    },
  }
  const space = await createReliabilitySpace(ctx, testCase)
  assert.equal(space.id, spaceId)
  assert.deepEqual(await createReliabilitySession(ctx, { spaceId, testCase, agent, environmentId }), created)
  await assertChatSpaceSessionPlacement(ctx, spaceId, created.sessionId, placement)
  assert.deepEqual(calls, [
    'POST /api/chat-spaces',
    `PUT ${spacePath}/agents/${agent.id}`,
    `PUT ${spacePath}/environments/${environmentId}`,
    `POST ${spacePath}/sessions`,
    `GET ${spacePath}/tree`,
  ])

  const { threads, ...withoutThreads } = session
  for (const invalid of [
    { ...session, cwd: '/workspace/wrong' },
    { ...session, workspaceMode: 'MANAGED' },
    { ...session, workspaceMode: undefined },
    { ...session, threads: [] },
    { ...session, threads: [{ ...threads[0], cwd: '/other' }] },
    { ...withoutThreads, branches: threads },
  ]) {
    storedSession = invalid
    await assert.rejects(assertChatSpaceSessionPlacement(ctx, spaceId, created.sessionId, placement), /EXISTING placement mismatch/)
  }
  await assert.rejects(createReliabilitySession(ctx, {
    spaceId, testCase: { ...testCase, casePath: 'relative/case' }, agent, environmentId,
  }), /absolute/)
})

test('reliability starts a head-bound turn from default-off YOLO and counts an uncertain receipt', async () => {
  for (const mode of ['accepted', 'response lost', 'unexpected YOLO']) {
    const result = { turnStarted: false }
    let startCalls = 0
    const idle = thread({ yoloEnabled: mode === 'unexpected YOLO' })
    const ctx = {
      async call(method, path) {
        assert.equal(`${method} ${path}`, `GET ${threadPath}`)
        return { status: 200, json: { thread: idle, activeControlId: null } }
      },
      async request(path, { method, body, headers }) {
        startCalls++
        assert.equal(`${method} ${path}`, `POST ${threadPath}/turns`)
        assert.equal(result.turnStarted, true)
        assert.match(headers['Idempotency-Key'], uuid)
        assert.deepEqual(Object.keys(body).sort(), ['agentId', 'contents', 'expectedHeadEntryId'])
        assert.equal(body.expectedHeadEntryId, idle.headEntryId)
        assert.equal(body.agentId, agent.id)
        assert.equal(body.contents[0].type, 'TEXT')
        assert.ok(body.contents[0].text.length > 0)
        if (mode === 'response lost') throw new Error(mode)
        return { status: 200, json: { ...created, controlId, commandSequence: '1' } }
      },
    }
    const start = startReliabilityTurn(ctx, created, testCase, agent, result)
    if (mode === 'accepted') assert.equal(await start, controlId)
    else await assert.rejects(start, mode === 'response lost' ? /response lost/ : /yoloEnabled/)
    assert.equal(result.turnStarted, mode !== 'unexpected YOLO')
    assert.equal(startCalls, mode === 'unexpected YOLO' ? 0 : 1)
  }
})

test('reliability Thread settings check the actual updated root and its Agent/model', () => {
  const enabled = thread({ yoloEnabled: true })
  assert.doesNotThrow(() => assertThreadSettings(enabled, created.threadId, testCase, agent))
  for (const [corrupt, error] of [
    [(t) => (t.branchSettings.agentName = 'other-agent'), /Thread Agent mismatch/],
    [(t) => (t.branchSettings.execution = { driver: 'builtin' }), /Thread execution mismatch/],
    [(t) => (t.branchSettings.unexpected = 'invalid'), /Thread branch settings shape mismatch/],
    [(t) => (t.threadId = '109'), /Thread identity mismatch/],
    [(t) => (t.version = '0'), /version must be at least 1/],
    [(t) => delete t.yoloEnabled, /yoloEnabled/],
    [(t) => (t.yoloEnabled = false), /yoloEnabled/],
    [(t) => (t.rootThreadId = '109'), /rootThreadId/],
    [(t) => delete t.rootThreadId, /rootThreadId/],
  ]) {
    const invalid = structuredClone(enabled)
    corrupt(invalid)
    assert.throws(() => assertThreadSettings(invalid, created.threadId, testCase, agent), error)
  }
})

test('reliability cleanup stops only the verified active control, without retrying unknown outcomes', async () => {
  for (const [activeControlId, expectedControlId] of [[controlId, controlId], ['109', controlId], [null, controlId], [controlId, null]]) {
    const calls = []
    const ctx = {
      async call(method, path, body) {
        calls.push(`${method} ${path}`)
        if (method === 'GET') {
          return { status: 200, json: { thread: thread({ status: 'RUNNING' }), activeControlId } }
        }
        assert.equal(`${method} ${path}`, `POST ${threadPath}/stop`)
        assert.equal(body.controlId, controlId)
        assert.equal(body.expectedVersion, '3')
        assert.match(body.stopRequestId, uuid)
        throw new Error('stop unavailable')
      },
    }
    const stop = stopReliabilityTurn(ctx, created.threadId, expectedControlId)
    if (activeControlId === controlId && expectedControlId == null) {
      await assert.rejects(stop, /without a verified Start controlId/)
      assert.deepEqual(calls, [`GET ${threadPath}`])
    } else if (activeControlId === controlId) {
      await assert.rejects(stop, /stop unavailable/)
      assert.deepEqual(calls, [`GET ${threadPath}`, `POST ${threadPath}/stop`])
    } else {
      await stop
      assert.deepEqual(calls, [`GET ${threadPath}`])
    }
  }
})

test('stale stop version can retry only with the original control and request key', async () => {
  for (const nextControlId of [controlId, '109']) {
    let reads = 0
    const writes = []
    const ctx = {
      async call(method, path, body) {
        if (method === 'GET') {
          assert.equal(path, threadPath)
          const first = reads++ === 0
          return { status: 200, json: {
            thread: thread({ version: first ? '3' : '4', status: 'RUNNING' }),
            activeControlId: first ? controlId : nextControlId,
          } }
        }
        assert.equal(`${method} ${path}`, `POST ${threadPath}/stop`)
        writes.push(body)
        if (writes.length === 1) {
          throw new HttpError(409, JSON.stringify({ code: 'conflict', reason: 'STALE_VERSION' }), path)
        }
        return { status: 202, json: {
          status: 'STOPPED',
          thread: thread({ version: '5', executionControl: 'STOPPED' }),
          stoppedThreads: [{
            threadId: created.threadId, stopRequestId: body.stopRequestId, stopBoundaryEntryId: null,
            cancelledCommandCount: 0, cancelledInputs: [],
          }],
        } }
      },
    }
    await stopReliabilityTurn(ctx, created.threadId, controlId)
    assert.equal(reads, 2)
    assert.deepEqual(writes, [
      { controlId, stopRequestId: writes[0].stopRequestId, expectedVersion: '3' },
      ...(nextControlId === controlId ? [{ controlId, stopRequestId: writes[0].stopRequestId, expectedVersion: '4' }] : []),
    ])
  }
})
