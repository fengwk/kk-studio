import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'

const STACK_SCRIPT = path.join(REPO_ROOT, 'scripts/dev/verify/reliability/stack.sh')

function runStack(args, overrides = {}) {
  const env = { ...process.env }
  delete env.PI_ANCHOR
  delete env.PI_BASE_ANCHOR
  delete env.RELIABILITY_PROJECT_NAME
  delete env.BACKEND_URL
  Object.assign(env, overrides)
  return spawnSync('bash', [STACK_SCRIPT, ...args], {
    cwd: REPO_ROOT,
    encoding: 'utf8',
    env,
  })
}

test('snapshot rejects an empty PI_ANCHOR before contacting Docker', () => {
  // Missing configuration must fail with an actionable anchor-specific message,
  // even on a host where Docker is unavailable.
  const result = runStack(['snapshot'], {
    PI_ANCHOR: '',
    PI_BASE_ANCHOR: '/provided/pi-base',
  })

  assert.notEqual(result.status, 0)
  assert.match(`${result.stdout}\n${result.stderr}`, /non-empty PI_ANCHOR/)
})

test('snapshot rejects an empty PI_BASE_ANCHOR before contacting Docker', () => {
  // Both snapshot inputs are explicit; supplying only one must not restore a
  // machine-specific default for the other anchor.
  const result = runStack(['snapshot'], {
    PI_ANCHOR: '/provided/pi',
    PI_BASE_ANCHOR: '',
  })

  assert.notEqual(result.status, 0)
  assert.match(`${result.stdout}\n${result.stderr}`, /non-empty PI_BASE_ANCHOR/)
})

test('stack help documents the explicit snapshot anchor contract', () => {
  // Non-snapshot commands remain usable without either private anchor path.
  const result = runStack(['help'])

  assert.equal(result.status, 0)
  assert.match(result.stdout, /PI_ANCHOR=\/path\/to\/pi/)
  assert.match(result.stdout, /PI_BASE_ANCHOR=\/path\/to\/pi-base/)
})

test('reliability commands use the configured project and retain explicit volume cleanup', () => {
  // Record Compose invocations without starting or removing any containers.
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-reliability-compose-'))
  try {
    const docker = path.join(directory, 'docker')
    const log = path.join(directory, 'calls')
    writeFileSync(docker, '#!/bin/sh\nif [ "$1" = context ]; then echo unix:///var/run/docker.sock; exit; fi\nprintf "%s\\n%s\\n" "$COMPOSE_PROFILES" "$*" >> "$CALL_LOG"\n')
    chmodSync(docker, 0o755)
    const env = {
      PATH: `${directory}:${process.env.PATH}`,
      CALL_LOG: log,
      COMPOSE_PROFILES: 'app',
      RELIABILITY_PROJECT_NAME: `kk-studio-reliability-test-${process.pid}`,
    }
    for (const args of [['logs', 'postgres', 'app'], ['down']]) {
      const result = runStack(args, env)
      assert.equal(result.status, 0, result.stderr)
    }
    const calls = readFileSync(log, 'utf8').trim().split('\n')
    assert.equal(calls.length, 4)
    for (const index of [0, 2]) {
      assert.equal(calls[index], 'reliability')
      assert.match(calls[index + 1], /compose --project-name kk-studio-reliability-test-/)
      assert.match(calls[index + 1], /deploy\/test\/compose\.yaml/)
    }
    assert.match(calls[1], /logs .*reliability-postgres reliability-app$/)
    assert.match(calls[3], /down --remove-orphans$/)
    const source = readFileSync(STACK_SCRIPT, 'utf8')
    assert.match(source, /stack_down true[\s\S]*?stack_delete_tls/)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
})

for (const mode of ['query-error', 'container', 'volume', 'network', 'after-build', 'empty']) {
  test(`up only takes ownership of an empty project: ${mode}`, (t) => {
    const dir = mkdtempSync(path.join(tmpdir(), 'reliability-up-'))
    t.after(() => rmSync(dir, { recursive: true, force: true }))
    const bin = path.join(dir, 'bin')
    mkdirSync(bin)
    const stub = (name, body) => writeFileSync(path.join(bin, name), `#!/bin/sh\n${body}\n`, { mode: 0o755 })
    stub('openssl', 'touch ca.crt server.crt')
    stub('keytool', 'touch truststore.p12')
    stub('docker', `
      echo "$*" >> "$TMPDIR/calls"
      case "$*" in
        context*) echo unix:///fixture ;;
        ps*|*' ps --all --quiet')
          case "$MODE" in query-error) exit 2 ;; container) echo stopped ;; esac ;;
        'volume ls'*)
          case "$MODE" in volume) echo data ;; after-build) if [ -f "$TMPDIR/built" ]; then echo data; fi ;; esac ;;
        'network ls'*) case "$MODE" in network) echo existing ;; esac ;;
        *' config') printf 'source: %s/ca.crt\\ntarget: /run/kk-studio-ca/ca.crt\\ntarget: /workspace\\nsource: daemon-workspace\\n' "$STACK_TLS_DIR" ;;
        *' build '*) touch "$TMPDIR/built" ;;
        *' up '*) exit 23 ;;
      esac`)
    const result = runStack(['up'], {
      PATH: `${bin}:${process.env.PATH}`, TMPDIR: dir, JAVA_HOME: dir, MODE: mode, DOCKER_HOST: '',
    })
    const calls = readFileSync(path.join(dir, 'calls'), 'utf8')
    assert.notEqual(result.status, 0)
    assert.equal(calls.includes(' build '), ['after-build', 'empty'].includes(mode), result.stderr)
    if (mode === 'empty') {
      assert.equal(result.status, 23)
      assert.match(calls, / down --volumes/)
    } else {
      assert.doesNotMatch(calls, / (up|down) /)
      assert.match(result.stderr, mode === 'query-error' ? /cannot check Compose project/ : /Compose project already has resources/)
    }
  })
}

test('MiniMax synchronization is opt-in and gated on credentials', () => {
  // Test intent: ordinary startup never copies provider credentials into the test Studio.
  const source = readFileSync(STACK_SCRIPT, 'utf8')
  const syncStart = source.indexOf('if [ "$sync_minimax" = true ]')
  assert.notEqual(syncStart, -1)
  const syncBlock = source.slice(syncStart, source.indexOf('  UP_OWNED_STACK=false', syncStart))
  assert.match(syncBlock, /TEST_MINIMAX_BASE_URL/)
  assert.match(syncBlock, /TEST_MINIMAX_API_KEY/)
  assert.match(syncBlock, /SYNC_MINIMAX_CREDENTIALS/)
  assert.match(source, /SYNC_MINIMAX_CREDENTIALS=.*sync-minimax-credentials\.mjs/)
  assert.match(source, /local skip_build=false sync_minimax=false/)
})
