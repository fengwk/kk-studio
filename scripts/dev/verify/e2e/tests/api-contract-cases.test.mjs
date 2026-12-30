import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import test from 'node:test'

import { providerCreateBody, providerUpdateBody } from '../lib/fixtures.mjs'
import { ALL_CASES, getCase } from '../run-matrix.mjs'

const RUN_MATRIX = fileURLToPath(new URL('../run-matrix.mjs', import.meta.url))
const DEFERRED_OUTPUT_FIXTURE = fileURLToPath(
  new URL('./fixtures/deferred-output.mjs', import.meta.url),
)

const FREE_L1_CASES = [
  'crud.provider.http_retry_override',
  'settings.system_contract_cas',
]

test('provider HTTP retry and builtin Agent contracts are registered as free L1 cases', () => {
  // 测试意图：这些是零模型成本的 API 契约回归，必须注册为 L1 且无 real/tools 依赖，
  // 才能进入默认免费矩阵。
  for (const id of FREE_L1_CASES) {
    const caseDef = getCase(id)
    assert.ok(caseDef, `case ${id} should be found via getCase`)
    assert.ok(
      ALL_CASES.some((c) => c.id === id),
      `case ${id} should be present in ALL_CASES`,
    )
    assert.equal(caseDef.level, 'L1', `case ${id} level must be L1`)
    assert.deepEqual(Array.from(caseDef.requires), [], `case ${id} requires must be empty`)
  }
})

test('providerUpdateBody builds the editable PUT body without name and preserves override states', () => {
  // 测试意图：Provider PUT 的身份在 path，请求体携带 `name` 会被严格反序列化拒绝；覆盖三态通过
  // 是否出现 `modelHttpRetryStatusCodes` 键表达（省略 / null / 数组），helper 不得擅自注入该键。
  const base = providerUpdateBody()
  assert.equal(Object.hasOwn(base, 'name'), false, 'PUT body must not carry the resource name')
  assert.deepEqual(Object.keys(base).sort(), [
    'baseUrl',
    'credential',
    'description',
    'modelCallIdleTimeoutMillis',
    'modelCallTimeoutMillis',
  ])
  assert.equal(Object.hasOwn(base, 'modelHttpRetryStatusCodes'), false, 'omitted override must be absent')
  assert.deepEqual(base.credential, { operation: 'KEEP' }, 'KEEP must preserve the stored secret')
  assert.equal(base.modelCallTimeoutMillis, '1800000')
  assert.equal(base.modelCallIdleTimeoutMillis, '120000')

  assert.deepEqual(providerUpdateBody({ modelHttpRetryStatusCodes: [500, 503] }).modelHttpRetryStatusCodes, [
    500,
    503,
  ])
  assert.equal(providerUpdateBody({ modelHttpRetryStatusCodes: null }).modelHttpRetryStatusCodes, null)
  assert.deepEqual(providerUpdateBody({ modelHttpRetryStatusCodes: [] }).modelHttpRetryStatusCodes, [])

  const created = providerCreateBody('suffix')
  assert.equal(created.name, 'e2e-provider-suffix')
  assert.equal(created.modelCallTimeoutMillis, '1800000')
  assert.equal(created.modelCallIdleTimeoutMillis, '120000')
  assert.deepEqual(
    created.credential,
    { operation: 'SET', value: 'sk-e2e-test' },
    'provider create only accepts SET credentials',
  )
  assert.equal(Object.hasOwn(created, 'modelHttpRetryStatusCodes'), false)
})

test('settings contract accepts an empty existing HTTP retry list without mutating it on failure', async () => {
  const before = {
    version: '0',
    createdAt: 1767225600000,
    updatedAt: 1767225600000,
    tool: {},
    aiRuntime: { retryBaseDelayMillis: '2500', modelHttpRetryStatusCodes: [] },
    environment: {},
    backendNetwork: { proxyUrl: null, noProxyHosts: '', allowedPrivateDestinations: '127.0.0.1' },
    storageMedia: {
      uploadExpiresSeconds: '3600',
      s3PresignDefaultExpiresSeconds: '900',
      s3PresignMaxExpiresSeconds: '3600',
      mediaProcessTimeoutMillis: '60000',
      thumbnailMaxDimension: 1024,
      thumbnailQuality: 80,
      imageTier: '720P',
      maxImagesPerRequest: 20,
    },
    mux: { stunUrls: [], daemonUdpPort: 3478 },
    advanced: {},
  }
  const mutationError = new Error('synthetic update failure')
  let puts = 0
  const ctx = {
    async call(method, path, body) {
      if (path === '/api/platform/settings/image-input') {
        assert.equal(method, 'GET')
        return { json: { maxImagesPerRequest: before.storageMedia.maxImagesPerRequest } }
      }
      assert.equal(path, '/api/platform/settings')
      if (method === 'GET') return { json: structuredClone(before) }
      assert.equal(method, 'PUT')
      puts++
      assert.equal(body.backendNetwork.allowedPrivateDestinations, before.backendNetwork.allowedPrivateDestinations)
      throw mutationError
    },
  }
  await assert.rejects(getCase('settings.system_contract_cas').run(ctx), (error) => error === mutationError)
  assert.equal(puts, 1, 'empty existing list must pass validation and reach the CAS update')
  assert.deepEqual(before.aiRuntime.modelHttpRetryStatusCodes, [])

  // The first write commits but loses its response; another writer then changes only the allowlist.
  let current = structuredClone(before)
  const writes = []
  await assert.rejects(getCase('settings.system_contract_cas').run({
    async call(method, route, body) {
      if (route.endsWith('/image-input')) return ctx.call(method, route)
      if (method === 'GET') return { json: structuredClone(current) }
      writes.push(body.expectedVersion)
      current.backendNetwork = structuredClone(body.backendNetwork)
      current.aiRuntime = structuredClone(body.aiRuntime)
      if (writes.length === 1) {
        current.version = '2'
        current.backendNetwork.allowedPrivateDestinations = '127.0.0.2'
        throw mutationError
      }
      current.version = '3'
      return { json: current }
    },
  }), error => error === mutationError)
  assert.deepEqual(writes, ['0', '2'])
  assert.deepEqual(current.backendNetwork, { ...before.backendNetwork, allowedPrivateDestinations: '127.0.0.2' })
  assert.deepEqual(current.aiRuntime, before.aiRuntime)

  // 精确字段契约在更新前拒绝顶层与 section 的未知成员。
  for (const invalid of [
    { ...before, unexpected: true },
    { ...before, storageMedia: { ...before.storageMedia, unexpected: true } },
  ]) {
    await assert.rejects(
      getCase('settings.system_contract_cas').run({
        async call(method) {
          assert.equal(method, 'GET')
          return { json: invalid }
        },
      }),
      /fields must be/,
    )
  }
})

test('tool catalog case requires exactly the eight selectable tools with public fields', async () => {
  // 工具目录必须精确等于 BuiltinToolCatalog 的 8 个 SELECTABLE 工具，不多不少。
  const entries = [
    'ask_user', 'edit', 'find', 'grep', 'read', 'shell', 'task', 'write',
  ].map((name) => ({ name, description: `${name} description` }))
  const run = (tools) => getCase('catalog.internal_tools_hidden').run({
    async call() { return { json: tools } },
  })
  await run(entries)
  await run([...entries].reverse())
  await assert.rejects(run(entries.slice(1)), /incorrect tool visibility/)
  await assert.rejects(run([...entries, { name: 'job_list', description: 'internal' }]), /incorrect tool visibility/)
  await assert.rejects(run([...entries, { name: 'job_cancel', description: 'internal' }]), /incorrect tool visibility/)
  await assert.rejects(run([...entries, { name: 'plugin_tool', description: 'plugin' }]), /incorrect tool visibility/)
  await assert.rejects(run(entries.map((entry, index) => (index === 0 ? { ...entry, unexpected: true } : entry))), /fields must be/)
})

test('run-matrix --list/--docs execute fully offline and include the new contract cases', () => {
  // 测试意图：矩阵列举是纯进程内的静态入口，不启动服务、不发网络请求；新增 case 必须出现在
  // 两个入口的输出中，且逐条列出的 case 数与报告的注册总数自洽。
  for (const flag of ['--list', '--docs']) {
    const result = spawnSync(process.execPath, [RUN_MATRIX, flag], { encoding: 'utf8' })
    assert.equal(result.status, 0, `${flag} exited ${result.status}: ${result.stderr}`)
    assert.equal(result.stderr, '', `${flag} must not write to stderr: ${result.stderr}`)
    for (const id of FREE_L1_CASES) {
      assert.ok(result.stdout.includes(id), `${flag} output must include ${id}`)
    }
    const caseLines = result.stdout
      .split('\n')
      .filter((line) => /^\[L\d\] /.test(line))
    const totalMatch = result.stdout.match(/Total registered: (\d+)/)
    assert.ok(totalMatch, `${flag} output must report Total registered`)
    assert.equal(
      Number(totalMatch[1]),
      caseLines.length,
      `${flag} enumerated cases must match the reported total`,
    )
  }
})

test('run-matrix drains deferred stdout/stderr before exiting', () => {
  // 测试意图：预加载夹具把 stdout/stderr 写入推迟到定时器（模拟真实管道下的异步写入），
  // 入口必须在退出前 drain 这些 pending 写入，避免直接 process.exit 截断尾部 case 或吞掉错误输出。
  for (const flag of ['--list', '--docs']) {
    const result = spawnSync(
      process.execPath,
      ['--import', DEFERRED_OUTPUT_FIXTURE, RUN_MATRIX, flag],
      { encoding: 'utf8' },
    )
    assert.equal(result.status, 0, `${flag} exited ${result.status}: ${result.stderr}`)
    assert.equal(result.stderr, '', `${flag} must not write to stderr: ${result.stderr}`)
    for (const id of FREE_L1_CASES) {
      assert.ok(result.stdout.includes(id), `${flag} output must include ${id}`)
    }
    const caseLines = result.stdout.split('\n').filter((line) => /^\[L\d\] /.test(line))
    const totalMatch = result.stdout.match(/Total registered: (\d+)/)
    assert.ok(totalMatch, `${flag} output must report Total registered`)
    assert.equal(
      Number(totalMatch[1]),
      caseLines.length,
      `${flag} enumerated cases must match the reported total`,
    )
  }

  // 未知参数路径同样走自然退出：exit 2、错误写入 stderr，且不产生 stdout。
  const bogus = '--bogus-flag'
  const result = spawnSync(
    process.execPath,
    ['--import', DEFERRED_OUTPUT_FIXTURE, RUN_MATRIX, bogus],
    { encoding: 'utf8' },
  )
  assert.equal(result.status, 2, `unknown arg must exit 2: ${result.stderr}`)
  assert.equal(result.stdout, '', 'unknown arg must not write to stdout')
  assert.ok(result.stderr.includes('Error: unknown arg'), result.stderr)
  assert.ok(result.stderr.includes(bogus), result.stderr)
})
