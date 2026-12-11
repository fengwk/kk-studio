import { assert, cid, expectHttpError } from '../lib/http.mjs'
import { createEnvironmentFixture, deleteEnvironmentFixture } from '../lib/fixtures.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

/**
 * IDE 视图身份：固定规范小写 UUID。
 *
 * <p>本组用例只验证“前置条件不满足时明确拒绝”的语义：既不建立真实浏览器会话，也不依赖任何 Daemon 或模型，
 * 因此可以在免费 L1 矩阵里稳定复现。
 */
const IDE_VIEW_ID = '11111111-1111-4111-8111-111111111111'
const IDE_BROWSER_SESSION_ID = '22222222-2222-4222-8222-222222222222'
const IDE_EVENT_NODE_ID = '33333333-3333-4333-8333-333333333333'
const IDE_CONNECTION_ID = '44444444-4444-4444-8444-444444444444'
const IDE_CLAIM_ID = '55555555-5555-4555-8555-555555555555'
const IDE_DAEMON_INSTANCE_ID = '66666666-6666-4666-8666-666666666666'
const IDE_RECOVERY_CLAIM_ID = '77777777-7777-4777-8777-777777777777'

/**
 * canonical problem 断言：状态、code 与 reason 由 expectHttpError 按产品抛出处的契约锁定。
 *
 * <p>这里只补信封元数据；只看状态码不足以证明契约，机器码才是分支依据。
 */
function assertProblemEnvelope(error) {
  let body = null
  try {
    body = JSON.parse(error.body)
  } catch {
    body = null
  }
  assert(body && typeof body === 'object', `error body must be a problem object: ${error.body}`)
  assert(body.type === 'about:blank' && typeof body.title === 'string', `invalid problem metadata: ${error.body}`)
  return body
}

registerCase({
  id: 'environment.runtime_absent_unavailable',
  level: 'L1',
  title: 'Environment 运行快照缺失时明确 unavailable，不伪造空快照',
  docs: 'GET /api/platform/environments/{id}/runtime 在没有本代 READY 快照（无 READY owner 路由）时返回 409 unavailable + ENVIRONMENT_UNAVAILABLE，响应不含 revision/daemonVersion/update 等运行快照字段，绝不伪造 update=null 的假快照；非 canonical environmentId 返回 400 validation；用例创建的 Environment 在结束时按权威 version 清理',
  async run(ctx) {
    const environment = await createEnvironmentFixture(ctx, `e2e-runtime-absent-${cid().slice(0, 8)}`)

    try {
      const error = await expectHttpError(
        () => ctx.call('GET', `/api/platform/environments/${encodeURIComponent(environment.id)}/runtime`),
        { status: 409, code: 'unavailable', reason: 'ENVIRONMENT_UNAVAILABLE' },
      )
      assertProblemEnvelope(error)
      assert(
        !/"revision"\s*:/.test(error.body),
        `runtime absence must not fabricate a revision: ${error.body}`,
      )
      assert(
        !/"daemonVersion"\s*:/.test(error.body),
        `runtime absence must not fabricate a daemon version: ${error.body}`,
      )
      assert(
        !/"update"\s*:/.test(error.body),
        `runtime absence must not fabricate an update slot: ${error.body}`,
      )

      // 非 canonical environmentId 在进入服务之前即被拒绝，不落到运行快照读取。
      const invalid = await expectHttpError(
        () => ctx.call('GET', '/api/platform/environments/not-a-uuid/runtime'),
        { status: 400, code: 'validation' },
      )
      assertProblemEnvelope(invalid)
    } finally {
      await deleteEnvironmentFixture(ctx, environment.id)
    }
  },
})

registerCase({
  id: 'environment.ide_view_no_ready_owner_rejected',
  level: 'L1',
  title: 'IDE 视图在没有 READY owner 时明确拒绝，不伪造绑定',
  docs: '在新建 Environment 上先以 runtime 的 409 unavailable + ENVIRONMENT_UNAVAILABLE 确认没有 READY 快照，再验证 IDE 视图集合读取（无 query）、打开无目录视图、仅带实例围栏的纯读对账、切换目录、终端、移动布局和关闭均返回 409 unavailable + DAEMON_NOT_READY，且不伪造视图或绑定；非 canonical environmentId 返回 400 validation；结束时按权威 version 清理。本用例只证明无 owner 路由拒绝，不证明 exact-intent 强制校验；READY owner 下的精确意图校验由生产链路集成测试验收',
  async run(ctx) {
    const environment = await createEnvironmentFixture(ctx, `e2e-ide-no-owner-${cid().slice(0, 8)}`)
    const viewsPath = `/api/ide/environments/${encodeURIComponent(environment.id)}/views`
    const openViewPath = `${viewsPath}/${IDE_VIEW_ID}`
    const openBody = {
      action: 'create',
      browserSessionId: IDE_BROWSER_SESSION_ID,
      eventNodeId: IDE_EVENT_NODE_ID,
      connectionId: IDE_CONNECTION_ID,
      claimId: IDE_CLAIM_ID,
      intentRevision: '1',
    }

    try {
      // Establish the ownerless precondition explicitly before exercising IDE owner routing.
      const runtimeError = await expectHttpError(
        () =>
          ctx.call(
            'GET',
            `/api/platform/environments/${encodeURIComponent(environment.id)}/runtime`,
          ),
        { status: 409, code: 'unavailable', reason: 'ENVIRONMENT_UNAVAILABLE' },
      )
      assertProblemEnvelope(runtimeError)

      const listError = await expectHttpError(
        () => ctx.call('GET', viewsPath),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(listError)

      const openError = await expectHttpError(
        () => ctx.call('PUT', openViewPath, openBody),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(openError)
      assert(
        !/"entryUrl"\s*:/.test(openError.body) && !/"bindingEpoch"\s*:/.test(openError.body),
        `rejected open must not fabricate a view binding: ${openError.body}`,
      )
      const recoverError = await expectHttpError(
        () => ctx.call('PUT', openViewPath, {
          ...openBody,
          action: 'recover',
          claimId: IDE_RECOVERY_CLAIM_ID,
          intentRevision: '2',
          originalClaimId: IDE_CLAIM_ID,
          originalEventNodeId: IDE_EVENT_NODE_ID,
          originalConnectionId: IDE_CONNECTION_ID,
          expectedDaemonInstanceId: IDE_DAEMON_INSTANCE_ID,
        }),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(recoverError)

      // 没有 READY owner 时，目录切换、终端聚焦与关闭同样由路由拒绝。
      const directoryError = await expectHttpError(
        () =>
          ctx.call('PUT', `${viewsPath}/${IDE_VIEW_ID}/directory`, {
            browserSessionId: IDE_BROWSER_SESSION_ID,
            bindingEpoch: '1',
            expectedDaemonInstanceId: IDE_DAEMON_INSTANCE_ID,
            directory: '/workspace/subdir',
          }),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(directoryError)

      const terminalError = await expectHttpError(
        () =>
          ctx.call('POST', `${viewsPath}/${IDE_VIEW_ID}/focus-terminal`, {
            browserSessionId: IDE_BROWSER_SESSION_ID,
            bindingEpoch: '1',
            expectedDaemonInstanceId: IDE_DAEMON_INSTANCE_ID,
          }),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(terminalError)

      const mobileError = await expectHttpError(
        () => ctx.call('POST', `${viewsPath}/${IDE_VIEW_ID}/apply-mobile-layout`, {
          browserSessionId: IDE_BROWSER_SESSION_ID,
          bindingEpoch: '1',
          expectedDaemonInstanceId: IDE_DAEMON_INSTANCE_ID,
        }),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(mobileError)

      const closeError = await expectHttpError(
        () =>
          ctx.call('POST', `${viewsPath}/${IDE_VIEW_ID}/close`, {
            browserSessionId: IDE_BROWSER_SESSION_ID,
            bindingEpoch: '1',
            expectedDaemonInstanceId: IDE_DAEMON_INSTANCE_ID,
            discard: true,
          }),
        { status: 409, code: 'unavailable', reason: 'DAEMON_NOT_READY' },
      )
      assertProblemEnvelope(closeError)

      // 非 canonical environmentId 在进入路由判定之前即被拒绝。
      const invalid = await expectHttpError(
        () => ctx.call('PUT', `/api/ide/environments/not-a-uuid/views/${IDE_VIEW_ID}`, openBody),
        { status: 400, code: 'validation' },
      )
      assertProblemEnvelope(invalid)
    } finally {
      await deleteEnvironmentFixture(ctx, environment.id)
    }
  },
})
