import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { syncBuiltinESMExports } from 'node:module'
import fs, {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  symlinkSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { randomUUID } from 'node:crypto'

import {
  MIN_SAMPLES,
  SCENARIOS,
  THRESHOLDS,
  WARMUP_SECONDS,
  evaluateScenario,
  nearestRankPercentile,
  parseArgs,
  renderReport,
  runBenchmark,
  runPhase,
  summarizeSamples,
  validateGroupCreateResponse,
  validateCatalogResponse,
  validateHealthResponse,
  validateReportRoot,
  validateTreeResponse,
  writePerformanceReports,
} from '../runner.mjs'

test('nearest-rank percentile is deterministic at the frozen boundary', () => {
  // The report states one-based ceil(p / 100 × n), so p50 of four values is rank two.
  assert.equal(nearestRankPercentile([40, 10, 30, 20], 50), 20)
  assert.equal(nearestRankPercentile([40, 10, 30, 20], 95), 40)
  assert.equal(nearestRankPercentile([40, 10, 30, 20], 99), 40)
  assert.throws(() => nearestRankPercentile([], 95), /at least one value/)
})

test('sample statistics distinguish attempted request rate from successful throughput', () => {
  const metrics = summarizeSamples(
    [
      { ok: true, durationMs: 10 },
      { ok: true, durationMs: 20 },
      { ok: false, durationMs: 30 },
      { ok: true, durationMs: 40 },
    ],
    2,
  )

  assert.equal(metrics.requests, 4)
  assert.equal(metrics.success, 3)
  assert.equal(metrics.error, 1)
  assert.equal(metrics.errorRate, 0.25)
  assert.equal(metrics.requestsPerSecond, 2)
  assert.equal(metrics.throughputRps, 1.5)
  assert.equal(metrics.elapsedSeconds, 2)
  assert.equal(metrics.p50Ms, 20)
  assert.equal(metrics.p95Ms, 40)
  assert.equal(metrics.p99Ms, 40)
  assert.equal(metrics.maxMs, 40)
})

test('large sample sets include every latency, including the slowest failed request', () => {
  const count = 250_000
  const samples = Array.from({ length: count }, (_, index) => ({
    ok: index !== 0,
    durationMs: count - index,
  }))
  const metrics = summarizeSamples(samples, 10)

  assert.equal(metrics.sampleCount, count)
  assert.equal(metrics.error, 1)
  assert.equal(metrics.p50Ms, 125_000)
  assert.equal(metrics.p95Ms, 237_500)
  assert.equal(metrics.p99Ms, 247_500)
  assert.equal(metrics.maxMs, count)
})

test('empty sample sets have no latency statistics', () => {
  const metrics = summarizeSamples([], 1)
  assert.equal(metrics.p50Ms, null)
  assert.equal(metrics.p95Ms, null)
  assert.equal(metrics.p99Ms, null)
  assert.equal(metrics.maxMs, null)
})

test('measurement rates use elapsed time after inflight workers settle', async () => {
  // Intent: an inflight request beyond the configured window must lower RPS rather than be hidden.
  // The window must outlast scheduling delays before the first deadline check: with 1 ms a loaded CI
  // runner passed the deadline first and started no request at all.
  const configuredDurationMs = 100
  const phase = await runPhase({
    operation: async () => {
      await new Promise((resolve) => setTimeout(resolve, 250))
    },
    concurrency: 1,
    durationMs: configuredDurationMs,
    stopState: { requested: false, signal: null },
    collectSamples: true,
  })

  assert.equal(phase.requestsStarted, 1)
  assert.ok(phase.elapsedMs > configuredDurationMs)
  const elapsedSeconds = phase.elapsedMs / 1_000
  const metrics = summarizeSamples(phase.samples, elapsedSeconds)
  const configuredRate = 1 / (configuredDurationMs / 1_000)
  assert.equal(metrics.elapsedSeconds, elapsedSeconds)
  assert.ok(metrics.requestsPerSecond < configuredRate)
  assert.ok(metrics.throughputRps < configuredRate)
})

test('frozen threshold values fail closed for errors, latency, throughput, and small samples', () => {
  assert.deepEqual(THRESHOLDS, {
    health: { maxErrors: 0, maxP95Ms: 250, minThroughputRps: 50, minSamples: MIN_SAMPLES },
    catalog: { maxErrors: 0, maxP95Ms: 500, minThroughputRps: 25, minSamples: MIN_SAMPLES },
    group: { maxErrors: 0, maxP95Ms: 1500, minThroughputRps: 5, minSamples: MIN_SAMPLES },
  })

  const healthy = summarizeSamples(
    Array.from({ length: MIN_SAMPLES }, () => ({ ok: true, durationMs: 1 })),
    1,
  )
  assert.equal(evaluateScenario('health', healthy).passed, false)
  assert.match(evaluateScenario('health', healthy).failures.join(' '), /throughput/)

  const slow = summarizeSamples(
    Array.from({ length: MIN_SAMPLES }, () => ({ ok: true, durationMs: 251 })),
    1,
  )
  assert.equal(evaluateScenario('health', slow).passed, false)
  assert.match(evaluateScenario('health', slow).failures.join(' '), /p95/)

  const errored = summarizeSamples(
    Array.from({ length: MIN_SAMPLES }, (_, index) => ({
      ok: index !== 0,
      durationMs: 1,
    })),
    1,
  )
  assert.equal(evaluateScenario('health', errored).passed, false)
  assert.match(evaluateScenario('health', errored).failures.join(' '), /errors/)

  const tooFew = summarizeSamples([{ ok: true, durationMs: 1 }], 1)
  assert.equal(evaluateScenario('group', tooFew).passed, false)
  assert.match(evaluateScenario('group', tooFew).failures.join(' '), /samples/)
})

const LARGE_ID = '9007199254740993'
const MAX_ID = '9223372036854775807'
const INVALID_IDS = [
  undefined, null, '', 1, '0', '01', '-1', '+1', ' 1', '1 ', '1\n', '１', '1.0', '1e0',
  '00000000-0000-4000-8000-000000000001', '9223372036854775808', '10000000000000000000',
]

test('response validators enforce health, catalog list, and Group receipt contracts', () => {
  // Lists and receipts are returned directly, not under a nested data member.
  assert.doesNotThrow(() => validateHealthResponse({ status: 200, json: { status: 'UP' } }))
  assert.throws(
    () => validateHealthResponse({ status: 200, json: { status: 'DOWN' } }),
    /must be UP/,
  )

  const catalogResponse = {
    status: 200,
    json: [{
      id: LARGE_ID,
      type: 'MODEL',
      providerName: 'offline',
      name: 'acceptance-stub',
      modelId: 'upstream-stub',
      config: {
        defaultVariant: 'default',
        variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
        limit: { context: 4096, output: 1024 },
      },
    }],
  }
  assert.equal(validateCatalogResponse(catalogResponse).length, 1)
  for (const badId of INVALID_IDS) {
    const invalid = structuredClone(catalogResponse)
    invalid.json[0].id = badId
    assert.throws(() => validateCatalogResponse(invalid), /catalog result 0\.id must be a canonical positive decimal/)
  }
  // modelId 是上游模型名称，必须存在，不能被误当作数据库身份字段拒绝。
  for (const modelId of [undefined, null, '', 123]) {
    const invalid = structuredClone(catalogResponse)
    invalid.json[0].modelId = modelId
    assert.throws(() => validateCatalogResponse(invalid), /modelId/)
  }
  assert.throws(
    () => validateCatalogResponse({ status: 200, json: {} }),
    /catalog data must be an array/,
  )
  // The dev profile seeds no models; an empty list is a valid Catalog response.
  assert.deepEqual(validateCatalogResponse({ status: 200, json: [] }), [])
  assert.equal(validateCatalogResponse({
    status: 200,
    json: [{
      id: MAX_ID,
      type: 'GROUP',
      name: 'fallback',
      group: {
        members: [{ modelName: 'acceptance-stub', variant: 'default' }],
        fallbackStatusCodes: [],
        cooldownSeconds: 0,
      },
      config: { limit: { context: 4096 } },
    }],
  }).length, 1)
  assert.throws(
    () =>
      validateCatalogResponse({
        status: 200,
        json: [{ id: '1', type: 'MODEL', providerName: 'offline', name: 'bad', modelId: 'upstream', config: {} }],
      }),
    /defaultVariant/,
  )

  for (const id of ['1', LARGE_ID, MAX_ID]) {
    const receipt = { id }
    assert.deepEqual(validateGroupCreateResponse({ status: 200, json: receipt }), receipt)
  }
  for (const id of INVALID_IDS) {
    assert.throws(
      () => validateGroupCreateResponse({ status: 200, json: { id } }),
      /group create id must be a canonical positive decimal/,
    )
  }
  assert.throws(() => validateGroupCreateResponse({ status: 201, json: { id: LARGE_ID } }), /expected HTTP 200/)
  for (const extra of [{ kind: 'GROUP' }, { revision: '0' }, { treeVersion: '1' }]) {
    assert.throws(
      () => validateGroupCreateResponse({ status: 200, json: { id: LARGE_ID, ...extra } }),
      /must return only id/,
    )
  }
})

test('benchmark setup requires a versionless directory with both flat arrays', () => {
  const tree = { groups: [], sessions: [] }
  assert.deepEqual(validateTreeResponse({ status: 200, json: tree }), tree)
  assert.throws(() => validateTreeResponse({ status: 404, json: tree }), /expected HTTP 200/)
  for (const json of [{ ...tree, treeVersion: '0' }, { groups: [] }, { ...tree, sessions: {} }]) {
    assert.throws(() => validateTreeResponse({ status: 200, json }), /only flat groups and sessions arrays/)
  }
})

test('CLI rejects illegal duration, threshold overrides, unsafe roots, and symlink paths', () => {
  const repoRoot = mkdtempSync(path.join(tmpdir(), 'performance-cli-repo-'))
  const outside = mkdtempSync(path.join(tmpdir(), 'performance-cli-outside-'))
  const link = path.join(repoRoot, 'link')
  symlinkSync(outside, link, 'dir')
  try {
    assert.equal(parseArgs(['--duration-seconds', '5'], { cwd: repoRoot, repoRoot }).durationSeconds, 5)
    assert.equal(
      parseArgs(['--skip-build'], { cwd: repoRoot, repoRoot }).skipBuild,
      true,
    )
    assert.throws(
      () => parseArgs(['--duration-seconds', '0'], { cwd: repoRoot, repoRoot }),
      /between 1 and 120/,
    )
    assert.throws(
      () => parseArgs(['--duration-seconds', '121'], { cwd: repoRoot, repoRoot }),
      /between 1 and 120/,
    )
    assert.throws(
      () => parseArgs(['--duration-seconds', '1.5'], { cwd: repoRoot, repoRoot }),
      /integer/,
    )
    assert.throws(
      () => parseArgs(['--threshold', 'health.p95=999'], { cwd: repoRoot, repoRoot }),
      /unknown argument/,
    )
    assert.throws(() => validateReportRoot('/', { repoRoot }), /filesystem root/)
    assert.throws(() => validateReportRoot(repoRoot, { repoRoot }), /repository root/)
    assert.throws(() => validateReportRoot(link, { repoRoot }), /symlink/)
  } finally {
    rmSync(repoRoot, { recursive: true, force: true })
    rmSync(outside, { recursive: true, force: true })
  }
})

test('report writer creates timestamped and latest summary/report files', (t) => {
  const reportRoot = mkdtempSync(path.join(tmpdir(), 'performance-report-'))
  const summary = {
    runId: '20260825T000000Z-test',
    status: 'pass',
    purpose: 'Machine-local free regression baseline; not capacity planning.',
    commit: 'abc123',
    startedAt: '2026-08-25T00:00:00.000Z',
    finishedAt: '2026-08-25T00:00:01.000Z',
    runtime: { jdk: 'JDK 21', node: 'v24', docker: 'Docker' },
    host: {
      cpuCount: 1,
      cpuModel: 'test CPU',
      totalMemoryBytes: 100,
      freeMemoryBytes: 50,
    },
    image: { reference: 'test:image', id: 'sha256:test' },
    parameters: {
      baseUrl: 'http://127.0.0.1:18088',
      durationSeconds: 1,
      warmupSeconds: WARMUP_SECONDS,
      requestTimeoutMs: 5000,
      reportRoot,
      skipBuild: true,
      concurrency: { health: 16, catalog: 16, group: 4 },
    },
    isolation: {
      composeFile: 'deploy/test/compose.yaml',
      profile: 'app',
      services: ['postgres', 'minio', 'minio-init', 'http-mock', 'app'],
      realProvider: false,
      daemon: false,
    },
    thresholds: THRESHOLDS,
    scenarios: SCENARIOS.map((scenario) => ({
      ...scenario,
      durationSeconds: 1,
      actualMeasurementSeconds: 1.25,
      metrics: {
        sampleCount: MIN_SAMPLES,
        requests: MIN_SAMPLES,
        success: MIN_SAMPLES,
        error: 0,
        errorRate: 0,
        requestsPerSecond: 100,
        throughputRps: 100,
        p50Ms: 1,
        p95Ms: 1,
        p99Ms: 1,
        maxMs: 1,
        durationSeconds: 1.25,
        elapsedSeconds: 1.25,
      },
      gate: { passed: true, failures: [] },
      status: 'pass',
    })),
    interrupted: null,
    runError: null,
  }
  try {
    const report = writePerformanceReports({ reportRoot, summary })
    assert.ok(existsSync(path.join(report.runDir, 'summary.json')))
    assert.ok(existsSync(path.join(report.runDir, 'report.md')))
    assert.ok(existsSync(path.join(report.latestDir, 'summary.json')))
    assert.equal(readFileSync(path.join(report.latestDir, 'summary.json'), 'utf8').includes('"status": "pass"'), true)
    assert.match(
      readFileSync(path.join(report.runDir, 'report.md'), 'utf8'),
      /Configured \(s\).*Actual measurement \(s\)/,
    )
    const reportText = readFileSync(path.join(report.runDir, 'report.md'), 'utf8')
    assert.match(reportText, /persist until isolated test database\/volume cleanup/)
    assert.match(reportText, /empty-array serialization, not non-empty model serialization/)
    assert.match(reportText, /\| group \| 1\.00 \| 1\.25 \|/)

    const next = { ...summary, runId: '20260825T000001Z-test' }
    const archive = path.join(reportRoot, next.runId)
    const copy = t.mock.method(fs, 'cpSync', (src, dest) => {
      fs.mkdirSync(dest, { recursive: true })
      fs.copyFileSync(path.join(src, 'summary.json'), path.join(dest, 'summary.json'))
      throw new Error('interrupted report copy')
    })
    try {
      syncBuiltinESMExports()
      assert.throws(() => writePerformanceReports({ reportRoot, summary: next }), /interrupted report copy/)
    } finally {
      copy.mock.restore()
      syncBuiltinESMExports()
    }
    assert.deepEqual(JSON.parse(readFileSync(path.join(archive, 'summary.json'), 'utf8')), next)
    assert.equal(readFileSync(path.join(archive, 'report.md'), 'utf8'), renderReport(next))
    for (const file of ['summary.json', 'report.md']) {
      assert.deepEqual(readFileSync(path.join(report.latestDir, file)), readFileSync(path.join(report.runDir, file)))
    }
    assert.equal(readFileSync(path.join(reportRoot, 'LATEST_RUN.txt'), 'utf8'), `${summary.runId}\n`)
    assert.deepEqual(fs.readdirSync(reportRoot).sort(), [summary.runId, next.runId, 'LATEST_RUN.txt', 'latest'].sort())
  } finally {
    rmSync(reportRoot, { recursive: true, force: true })
  }
})

test(
  'one-second local fake integration runs all fixed scenarios and retains created Chat Space groups',
  { timeout: 30_000 },
  async () => {
    const reportRoot = mkdtempSync(path.join(tmpdir(), 'performance-fake-report-'))
    const session = `studio_session=${randomUUID()}`
    const identity = { id: '1', username: 'kkstudio', role: 'ADMIN', profile: null }
    const spaces = new Map()
    let nextId = BigInt(LARGE_ID)
    const violations = []
    let loginCount = 0
    let pendingSpace
    let firstWrites = 0
    // Hold the first write in each space until all four workers are active.
    let releaseFirstWrites
    const allWorkersActive = new Promise((resolve) => { releaseFirstWrites = resolve })
    const server = createServer(async (request, response) => {
      const { method, url, headers } = request
      try {
        if (method === 'GET' && url === '/actuator/health') {
          assert.equal(headers.cookie, undefined)
          return sendJson(response, 200, { status: 'UP' })
        }
        if (method === 'POST') {
          assert.equal(headers.origin, baseUrl)
          assert.equal(headers['content-type'], 'application/json')
        }
        if (method === 'POST' && url === '/api/auth/login') {
          assert.deepEqual(JSON.parse(await readRequestBody(request)), { username: 'kkstudio', password: 'kkstudio' })
          assert.equal(++loginCount, 1)
          response.setHeader('Set-Cookie', `${session}; Path=/; HttpOnly; SameSite=Strict`)
          return sendJson(response, 200, identity)
        }
        assert.equal(loginCount, 1)
        assert.equal(headers.cookie, session)
        if (method === 'GET' && url === '/api/platform/models') {
          return sendJson(response, 200, [])
        }
        if (method === 'POST' && url === '/api/chat-spaces') {
          assert.equal(firstWrites, 0, 'setup must finish before any Group create')
          assert.equal(pendingSpace, undefined, 'the previous Chat Space must already be provisioned')
          const { title, ...extra } = JSON.parse(await readRequestBody(request))
          assert.deepEqual(extra, {})
          assert.match(title, /^performance-/)
          assert.equal(headers['idempotency-key'], undefined, 'Chat Space creation does not require idempotency')
          const id = String(nextId++)
          pendingSpace = id
          spaces.set(id, { title, creates: 0, inflight: false, treeReads: 0 })
          return sendJson(response, 200, { id, title, version: '0' })
        }
        const [, spaceId, resource] = url.match(/^\/api\/chat-spaces\/([^/]+)\/(tree|groups)$/) ?? []
        const space = spaces.get(spaceId)
        assert.ok(space, `unexpected ${method} ${url}`)
        if (method === 'GET' && resource === 'tree') {
          assert.equal(spaceId, pendingSpace)
          assert.equal(++space.treeReads, 1)
          pendingSpace = undefined
          return sendJson(response, 200, { groups: [], sessions: [] })
        }
        assert.equal(method, 'POST')
        assert.equal(resource, 'groups')
        assert.equal(space.treeReads, 1)
        assert.equal(space.inflight, false, 'writes to each Chat Space must be serial')
        space.inflight = true
        assert.equal(headers['idempotency-key'], undefined, 'Group creation has no request key')
        assert.deepEqual(JSON.parse(await readRequestBody(request)), {
          parentId: null,
          name: `${space.title}-${space.creates}`,
        })
        if (space.creates === 0) {
          if (++firstWrites === 4) releaseFirstWrites()
          await allWorkersActive
        }
        space.inflight = false
        space.creates += 1
        return sendJson(response, 200, { id: String(nextId++) })
      } catch (error) {
        violations.push(error)
        sendJson(response, 400, { title: 'Unexpected benchmark request' })
      }
    })

    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
    const baseUrl = `http://127.0.0.1:${server.address().port}`
    try {
      const result = await runBenchmark({
        baseUrl,
        durationSeconds: 1,
        reportRoot,
        startupTimeoutMs: 2_000,
        runtimeMetadata: {
          commit: 'fake-commit',
          jdk: 'fake-jdk',
          node: process.version,
          docker: 'fake-docker',
          host: {
            cpuCount: 1,
            cpuModel: 'fake CPU',
            totalMemoryBytes: 100,
            freeMemoryBytes: 50,
          },
          image: { reference: 'fake:image', id: 'fake-image' },
        },
      })
      assert.deepEqual(violations, [])
      assert.equal(result.summary.status, 'pass')
      const groupScenario = result.summary.scenarios.find((scenario) => scenario.id === 'group')
      assert.equal(groupScenario.name, 'Group create transaction')
      assert.equal(groupScenario.path, '/api/chat-spaces/{spaceId}/groups')
      assert.equal(spaces.size, 4)
      assert.equal(firstWrites, 4)
      assert.equal(spaces.size, 4, 'each worker gets an isolated Chat Space')
      const creates = [...spaces.values()].reduce((sum, space) => sum + space.creates, 0)
      assert.equal(groupScenario.warmup.error, 0)
      // Chat Space creation and tree reads do not contribute to either timed phase.
      assert.equal(creates, groupScenario.warmup.requests + groupScenario.metrics.requests)
      assert.equal(creates, groupScenario.warmup.success + groupScenario.metrics.success)
      assert.equal('cleanup' in result.summary, false)
      assert.equal(result.summary.scenarios.length, 3)
      for (const scenario of result.summary.scenarios) {
        assert.ok(scenario.metrics.requests >= MIN_SAMPLES, scenario.id)
        assert.equal(scenario.metrics.error, 0, scenario.id)
        assert.equal(scenario.status, 'pass', scenario.id)
        assert.equal(scenario.metrics.elapsedSeconds, scenario.actualMeasurementSeconds, scenario.id)
        assert.ok(
          scenario.actualMeasurementSeconds >= scenario.durationSeconds,
          scenario.id,
        )
      }
      for (const file of ['report.md', 'summary.json']) {
        assert.equal(readFileSync(path.join(result.latestDir, file), 'utf8').includes(session), false)
      }
    } finally {
      releaseFirstWrites()
      await new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve())))
      rmSync(reportRoot, { recursive: true, force: true })
    }
  },
)

function sendJson(response, status, payload) {
  const body = JSON.stringify(payload)
  response.writeHead(status, {
    'Content-Type': 'application/json',
    'Content-Length': Buffer.byteLength(body),
  })
  response.end(body)
}

function readRequestBody(request) {
  return new Promise((resolve, reject) => {
    let body = ''
    request.setEncoding('utf8')
    request.on('data', (chunk) => {
      body += chunk
    })
    request.on('end', () => resolve(body))
    request.on('error', reject)
  })
}
