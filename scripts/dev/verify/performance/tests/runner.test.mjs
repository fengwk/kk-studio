import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import {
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
  runBenchmark,
  runPhase,
  summarizeSamples,
  validateCanvasCreateResponse,
  validateCatalogResponse,
  validateHealthResponse,
  validateReportRoot,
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

test('measurement rates use elapsed time after inflight workers settle', async () => {
  // Intent: an inflight request beyond the configured window must lower RPS rather than be hidden.
  const configuredDurationMs = 1
  const phase = await runPhase({
    operation: async () => {
      await new Promise((resolve) => setTimeout(resolve, 20))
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
    canvas: { maxErrors: 0, maxP95Ms: 1500, minThroughputRps: 5, minSamples: MIN_SAMPLES },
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
  assert.equal(evaluateScenario('canvas', tooFew).passed, false)
  assert.match(evaluateScenario('canvas', tooFew).failures.join(' '), /samples/)
})

test('response validators enforce health, catalog list, and Canvas receipt contracts', () => {
  // Lists and receipts are returned directly, not under a nested data member.
  assert.doesNotThrow(() => validateHealthResponse({ status: 200, json: { status: 'UP' } }))
  assert.throws(
    () => validateHealthResponse({ status: 200, json: { status: 'DOWN' } }),
    /must be UP/,
  )

  const catalogResponse = {
    status: 200,
    json: [{
      type: 'MODEL',
      providerName: 'offline',
      name: 'acceptance-stub',
      modelId: 'upstream-stub',
      config: {
        defaultVariant: 'default',
        variants: [{ id: 'default', promptCacheRetention: 'NONE' }],
        limit: { context: 4096 },
      },
    }],
  }
  assert.equal(validateCatalogResponse(catalogResponse).length, 1)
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
  // The canvas-test profile seeds no models; an empty list is a valid Catalog response.
  assert.deepEqual(validateCatalogResponse({ status: 200, json: [] }), [])
  assert.equal(validateCatalogResponse({
    status: 200,
    json: [{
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
        json: [{ type: 'MODEL', providerName: 'offline', name: 'bad', modelId: 'upstream', config: {} }],
      }),
    /defaultVariant/,
  )

  const id = '00000000-0000-4000-8000-000000000001'
  const receipt = { kind: 'CANVAS', id, treeVersion: '1' }
  assert.deepEqual(validateCanvasCreateResponse({ status: 200, json: receipt }), receipt)
  assert.throws(() => validateCanvasCreateResponse({ status: 201, json: receipt }), /expected HTTP 200/)
  for (const [patch, expected] of [
    [{ kind: 'SESSION' }, /kind=CANVAS/],
    [{ revision: '0' }, /only/],
    [{ id: 'bad' }, /canonical UUID/],
    [{ treeVersion: undefined }, /treeVersion/],
    [{ treeVersion: '01' }, /treeVersion/],
    [{ treeVersion: 1 }, /treeVersion/],
  ]) {
    assert.throws(
      () => validateCanvasCreateResponse({ status: 200, json: { ...receipt, ...patch } }),
      expected,
    )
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

test('report writer creates timestamped and latest summary/report files', () => {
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
      concurrency: { health: 16, catalog: 16, canvas: 4 },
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
    assert.match(reportText, /not comparable to the former create\+delete workload/)
  } finally {
    rmSync(reportRoot, { recursive: true, force: true })
  }
})

test(
  'one-second local fake integration runs all fixed scenarios and retains created canvases',
  { timeout: 30_000 },
  async () => {
    const reportRoot = mkdtempSync(path.join(tmpdir(), 'performance-fake-report-'))
    const session = `studio_session=${randomUUID()}`
    const userId = randomUUID()
    const identity = { id: userId, username: 'kkstudio', role: 'ADMIN', profile: null }
    const spaces = new Map()
    const keys = new Set()
    const violations = []
    let loginCount = 0
    let pendingWorkspace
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
        if (method === 'POST') {
          const key = headers['idempotency-key']
          assert.match(key, /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/)
          assert.equal(keys.has(key), false, 'each logical write gets a fresh key')
          keys.add(key)
        }
        if (method === 'POST' && url === '/api/admin/workspaces') {
          assert.equal(firstWrites, 0, 'setup must finish before any Canvas create')
          assert.equal(pendingWorkspace, undefined, 'the previous workspace must already be provisioned')
          const { title, rootFolderName, ...extra } = JSON.parse(await readRequestBody(request))
          assert.deepEqual(extra, {})
          assert.match(title, /^performance-/)
          assert.ok(rootFolderName)
          const id = randomUUID()
          pendingWorkspace = id
          spaces.set(id, {
            identityRead: false,
            assigned: false,
            folder: { id: randomUUID(), name: rootFolderName, children: [], resources: [] },
            version: 0,
            inflight: false,
            treeReads: 0,
          })
          return sendJson(response, 200, {
            id, title, version: '0', archivedAt: null,
            defaultAgentName: null, defaultEnvironmentId: null, defaultYoloEnabled: false,
          })
        }
        if (method === 'GET' && url === '/api/auth/me') {
          const space = spaces.get(pendingWorkspace)
          assert.ok(space, 'create before reading the current identity')
          assert.equal(space.identityRead, false)
          space.identityRead = true
          return sendJson(response, 200, identity)
        }
        if (method === 'PUT') {
          const space = spaces.get(pendingWorkspace)
          assert.equal(url, `/api/admin/workspaces/${pendingWorkspace}/members/${userId}`)
          assert.equal(headers.origin, baseUrl)
          assert.equal(await readRequestBody(request), '')
          assert.ok(space?.identityRead, 'read the identity before assignment')
          assert.equal(space.assigned, false)
          space.assigned = true
          return response.writeHead(204).end()
        }
        const [, workspaceId, resource] = url.match(/^\/api\/workspaces\/([^/]+)\/(tree|canvases)$/) ?? []
        const space = spaces.get(workspaceId)
        assert.ok(space, `unexpected ${method} ${url}`)
        assert.equal(space.assigned, true, 'member access requires explicit assignment')
        if (method === 'GET' && resource === 'tree') {
          assert.equal(workspaceId, pendingWorkspace)
          assert.equal(++space.treeReads, 1)
          pendingWorkspace = undefined
          return sendJson(response, 200, { treeVersion: String(space.version), folders: [space.folder] })
        }
        assert.equal(method, 'POST')
        assert.equal(resource, 'canvases')
        assert.equal(space.treeReads, 1)
        assert.equal(space.inflight, false, 'writes to each space must be serial')
        space.inflight = true
        const { folderId, title, expectedTreeVersion, ...extra } = JSON.parse(await readRequestBody(request))
        assert.deepEqual(extra, {})
        assert.equal(folderId, space.folder.id)
        assert.match(title, /^performance-/)
        assert.equal(expectedTreeVersion, String(space.version))
        if (space.version === 0) {
          if (++firstWrites === 4) releaseFirstWrites()
          await allWorkersActive
        }
        space.inflight = false
        return sendJson(response, 200, { kind: 'CANVAS', id: randomUUID(), treeVersion: String(++space.version) })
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
      const canvasScenario = result.summary.scenarios.find((scenario) => scenario.id === 'canvas')
      assert.equal(canvasScenario.name, 'Canvas create transaction')
      assert.equal(canvasScenario.path, '/api/workspaces/{workspaceId}/canvases')
      assert.equal(spaces.size, 4)
      assert.equal(firstWrites, 4)
      assert.equal(new Set([...spaces.values()].map(({ folder }) => folder.id)).size, 4)
      const creates = [...spaces.values()].reduce((sum, space) => sum + space.version, 0)
      assert.equal(canvasScenario.warmup.error, 0)
      // Admin create, identity, membership and tree reads do not contribute to either phase.
      assert.equal(creates, canvasScenario.warmup.requests + canvasScenario.metrics.requests)
      assert.equal(creates, canvasScenario.warmup.success + canvasScenario.metrics.success)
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
