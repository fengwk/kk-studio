/** Execute isolated lifecycle scripts with fake tools, never a real Docker daemon. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT } from '../../../tests/support/shell.mjs'

const CASES = [
  ['smoke/offline-workspace.sh', [], 1],
  ['smoke/offline-workspace.sh', ['--with-app'], 1],
  ['performance/run.sh', [], 1],
  ['performance/run.sh', ['--skip-build'], 0],
  ['e2e/distributed.sh', ['up'], 2],
  ['e2e/distributed.sh', ['up', '--skip-build'], 0],
]

// Log argv as JSON, not shell text: option boundaries and service selection matter. The shebang
// names the real interpreter because the fake `node` below shadows it on PATH.
const DOCKER = `#!${process.execPath}
const { appendFileSync } = require('node:fs')
const args = process.argv.slice(2)
appendFileSync(process.env.FAKE_DOCKER_LOG, JSON.stringify(args) + '\\n')
if (args[0] === 'context' && args[1] === 'inspect') console.log('unix:///var/run/docker.sock')
if (args[0] === 'compose' && args[1] === 'version') process.exit(0)
if (args[0] === 'build' && process.env.FAIL_IMAGE_BUILD === 'true') process.exit(42)
if (args[0] === 'compose' && args.includes('up') && process.env.FAIL_COMPOSE_START === 'true') process.exit(23)
if (args[0] === 'compose' && args.includes('exec') && args.includes('postgres')) console.log('1')
if (args[0] === 'compose' && args.includes('run') && args.includes('bind')) {
  const code = require('node:fs').readFileSync(0, 'utf8')
  const selector = args[args.indexOf('--env') + 1]
  const id = selector?.split('.')[1]
  if (code !== 'fake-bind-code-' + id + '\\n' || args.includes(code.trim())) process.exit(92)
}
`

function runEntrypoint(script, args, fail = false, failStart = false) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-isolated-build-contract-'))
  try {
    const binDir = path.join(directory, 'bin')
    mkdirSync(binDir)
    // `node` is stubbed so no embedded smoke program executes; the environment-status probe
    // (`json-probe.mjs environment-status`) answers READY.
    const tools = {
      docker: DOCKER,
      node: script === 'e2e/distributed.sh'
        ? `#!/usr/bin/env bash
if [[ "\${1:-}" == *stack-bind.mjs ]]; then
  case "$2" in
    environment)
      case "$4" in
        distributed-a) id=32 ;;
        distributed-b) id=33 ;;
        distributed-c) id=34 ;;
        *) exit 2 ;;
      esac
      printf '33333333-3333-3333-3333-333333333333.%s\\n' "$id" ;;
    code)
      [[ "$4" =~ ^(32|33|34)$ ]] || exit 2
      printf 'fake-bind-code-%s\\n' "$4" ;;
    *) exit 2 ;;
  esac
elif [[ "\${1:-}" == --input-type=module ]]; then printf 'fake-cookie\\n'
elif [[ "\${1:-}" == *json-probe.mjs && "\${2:-}" == environment-status ]]; then printf 'READY\\n'
fi
`
        : '#!/usr/bin/env bash\nexit 0\n',
      curl: '#!/usr/bin/env bash\nexit 0\n',
      openssl: '#!/usr/bin/env bash\nexec /usr/bin/openssl "$@"\n',
    }
    for (const [name, content] of Object.entries(tools)) {
      writeFileSync(path.join(binDir, name), content)
      chmodSync(path.join(binDir, name), 0o755)
    }
    const log = path.join(directory, 'docker.jsonl')
    // Keep proxy credentials out of mocked argv/logs and make tests host-independent.
    const env = Object.fromEntries(
      Object.entries(process.env).filter(
        ([key]) =>
          !key.toUpperCase().includes('PROXY') &&
          !['OFFLINE_TEST_BUILD_', 'KK_STUDIO_BUILD_', 'KK_STUDIO_MAVEN_BUILD_'].some((prefix) => key.startsWith(prefix)),
      ),
    )
    Object.assign(env, {
      PATH: `${binDir}${path.delimiter}${process.env.PATH ?? ''}`,
      KK_STUDIO_REPO_ROOT: REPOSITORY_ROOT,
      FAKE_DOCKER_LOG: log,
      FAIL_IMAGE_BUILD: String(fail),
      FAIL_COMPOSE_START: String(failStart),
    })
    if (script === 'e2e/distributed.sh') {
      const javaHome = path.join(directory, 'jdk')
      mkdirSync(path.join(javaHome, 'bin'), { recursive: true })
      writeFileSync(path.join(javaHome, 'bin/keytool'), '#!/usr/bin/env bash\ntouch truststore.p12\n', { mode: 0o755 })
      env.JAVA_HOME = javaHome
      env.TMPDIR = directory
      env.DISTRIBUTED_ENV_A_NAME = 'distributed-a'
      env.DISTRIBUTED_ENV_B_NAME = 'distributed-b'
      env.DISTRIBUTED_ENV_C_NAME = 'distributed-c'
    }
    const argv = [path.join(REPOSITORY_ROOT, 'scripts/dev/verify', script), ...args]
    if (script === 'performance/run.sh') {
      argv.push('--duration-seconds', '1', '--report-root', path.join(directory, 'report'))
    }
    const result = spawnSync('bash', argv, { cwd: directory, env, encoding: 'utf8', timeout: 15_000 })
    const calls = readFileSync(log, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line))
    const tlsDirectory = path.join(directory, `kk-studio-tls-${process.getuid()}-z0-distributed-stack`)
    return { result, calls, tlsExists: existsSync(tlsDirectory) }
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}

test('test intent: distributed startup orders app, bind, and daemon phases', () => {
  for (const [script, args, sourceBuilds] of CASES.filter(([script]) => script === 'e2e/distributed.sh')) {
    const context = `${script} ${args.join(' ')}`
    const { result, calls } = runEntrypoint(script, args)
    assert.equal(result.status, 0, context + result.stdout + result.stderr)
    assert.equal(calls.filter((call) => call[0] === 'compose' && call.includes('build')).length, 0, context)
    const starts = calls.filter((call) => call[0] === 'compose' && call.includes('up'))
    const services = new Set(['app-a', 'app-b', 'daemon-ingress', 'workspace-init', 'daemon-a', 'daemon-b', 'daemon-c'])
    assert.deepEqual(starts.map((call) => call.filter((argument) => services.has(argument))), [
      ['app-a', 'app-b', 'daemon-ingress'],
      ['workspace-init'],
      ['daemon-a', 'daemon-b', 'daemon-c'],
    ], context)
    const binds = calls.filter((call) => call[0] === 'compose' && call.includes('bind'))
    assert.deepEqual(binds.map((call) => call.slice(call.indexOf('--entrypoint') + 2)), [
      ['daemon-a', 'daemon', 'bind', '--studio', 'https://daemon-ingress:8441', '--env', '33333333-3333-3333-3333-333333333333.32', '--card-root', '/workspace/.kk-studio/environments'],
      ['daemon-b', 'daemon', 'bind', '--studio', 'https://daemon-ingress:8442', '--env', '33333333-3333-3333-3333-333333333333.33', '--card-root', '/workspace/.kk-studio/environments'],
      ['daemon-c', 'daemon', 'bind', '--studio', 'https://daemon-ingress:8443', '--env', '33333333-3333-3333-3333-333333333333.34', '--card-root', '/workspace/.kk-studio/environments'],
    ], context)
    assert.equal(calls.filter((call) => call[0] === 'build').length, sourceBuilds, context)
  }
})

test('test intent: source image build failures stop distributed startup', () => {
  const { result, calls } = runEntrypoint('e2e/distributed.sh', ['up'], true)
  assert.equal(result.status, 42, result.stdout + result.stderr)
  assert.ok(!calls.some((call) => call[0] === 'compose' && call.includes('up')))
})

test('test intent: a failed distributed start diagnoses and removes only the new stack and TLS', () => {
  const { result, calls, tlsExists } = runEntrypoint('e2e/distributed.sh', ['up', '--skip-build'], false, true)
  assert.equal(result.status, 23, result.stdout + result.stderr)
  assert.equal(tlsExists, false)
  assert.ok(calls.some((call) => call[0] === 'compose' && call.includes('logs')))
  assert.ok(calls.some((call) => call[0] === 'compose' && call.includes('down') && call.includes('--volumes')))
})

test('test intent: skip-build help names source images only', () => {
  for (const script of ['performance/run.sh', 'e2e/distributed.sh']) {
    const result = spawnSync('bash', [path.join(REPOSITORY_ROOT, 'scripts/dev/verify', script), '--help'], {
      encoding: 'utf8',
    })
    assert.equal(result.status, 0, script)
    if (script === 'e2e/distributed.sh') {
      assert.ok(result.stdout.includes('--skip-build skips app/daemon image builds'), script)
    } else {
      assert.ok(result.stdout.includes('--skip-build skips the application image build'), script)
    }
  }
})
