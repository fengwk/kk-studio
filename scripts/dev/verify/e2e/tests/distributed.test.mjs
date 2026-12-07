import assert from 'node:assert/strict'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import {
  ALLOWED_DISTRIBUTED_COMMANDS,
  createBaseUrls,
  createNodeCall,
  copyDistributedAppLogs,
  runDistributedCommand,
} from '../lib/distributed.mjs'
import { redactSecrets } from '../lib/redact.mjs'
import { daemonConfigFixture } from '../lib/fixtures.mjs'
import { problemError } from './fixtures/problem.mjs'
import { ALL_CASES } from '../run-matrix.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import { connectDaemonsForDirectPhase } from '../lib/z0-daemon-peer-network.mjs'

test('createBaseUrls requires both node URLs and normalizes trailing slashes', () => {
  // Test intent: distributed capability is only active when both node URLs exist.
  assert.equal(createBaseUrls('', ''), null)
  assert.equal(createBaseUrls('http://a', ''), null)
  assert.equal(createBaseUrls('', 'http://b'), null)
  assert.deepEqual(createBaseUrls('http://a/', 'http://b/'), {
    a: 'http://a',
    b: 'http://b',
  })
})

test('createNodeCall routes by node id and rejects unknown nodes', async () => {
  // Test intent: ctx.callNode('a'|'b') must hit exactly the selected node URL.
  const seen = []
  const originalFetch = globalThis.fetch
  globalThis.fetch = async (url, options) => {
    seen.push({ url, method: options?.method })
    return new Response(JSON.stringify({ ok: true }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }
  try {
    const call = createNodeCall(createBaseUrls('http://node-a.test', 'http://node-b.test'))
    const a = await call('a', 'GET', '/api/platform/agents')
    const b = await call('b', 'GET', '/api/platform/agents')
    assert.equal(seen[0].url, 'http://node-a.test/api/platform/agents')
    assert.equal(seen[1].url, 'http://node-b.test/api/platform/agents')
    assert.equal(a.json.ok, true)
    assert.equal(b.json.ok, true)

    await assert.rejects(() => call('c', 'GET', '/api/platform/agents'), /unknown node 'c'/)
    assert.equal(seen.length, 2, 'unknown node must not trigger a request')
  } finally {
    globalThis.fetch = originalFetch
  }
})

test('Z0 distributed CLI case uses a unique mock route and the real shell tool', () => {
  // Intent: lock the opt-in deterministic trigger to the real shell tool, CLI binary,
  // distinct node targets, and required cp completion shape without starting Docker.
  const z0Case = ALL_CASES.find((entry) => entry.id === 'distributed.z0_cli_env_exec_cp')
  assert.ok(z0Case)
  assert.equal(z0Case.level, 'L5')
  assert.ok(z0Case.requires.has('distributed'))

  const routes = JSON.parse(readFileSync(path.join(REPO_ROOT, 'deploy/distributed/mock-routes.json'), 'utf8')).routes
  const toolRoute = routes.find((route) => route.bodyIncludes === 'KK_STUDIO_Z0_DISTRIBUTED_CLI_ENV_EXEC_CP_TRIGGER')
  const responseLine = toolRoute.body.split('\n')[0]
  const chunk = JSON.parse(responseLine.slice('data: '.length))
  const toolCall = chunk.choices[0].delta.tool_calls[0]
  const toolArgs = JSON.parse(toolCall.function.arguments)
  assert.equal(chunk.model, 'kk-studio-z0-env-exec-cp')
  assert.equal(toolCall.function.name, 'shell')
  assert.equal(toolArgs.command, 'bash /test/z0-cli-env-exec.sh')
  assert.equal(toolArgs.workdir, '/workspace')

  const compose = readFileSync(path.join(REPO_ROOT, 'deploy/distributed/compose.yaml'), 'utf8')
  const script = readFileSync(path.join(REPO_ROOT, 'deploy/distributed/z0-cli-env-exec.sh'), 'utf8')
  assert.ok(compose.includes('./z0-cli-env-exec.sh:/test/z0-cli-env-exec.sh:ro'))
  assert.ok(script.includes('"$cli" env exec --env "$env_b"'))
  assert.ok(script.includes('"$cli" env cp --from "$env_a" --to "$env_b"'))
  assert.match(script, /result\.status !== "COMPLETE"/)
  assert.ok(script.includes('test "$target_bytes" = "$source_bytes"'))
  assert.ok(script.includes('Z0_CLI_ENV_EXEC_ONCE=true'))
  assert.ok(script.includes('test "$(cat "$1/exec-marker")" = once'))
  const caseSource = readFileSync(path.join(REPO_ROOT, 'scripts/dev/verify/e2e/cases/distributed.mjs'), 'utf8')
  assert.match(caseSource, /setDistributedStunUrls\(ctx, \[\]\)/)
  assert.match(caseSource, /runZ0CliEnvExecPhase\(ctx, 'direct'/)
  assert.match(caseSource, /runZ0CliEnvExecPhase\(ctx, 'fallback'/)
})

test('Z0 direct phase network connects only the daemon pair and removes it on close', () => {
  // Intent: the test fault adds one temporary internal peer path without changing app or stack networks.
  const calls = []
  const exec = (cmd, args) => {
    calls.push(args)
    if (args[0] === 'compose') return `${args.at(-1)}-container\n`
    return 'z0-cli-direct-directtest\n'
  }
  const close = connectDaemonsForDirectPhase({ exec, repoRoot: '/test/repo', id: 'direct-test' })
  const networkCreate = calls.find((args) => args[0] === 'network' && args[1] === 'create')
  assert.ok(networkCreate.includes('--internal'))
  assert.ok(networkCreate.includes('--label'))
  assert.ok(networkCreate.includes('com.docker.compose.project=z0-distributed-stack'))
  assert.equal(networkCreate.at(-1), 'z0-cli-direct-directtest')
  assert.deepEqual(calls.filter((args) => args[0] === 'network' && args[1] === 'connect')
    .map((args) => args.at(-1)), ['daemon-a-container', 'daemon-b-container'])

  close()
  close()
  assert.deepEqual(calls.filter((args) => args[0] === 'network' && args[1] === 'disconnect')
    .map((args) => args.at(-1)), ['daemon-a-container', 'daemon-b-container'])
  assert.equal(calls.filter((args) => args[0] === 'network' && args[1] === 'rm').length, 1)
})

test('Z0 direct phase network cleans up after a partial attach failure', () => {
  // Intent: failed bridge setup must not leave an attached daemon or project-labeled network behind.
  const calls = []
  const exec = (cmd, args) => {
    calls.push(args)
    if (args[0] === 'compose') return `${args.at(-1)}-container\n`
    if (args[0] === 'network' && args[1] === 'connect' && args.at(-1) === 'daemon-b-container') {
      throw new Error('injected connect failure')
    }
    return ''
  }
  assert.throws(() => connectDaemonsForDirectPhase({ exec, repoRoot: '/test/repo', id: 'partial' }), /injected connect failure/)
  assert.deepEqual(calls.filter((args) => args[0] === 'network' && args[1] === 'disconnect')
    .map((args) => args.at(-1)), ['daemon-a-container', 'daemon-b-container'])
  assert.equal(calls.filter((args) => args[0] === 'network' && args[1] === 'rm').length, 1)
})

test('distributed failover mock route calls the configured shell tool with the intended command', () => {
  // Intent: the failover prompt must use the model-visible shell binding, not the internal bash executable name.
  const routes = JSON.parse(readFileSync(path.join(REPO_ROOT, 'deploy/distributed/mock-routes.json'), 'utf8')).routes
  const toolRoute = routes.find((route) => route.bodyIncludes === 'sleep 20')
  assert.ok(toolRoute)
  const responseLine = toolRoute.body.split('\n')[0]
  const chunk = JSON.parse(responseLine.slice('data: '.length))
  const toolCall = chunk.choices[0].delta.tool_calls[0]
  const toolArgs = JSON.parse(toolCall.function.arguments)
  assert.equal(toolCall.function.name, 'shell')
  assert.deepEqual(toolArgs, {
    command: 'sleep 20 && echo handover-done',
    workdir: '/workspace',
  })
})

test('the Chromium RTC case requires the distributed stack, not the UI matrix', () => {
  const z0Case = ALL_CASES.find((entry) => entry.id === 'distributed.z0_browser_daemon_rtc')
  assert.ok(z0Case)
  assert.equal(z0Case.level, 'L5')
  assert.deepEqual([...z0Case.requires], ['distributed'])
})

test('createNodeCall forwards the body as JSON like the single-node path', async () => {
  // Test intent: dual-node routing must not change the httpJson wire contract.
  const seen = []
  const spaceId = '00000000-0000-4000-8000-000000000001'
  const requestPath = `/api/chat-spaces/${spaceId}/canvases`
  const body = { groupId: null, title: 't', expectedTreeVersion: '0' }
  const receipt = { canvasId: '00000000-0000-4000-8000-000000000003', treeVersion: '1' }
  const originalFetch = globalThis.fetch
  globalThis.fetch = async (url, options) => {
    seen.push({ url, body: options?.body, headers: options?.headers })
    return Response.json(receipt)
  }
  try {
    const call = createNodeCall(createBaseUrls('http://a.test', 'http://b.test'))
    const result = await call('b', 'POST', requestPath, body, 5000)
    assert.deepEqual(JSON.parse(seen[0].body), body)
    assert.deepEqual(result.json, receipt)
    assert.equal(seen[0].headers['Content-Type'], 'application/json')
    assert.equal(seen[0].url, `http://b.test${requestPath}`)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test('host-mock cases stay in the single-instance matrix and leave distributed', async () => {
  // Test intent: cases with host-loopback mocks cannot run against containerized
  // distributed apps; the capability must be default-on and disabled by --distributed.
  const source = await import('node:fs').then((fs) =>
    fs.readFileSync(path.join(REPO_ROOT, 'scripts/dev/verify/e2e/run-matrix.mjs'), 'utf8'),
  )
  assert.match(source, /c\.requires\.has\('host-mock'\) && args\.distributed\) return false/)
  // 单实例默认路径不受影响：host-mock 只在 distributed 下被排除。
  assert.match(source, /if \(c\.requires\.has\('host-mock'\) && args\.distributed\) return false/)
})

test('redactSecrets masks credential values and keeps ordinary text', () => {
  // Test intent: distributed reports must never carry credentials into reports/e2e.
  assert.match(redactSecrets('TEST_MINIMAX_API_KEY=sk-value-123'), /^TEST_MINIMAX_API_KEY: \[REDACTED\]$/)
  assert.match(
    redactSecrets('{"TEST_MINIMAX_API_KEY": "sk-value-123"}'),
    /"TEST_MINIMAX_API_KEY": "\[REDACTED\]"/,
  )
  assert.equal(redactSecrets('Authorization: Bearer jwt.value'), 'Authorization: [REDACTED]')
  assert.match(redactSecrets('gatewayToken=tok-1'), /^gatewayToken: \[REDACTED\]$/)
  // 非 credential 键（URL、普通文本）不脱敏。
  assert.equal(
    redactSecrets('{"TEST_MINIMAX_BASE_URL": "https://host.example/v1"}'),
    '{"TEST_MINIMAX_BASE_URL": "https://host.example/v1"}',
  )
  assert.equal(
    redactSecrets('plain text and baseUrl=https://host.example/v1 stay'),
    'plain text and baseUrl=https://host.example/v1 stay',
  )
  assert.equal(redactSecrets(null), null)
})

test('app file logs are copied before teardown, redacted, and raw staging is removed', () => {
  // Intent: real filesystem copying covers logs absent from stdout without leaking raw credentials.
  const runDir = mkdtempSync(path.join(tmpdir(), 'distributed-report-test-'))
  const stagingDirs = []
  const invocations = []
  const exec = (cmd, args) => {
    invocations.push({ cmd, args })
    if (args[0] === 'compose') return `${args.at(-1)}-container\n`
    assert.equal(args[0], 'cp')
    assert.match(args[1], /^app-[ab]-container:\/app\/logs\/\.$/)
    const staging = args[2]
    stagingDirs.push(staging)
    mkdirSync(path.join(staging, 'nested'))
    writeFileSync(path.join(staging, 'kk-studio-all.log'), 'PgConnection.isValid\npassword=test-secret')
    writeFileSync(path.join(staging, 'nested', 'trace.log'), 'Authorization: Bearer test-token')
    writeFileSync(path.join(staging, 'archive.log.gz'), 'not safe to copy')
    symlinkSync(path.join(staging, 'kk-studio-all.log'), path.join(staging, 'link.log'))
    return ''
  }
  try {
    copyDistributedAppLogs(runDir, { exec, repoRoot: '/test/repo' })
    assert.equal(invocations.length, 4)
    assert.deepEqual(invocations[0].args,
      ['compose', '-f', '/test/repo/deploy/distributed/compose.yaml', 'ps', '-q', 'app-a'])
    for (const service of ['app-a', 'app-b']) {
      const dest = path.join(runDir, 'logs', `distributed-${service}`)
      assert.equal(readFileSync(path.join(dest, 'kk-studio-all.log'), 'utf8'),
        'PgConnection.isValid\npassword: [REDACTED]')
      assert.equal(readFileSync(path.join(dest, 'nested', 'trace.log'), 'utf8'),
        'Authorization: [REDACTED]')
      assert.equal(existsSync(path.join(dest, 'archive.log.gz')), false)
      assert.equal(existsSync(path.join(dest, 'link.log')), false)
    }
    assert.ok(stagingDirs.every((dir) => !existsSync(dir)))
  } finally {
    rmSync(runDir, { recursive: true, force: true })
  }
})

test('app log collection cleans partial copies and continues after missing nodes', () => {
  // Intent: docker cp can fail after writing raw files; cleanup must also cover this failure path.
  const runDir = mkdtempSync(path.join(tmpdir(), 'distributed-report-test-'))
  let staging
  const services = []
  try {
    copyDistributedAppLogs(runDir, { exec: (cmd, args) => {
      if (args[0] === 'compose') {
        services.push(args.at(-1))
        return args.at(-1) === 'app-a' ? 'app-a-container\n' : ''
      }
      staging = args[2]
      writeFileSync(path.join(staging, 'partial.log'), 'password=test-secret')
      throw new Error('container stopped during copy')
    } })
    assert.deepEqual(services, ['app-a', 'app-b'])
    assert.equal(existsSync(staging), false)
    assert.equal(existsSync(path.join(runDir, 'logs')), false)
  } finally {
    rmSync(runDir, { recursive: true, force: true })
  }
})

test('matrix collects app file logs before publishing reports and shell teardown', async () => {
  // Intent: guard production wiring, not merely the injectable copy helper.
  const fs = await import('node:fs')
  const runner = fs.readFileSync(path.join(REPO_ROOT, 'scripts/dev/verify/e2e/run-matrix.mjs'), 'utf8')
  assert.match(runner, /copyDistributedAppLogs\(runDir\)/)
  const collectAt = runner.indexOf(
    'if (args.distributed) maybeCopyDistributedContainerLogs(runDir)',
    runner.indexOf('async function main'),
  )
  assert.ok(collectAt >= 0, 'distributed collection must be wired in main')
  assert.ok(collectAt < runner.lastIndexOf('publishLatest('), 'collect before publishing')
  const shell = fs.readFileSync(path.join(REPO_ROOT, 'scripts/dev/verify/e2e/run.sh'), 'utf8')
  assert.match(shell, /trap cleanup_distributed EXIT/)
})

test('DB loss case keeps one 10s fault request and restores both READY projections', async () => {
  // Intent: record HTTP timing without retrying a failed operation or changing its budget.
  await import('../cases/distributed.mjs')
  const faultCase = ALL_CASES.find((entry) => entry.id === 'distributed.db_loss_fail_closed')
  for (const transportTimeout of [false, true]) {
    const commands = []
    const recoveredNodes = []
    let disconnected = false
    let faultRequests = 0
    let summary
    const ctx = {
      baseUrls: { a: 'http://a', b: 'http://b' },
      runDistributedCommand(command) {
        commands.push(command)
        disconnected = command === 'disconnect-db-a'
      },
      async callNode(node, method, requestPath, body, timeoutMs) {
        if (disconnected) {
          faultRequests++
          assert.equal(node, 'a')
          assert.equal(timeoutMs, 10_000)
          if (transportTimeout) throw new Error('timeout GET')
          throw problemError(500, 'internal', 'database disconnected', requestPath)
        }
        if (commands.length) recoveredNodes.push(node)
        return { json: { ready: true, status: 'READY', homeDirectory: '/home/test' } }
      },
      writeArtifact(name, data) {
        assert.equal(name, 'recovery-summary.json')
        summary = JSON.parse(data)
      },
    }
    if (transportTimeout) {
      await assert.rejects(() => faultCase.run(ctx), /expected HttpError/)
      assert.equal(summary, undefined)
    } else {
      await faultCase.run(ctx)
      assert.equal(summary.dbLossStatus, 500)
      assert.ok(summary.dbLossDurationMs >= 0)
      assert.deepEqual(recoveredNodes, ['a', 'b'])
      assert.equal(summary.recoveredOnA.status, 'READY')
      assert.equal(summary.recoveredOnB.status, 'READY')
    }
    assert.equal(faultRequests, 1, 'never retry the fault request')
    assert.deepEqual(commands, ['disconnect-db-a', 'reconnect-db-a'])
  }
})

test('shared-state case edits through node B, rejects rename on the card PUT and deletes the latest version', async () => {
  // 测试意图：stub 按真实卡片 PUT 语义解析 body/CAS，而不是只匹配 405/400 状态；证明非法 name
  // 在携带最新 expectedVersion、note、完整 daemonConfig 时仍被 400 拒绝，且有效 node B PUT 让 node A
  // 读到新版本与配置。
  const environmentId = '00000000-0000-4000-8000-000000000123'
  const environmentPath = `/api/platform/environments/${environmentId}`
  let environmentName = null
  let note = null
  let daemonConfig = null
  let version = '0'
  let archivedAt = null
  let bindCodeSequence = 0
  let deleted = false
  const calls = []
  const artifacts = []

  const snapshot = () => ({ id: environmentId, name: environmentName, note, daemonConfig, version, archivedAt })

  function requireExpectedVersion(body, requestPath) {
    if (!body || !Object.hasOwn(body, 'expectedVersion')) {
      throw problemError(400, 'validation', 'expectedVersion is required', requestPath)
    }
    if (String(body.expectedVersion) !== version) {
      throw problemError(409, 'version_conflict', 'version conflict', requestPath)
    }
  }

  function validateDaemonConfig(value, requestPath) {
    if (!value || typeof value !== 'object' || Array.isArray(value)) {
      throw problemError(400, 'validation', 'daemonConfig is invalid', requestPath)
    }
    assert.deepEqual(
      Object.keys(value).sort(),
      ['bashExecutable', 'localAgent', 'lsp', 'proxyUrl'],
      'PUT daemonConfig must be the complete canonical object',
    )
    assert.ok(value.lsp && typeof value.lsp === 'object')
    assert.ok(value.proxyUrl === null || typeof value.proxyUrl === 'string')
    assert.ok(value.bashExecutable === null || typeof value.bashExecutable === 'string')
  }

  const ctx = {
    caseId: 'distributed.shared_state',
    baseUrls: { a: 'http://node-a.test', b: 'http://node-b.test' },
    async callNode(node, method, requestPath, body) {
      calls.push({ node, method, path: requestPath, body })
      const url = new URL(requestPath, 'http://node.test')
      const pathname = url.pathname
      if (method === 'POST' && pathname === '/api/platform/environments') {
        environmentName = body.name
        note = body.note
        daemonConfig = body.daemonConfig
        version = '0'
        archivedAt = null
        return { json: snapshot() }
      }
      if (method === 'GET' && pathname === environmentPath) {
        if (deleted) throw problemError(404, 'not_found', 'environment not found', pathname)
        return { json: snapshot() }
      }
      if (method === 'POST' && pathname === `${environmentPath}/bind-codes`) {
        requireExpectedVersion(body, pathname)
        return { json: { code: `opaque-bind-code-${++bindCodeSequence}`, expiresAt: Date.now() + 300_000 } }
      }
      if (method === 'PUT' && pathname === environmentPath) {
        assert.equal(url.search, '', 'card PUT must not use query expectedVersion')
        if (body && Object.hasOwn(body, 'name')) {
          // 严格 HTTP mapper 在领域 CAS 前拒绝未知 name；这里同时证明用例提供了完整真实更新 body。
          assert.ok(Object.hasOwn(body, 'expectedVersion'), 'rename request must include expectedVersion')
          assert.ok(Object.hasOwn(body, 'note'), 'rename request must include note')
          assert.ok(Object.hasOwn(body, 'daemonConfig'), 'rename request must include daemonConfig')
          assert.notEqual(body.name, environmentName, 'rename attempt must actually change name')
          throw problemError(400, 'validation', "unknown field 'name'", pathname)
        }
        if (!body || !Object.hasOwn(body, 'expectedVersion')) {
          throw problemError(400, 'validation', 'expectedVersion is required', pathname)
        }
        const unknown = Object.keys(body).filter(
          (key) => !['expectedVersion', 'note', 'daemonConfig'].includes(key),
        )
        if (unknown.length > 0) {
          throw problemError(400, 'validation', `unknown field '${unknown[0]}'`, pathname)
        }
        requireExpectedVersion(body, pathname)
        validateDaemonConfig(body.daemonConfig, pathname)
        note = body.note
        daemonConfig = body.daemonConfig
        version = String(BigInt(version) + 1n)
        return { json: snapshot() }
      }
      if (method === 'POST' && pathname === `${environmentPath}/archive`) {
        if (body?.expectedVersion !== version) {
          throw problemError(409, 'version_conflict', 'version conflict', pathname)
        }
        archivedAt = Date.now()
        version = String(BigInt(version) + 1n)
        return { json: snapshot() }
      }
      if (method === 'DELETE' && pathname === environmentPath) {
        if (url.searchParams.get('expectedVersion') !== version) {
          throw problemError(409, 'version_conflict', 'version conflict', pathname)
        }
        assert.ok(archivedAt, 'Environment must be archived before deletion')
        deleted = true
        return { json: null }
      }
      assert.fail(`unexpected call ${method} ${requestPath}`)
    },
    writeArtifact(name, data) {
      artifacts.push({ name, data })
    },
  }

  const sharedState = ALL_CASES.find((entry) => entry.id === 'distributed.shared_state')
  assert.ok(sharedState, 'distributed.shared_state must be registered')
  await sharedState.run(ctx)

  const puts = calls.filter((call) => call.method === 'PUT')
  assert.equal(puts.length, 2, 'case must perform one valid edit and one rejected rename')
  const validPut = puts.find((call) => call.node === 'b')
  const invalidPut = puts.find((call) => call.node === 'a')
  assert.ok(validPut, 'valid edit must go through node B')
  assert.ok(invalidPut, 'rename rejection must go through node A')

  assert.equal(validPut.path, environmentPath)
  assert.equal(validPut.path.includes('?'), false)
  assert.deepEqual(Object.keys(validPut.body).sort(), ['daemonConfig', 'expectedVersion', 'note'])
  assert.equal(validPut.body.note, 'distributed edited note')
  assert.deepEqual(validPut.body.daemonConfig, daemonConfigFixture({ proxyUrl: 'http://127.0.0.1:7891' }))
  assert.deepEqual(
    Object.keys(validPut.body.daemonConfig).sort(),
    ['bashExecutable', 'localAgent', 'lsp', 'proxyUrl'],
  )

  assert.equal(invalidPut.path, environmentPath)
  assert.equal(invalidPut.path.includes('?'), false)
  assert.equal(invalidPut.body.name, `${environmentName}-renamed`)
  assert.equal(invalidPut.body.note, validPut.body.note)
  assert.deepEqual(invalidPut.body.daemonConfig, validPut.body.daemonConfig)
  assert.equal(
    invalidPut.body.expectedVersion,
    String(BigInt(validPut.body.expectedVersion) + 1n),
    'rename request must carry the version advanced by the valid edit',
  )
  assert.equal(
    invalidPut.body.expectedVersion,
    String(BigInt(validPut.body.expectedVersion) + 1n),
    'rejected rename must not advance version before archive',
  )

  const deleteCall = calls.find((call) => call.method === 'DELETE')
  assert.ok(deleteCall, 'case must delete the environment')
  assert.equal(deleteCall.node, 'b')
  assert.ok(deleteCall.path.includes(`expectedVersion=${version}`), 'delete must use the edited version')

  assert.equal(artifacts.length, 1)
  const artifact = JSON.parse(artifacts[0].data)
  assert.equal(artifact.immutableName, environmentName)
  assert.equal(version, String(BigInt(invalidPut.body.expectedVersion) + 1n), 'archive must advance the Environment version before delete')
  assert.equal(artifact.finalVersion, version)
  assert.equal(artifact.deleted, true)
  assert.equal(artifacts[0].data.includes('opaque-bind-code'), false)
  const bindCodeCalls = calls.filter((call) => call.path === `${environmentPath}/bind-codes`)
  assert.equal(bindCodeCalls.length, 3, 'case must issue replacement codes on both nodes and reject stale CAS')
  assert.ok(bindCodeCalls.every((call) => call.method === 'POST'))
  assert.equal(calls.some((call) => call.path.endsWith('/rotate-token')), false, 'retired token rotation route must not be used')
})

test('runDistributedCommand forwards whitelisted commands with exact arguments and repoRoot', () => {
  // Test intent: verify whitelisted commands call scripts/dev/verify/e2e/distributed.sh with exact arguments and execution options.
  const invocations = []
  const mockExec = (cmd, args, opts) => {
    invocations.push({ cmd, args, opts })
    return 'ok\n'
  }
  const customRoot = '/fake/repo/root'

  for (const whitelisted of ALLOWED_DISTRIBUTED_COMMANDS) {
    const out = runDistributedCommand(whitelisted, { repoRoot: customRoot, exec: mockExec, timeout: 5000 })
    assert.equal(out, 'ok\n')
  }

  assert.equal(invocations.length, ALLOWED_DISTRIBUTED_COMMANDS.length)
  assert.equal(
    invocations[0].cmd,
    '/fake/repo/root/scripts/dev/verify/e2e/distributed.sh',
  )
  assert.deepEqual(invocations[0].args, ['disconnect-db-a'])
  assert.equal(invocations[0].opts.cwd, customRoot)
  assert.equal(invocations[0].opts.timeout, 5000)
  assert.deepEqual(invocations[1].args, ['reconnect-db-a'])
  assert.deepEqual(invocations[2].args, ['status'])
  assert.deepEqual(
    invocations.map((i) => i.args[0]),
    ALLOWED_DISTRIBUTED_COMMANDS,
  )
})

test('runDistributedCommand rejects arbitrary or disallowed commands fail-closed', () => {
  // Test intent: runner control helper must enforce a strict whitelist and reject arbitrary shell execution.
  const invocations = []
  const mockExec = (cmd, args, opts) => {
    invocations.push({ cmd, args, opts })
    return 'ok\n'
  }

  for (const disallowed of ['down', 'up', 'rm -rf /', 'sh', 'logs', '']) {
    assert.throws(
      () => runDistributedCommand(disallowed, { exec: mockExec }),
      /is not allowed, expected one of/,
    )
  }
  assert.equal(invocations.length, 0, 'disallowed commands must never reach the exec runner')
})

test('runDistributedCommand whitelist is strictly fixed and ignores any options.allowedCommands', () => {
  // Test intent: verify that caller options cannot expand or replace the immutable whitelist.
  const invocations = []
  const mockExec = (cmd, args, opts) => {
    invocations.push({ cmd, args, opts })
    return 'ok\n'
  }

  assert.throws(
    () => runDistributedCommand('down', { allowedCommands: ['down'], exec: mockExec }),
    /is not allowed, expected one of/,
  )
  assert.equal(invocations.length, 0, 'overriding allowedCommands must be strictly ignored')
})
