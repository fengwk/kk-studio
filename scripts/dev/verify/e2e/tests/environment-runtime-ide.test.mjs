import assert from 'node:assert/strict'
import test from 'node:test'

import { HttpError } from '../lib/http.mjs'
import { createEnvironmentFixture, deleteEnvironmentFixture } from '../lib/fixtures.mjs'
import { ALL_CASES, getCase } from '../run-matrix.mjs'

const RUNTIME_CASE_ID = 'environment.runtime_absent_unavailable'
const IDE_CASE_ID = 'environment.ide_view_no_ready_owner_rejected'
const ENVIRONMENT_ID = '9007199254740993'
const UUID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/
const IDE_COMMAND = /^\/api\/ide\/environments\/([0-9]+)\/views\/([^/]+)(?:\/(directory|apply-mobile-layout|close))?$/

function canonicalErrorBody(status, code, detail, reason) {
  return JSON.stringify({
    type: 'about:blank',
    title: 'canonical error',
    status,
    code,
    detail,
    ...(reason ? { reason } : {}),
  })
}

/**
 * 只 fake HTTP 的 Environment fixture：建模“已登记但没有任何 READY Daemon”的 Environment，
 * 用来真实执行 runtime/IDE case 并观察它发出的 method/path/body。
 */
function environmentWithoutDaemon() {
  const calls = []
  const version = '0'
  let deleted = false
  const ctx = {
    async call(method, path, body) {
      calls.push({ method, path, body })
      if (method === 'POST' && path === '/api/platform/environments') {
        assert.deepEqual(body.daemonConfig, {}, 'ownerless cases must send an empty card config without LSP')
        return { json: { id: ENVIRONMENT_ID, name: body.name, note: body.note, daemonConfig: body.daemonConfig, version } }
      }
      if (method === 'GET' && path === `/api/platform/environments/${ENVIRONMENT_ID}`) {
        return { json: { id: ENVIRONMENT_ID, version } }
      }
      if (method === 'DELETE' && path === `/api/platform/environments/${ENVIRONMENT_ID}?expectedVersion=${version}`) {
        deleted = true
        return { json: null }
      }
      const command = IDE_COMMAND.exec(path)
      const ideMethod = ['apply-mobile-layout', 'close'].includes(command?.[3]) ? 'POST' : 'PUT'
      const isIdeCommand = command && UUID.test(command[2]) && method === ideMethod
      if ((method === 'GET' && path === '/api/platform/environments/01/runtime') || (isIdeCommand && command[1] === '01')) {
        throw new HttpError(
          400,
          canonicalErrorBody(400, 'validation', 'environmentId must be a positive decimal ID'),
          path,
        )
      }
      if (method === 'GET' && path === `/api/platform/environments/${ENVIRONMENT_ID}/runtime`) {
        throw new HttpError(
          409,
          canonicalErrorBody(409, 'unavailable', 'environment has no current READY owner route', 'ENVIRONMENT_UNAVAILABLE'),
          path,
        )
      }
      if (isIdeCommand && command[1] === ENVIRONMENT_ID) {
        throw new HttpError(
          409,
          canonicalErrorBody(409, 'unavailable', 'environment IDE owner route is unavailable', 'DAEMON_NOT_READY'),
          path,
        )
      }
      throw new Error(`unexpected call ${method} ${path}`)
    },
  }
  return { ctx, calls, isDeleted: () => deleted }
}

test('runtime and IDE cases are registered as free L1 matrix cases', () => {
  // 测试意图：这两条用例不需要 Daemon、模型或浏览器，必须注册为无 requires 的 L1，
  // 才能进入默认免费矩阵而不引入额外成本。
  for (const id of [RUNTIME_CASE_ID, IDE_CASE_ID]) {
    const caseDef = getCase(id)
    assert.ok(caseDef, `case ${id} should be found via getCase`)
    assert.ok(ALL_CASES.some((c) => c.id === id), `case ${id} should be in ALL_CASES`)
    assert.equal(caseDef.level, 'L1', `case ${id} level must be L1`)
    assert.deepEqual(Array.from(caseDef.requires), [], `case ${id} requires must be empty`)
    assert.ok(caseDef.docs.length > 0, `case ${id} must document its contract`)
  }
})

test('runtime absence case rejects with the canonical code and never fabricates a snapshot', async () => {
  // 测试意图：真实执行 runtime case，证明它读运行快照时拿到 409 unavailable + ENVIRONMENT_UNAVAILABLE，
  // 并断言响应里没有任何伪造的运行快照字段，最后按权威 version 清理环境。
  const { ctx, calls, isDeleted } = environmentWithoutDaemon()

  await getCase(RUNTIME_CASE_ID).run(ctx)

  const runtimeCall = calls.find((call) => call.path.endsWith('/runtime') && call.method === 'GET')
  assert.ok(runtimeCall, 'runtime case must read the runtime snapshot')
  assert.ok(
    runtimeCall.path.includes(ENVIRONMENT_ID),
    `runtime case must read its own environment: ${runtimeCall.path}`,
  )
  const invalid = calls.find((call) => call.path.includes('/environments/01/'))
  assert.ok(invalid, 'runtime case must also reject a non-canonical environmentId')
  assert.ok(isDeleted(), 'runtime case must delete the environment it created')
  assert.equal(
    calls.some((call) => call.method === 'POST' && call.path.endsWith('/archive')),
    false,
    'fixture cleanup must delete the offline Environment directly without archiving',
  )
})

test('IDE view case checks no-READY-owner rejection for canonical view commands', async () => {
  // 以 HTTP recorder 执行 IDE case，检查无 READY owner 时各视图命令的 409 unavailable + DAEMON_NOT_READY 断言；
  // 不返回任何视图或绑定结果，并且非 canonical environmentId 走 400 validation。
  const { ctx, calls, isDeleted } = environmentWithoutDaemon()

  await getCase(IDE_CASE_ID).run(ctx)

  const runtimePrecondition = calls.find(
    (call) => call.method === 'GET' && call.path === `/api/platform/environments/${ENVIRONMENT_ID}/runtime`,
  )
  assert.ok(runtimePrecondition, 'IDE case must verify no READY runtime before owner requests')
  const ideCalls = calls.filter((call) => call.path.includes('/api/ide/environments/'))
  assert.equal(ideCalls.length, 6, `IDE case must exercise six IDE requests: ${JSON.stringify(ideCalls)}`)
  assert.ok(
    calls.indexOf(runtimePrecondition) < calls.indexOf(ideCalls[0]),
    'ownerless runtime precondition must be verified before IDE requests',
  )
  const viewsPath = `/api/ide/environments/${ENVIRONMENT_ID}/views`
  const uuid = UUID
  const operations = ideCalls.filter((call) => call.method === 'PUT' && call.path.startsWith(`${viewsPath}/`) && uuid.test(call.path.slice(viewsPath.length + 1)))
  assert.deepEqual(operations.map(({ body }) => body.action), ['create', 'recover'])
  const [open, recovery] = operations
  assert.equal(recovery.path, open.path, 'recovery must refer to the original view')
  const bindingFields = ['browserSessionId', 'eventNodeId', 'connectionId', 'claimId']
  assert.deepEqual(Object.keys(open.body).sort(), ['action', ...bindingFields, 'intentRevision'].sort())
  for (const field of bindingFields) {
    assert.match(open.body[field], uuid)
  }
  assert.equal(open.body.action, 'create')
  assert.equal(open.body.intentRevision, '1')
  assert.deepEqual(recovery.body, {
    ...open.body,
    action: 'recover',
    claimId: recovery.body.claimId,
    intentRevision: '2',
    originalClaimId: open.body.claimId,
    originalEventNodeId: open.body.eventNodeId,
    originalConnectionId: open.body.connectionId,
    expectedDaemonInstanceId: recovery.body.expectedDaemonInstanceId,
  })
  assert.match(recovery.body.expectedDaemonInstanceId, uuid)
  assert.match(recovery.body.claimId, uuid)
  assert.notEqual(recovery.body.claimId, open.body.claimId)
  assert.equal(ideCalls.some(({ method }) => method === 'GET'), false, 'user IDE has no View List')
  assert.ok(
    ideCalls.some((call) => call.method === 'PUT' && call.path.endsWith('/directory')),
    'IDE case must attempt a directory change',
  )
  assert.ok(
    ideCalls.some((call) => call.method === 'POST' && call.path.endsWith('/apply-mobile-layout')),
    'IDE case must attempt mobile layout',
  )
  assert.ok(
    ideCalls.some((call) => call.method === 'POST' && call.path.endsWith('/close')),
    'IDE case must attempt a close',
  )
  assert.ok(
    ideCalls.some((call) => call.path.includes('/environments/01/')),
    'IDE case must also reject a non-canonical environmentId',
  )
  assert.ok(isDeleted(), 'IDE case must delete the environment it created')
  assert.equal(
    calls.some((call) => call.method === 'POST' && call.path.endsWith('/archive')),
    false,
    'fixture cleanup must delete the offline Environment directly without archiving',
  )
})

test('environment fixture cleanup deletes at the current version and tolerates an already deleted card', async () => {
  // 测试意图：清理先读权威版本再直接删除；环境已不存在时不发写请求；
  // 其它 canonical 错误必须原样抛出，不能被静默吞掉。
  const created = await createEnvironmentFixture(
    {
      async call(method, path, body) {
        assert.equal(method, 'POST')
        assert.equal(path, '/api/platform/environments')
        assert.deepEqual(body.daemonConfig, {})
        return { json: { id: ENVIRONMENT_ID, version: '7', daemonConfig: body.daemonConfig } }
      },
    },
    'e2e-fixture',
    { daemonConfig: {} },
  )
  assert.equal(created.id, ENVIRONMENT_ID)
  assert.equal(created.version, '7')

  const writes = []
  const version = '9'
  await deleteEnvironmentFixture(
    {
      async call(method, path, body) {
        if (method === 'GET') {
          return { json: { id: ENVIRONMENT_ID, version } }
        }
        writes.push({ method, path, body })
        return { json: null }
      },
    },
    ENVIRONMENT_ID,
  )
  assert.deepEqual(writes.map(({ method }) => method), ['DELETE'])
  assert.ok(writes[0].path.endsWith('expectedVersion=9'), `cleanup must use current version: ${writes[0].path}`)

  let deleteCalls = 0
  await deleteEnvironmentFixture(
    {
      async call(method) {
        if (method === 'GET') {
          throw new HttpError(404, canonicalErrorBody(404, 'not_found', 'environment not found'), '/api/platform/environments/missing')
        }
        deleteCalls++
        return { json: null }
      },
    },
    ENVIRONMENT_ID,
  )
  assert.equal(deleteCalls, 0, 'an already deleted environment must not be deleted again')

  await assert.rejects(
    () =>
      deleteEnvironmentFixture(
        {
          async call() {
            throw new HttpError(409, canonicalErrorBody(409, 'version_conflict', 'version conflict'), '/api/platform/environments/conflict')
          },
        },
        ENVIRONMENT_ID,
      ),
    (error) => error instanceof HttpError && error.status === 409,
  )
})
