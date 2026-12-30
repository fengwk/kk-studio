/** Permanent guards for the daemon image entrypoint and Z0 reliability stack wiring. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const ENTRYPOINT = path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon-entrypoint.sh')
const DOCKERFILE = path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon.Dockerfile')
const INGRESS = path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon-ingress.conf')
const COMPOSE = path.join(REPOSITORY_ROOT, 'deploy/test/compose.yaml')
const STACK = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/reliability/stack.sh')
const text = (file) => readFileSync(file, 'utf8')

function withTempDir(body) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-cli-entrypoint-'))
  try {
    return body(directory)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}

test('daemon build context excludes local runtime state and locally built bridge artifacts', () => {
  // The builder copies the whole context, then builds the bridge from its lockfile and sources.
  const excluded = text(path.join(REPOSITORY_ROOT, '.dockerignore')).split(/\r?\n/)
  for (const pattern of ['**/.kkstudio/', '**/.kk-studio/', 'environment/localagent-bridge/node_modules/', 'environment/localagent-bridge/dist/']) {
    assert.ok(excluded.includes(pattern), `missing Docker build exclusion: ${pattern}`)
  }
})

function runEntrypoint(env = {}) {
  return withTempDir((temporary) => {
    const dist = path.join(temporary, 'dist')
    const argvFile = path.join(temporary, 'argv')
    const executable = path.join(dist, 'kk-cli')
    const childEnv = { ...process.env, ...env, KK_STUDIO_DAEMON_DIST: dist, PROBE_ARGV: argvFile }
    mkdirSync(dist)
    writeFileSync(executable, '#!/bin/sh\nprintf \'%s\\n\' "$@" >"$PROBE_ARGV"\n')
    chmodSync(executable, 0o755)
    const result = spawnSync('bash', [ENTRYPOINT], { env: childEnv, encoding: 'utf8' })
    return {
      status: result.status,
      stderr: result.stderr,
      argv: result.status === 0 ? readFileSync(argvFile, 'utf8').trim().split('\n') : [],
    }
  })
}

test('Z0 Compose binds an Environment through private HTTPS ingress without a host card mount', () => {
  // Test intent: bind-created cards stay on the private named workspace and only the CA reaches daemon.
  const compose = text(COMPOSE)
  const daemon = compose.slice(compose.indexOf('  daemon:\n'), compose.indexOf('\n  daemon-ingress:'))
  const ingress = compose.slice(compose.indexOf('  daemon-ingress:\n'), compose.indexOf('\nvolumes:'))
  assert.match(daemon, /HOME: \/workspace/)
  assert.match(daemon, /KK_STUDIO_DAEMON_ENVIRONMENT_NAME:/)
  assert.match(daemon, /SSL_CERT_FILE: \/run\/kk-studio-ca\/ca\.crt/)
  assert.match(daemon, /SSL_CERT_DIR: \/run\/kk-studio-ca\n/)
  assert.match(daemon, /target: \/run\/kk-studio-ca\/ca\.crt/)
  assert.doesNotMatch(daemon, /ENVIRONMENT_ID|server\.key/)
  assert.match(daemon, /daemon-workspace:\/workspace/)
  assert.match(ingress, /image: nginx:stable-alpine@sha256:8eb04fe3b385090e9aa02961f77398ad09b6bf33ab07f6669a5bb7acce22c0d3/)
  assert.match(ingress, /server\.crt:\/run\/kk-studio-tls\/server\.crt:ro/)
  assert.match(ingress, /server\.key:\/run\/kk-studio-tls\/server\.key:ro/)
  assert.doesNotMatch(ingress, /ca\.key/)
  assert.match(ingress, /127\.0\.0\.1:\$\{RELIABILITY_INGRESS_PORT/)
  assert.match(compose, /RELIABILITY_APP_IMAGE/)
  assert.match(compose, /RELIABILITY_DAEMON_IMAGE/)
})

test('daemon ingress terminates TLS with generated leaf key and proxies Studio websocket traffic', () => {
  const ingress = text(INGRESS)
  assert.match(ingress, /listen 8443 ssl/)
  assert.match(ingress, /server\.crt/)
  assert.match(ingress, /server\.key/)
  assert.match(ingress, /proxy_pass http:\/\/reliability-app:8080/)
  assert.match(ingress, /proxy_set_header Upgrade/)
})

test('reliability stack stages before bind, guards existing projects, and cleans failed startup', () => {
  const stack = text(STACK)
  assert.match(stack, /source "\$SCRIPT_DIR\/\.\.\/e2e\/lib\/stack-bind\.sh"/)
  assert.match(stack, /stack_check_local_docker/)
  assert.match(stack, /stack_create_tls/)
  assert.match(stack, /stack_bind_environment "https:\/\/127\.0\.0\.1:\$RELIABILITY_INGRESS_PORT" daemon "\$CONTAINER_HTTPS_ORIGIN" "\$RELIABILITY_ENV_NAME"/)
  const appStart = stack.indexOf('compose up --detach reliability-app daemon-ingress')
  assert.ok(appStart >= 0 && appStart < stack.indexOf('compose up workspace-init'))
  assert.ok(stack.indexOf('compose up workspace-init') < stack.indexOf('stack_bind_environment'))
  assert.ok(stack.indexOf('stack_bind_environment') < stack.indexOf('compose up --detach daemon'))
  assert.match(stack, /RELIABILITY_PROJECT_NAME/)
  assert.match(stack, /--skip-build/)
  const guard = 'stack_require_empty_project "$PROJECT_NAME"'
  const build = stack.indexOf('compose build reliability-app daemon')
  const ownership = stack.indexOf('UP_OWNED_STACK=true')
  assert.ok(stack.indexOf(guard) >= 0 && stack.indexOf(guard) < build)
  assert.ok(build < stack.lastIndexOf(guard) && stack.lastIndexOf(guard) < ownership)
  assert.ok(ownership < appStart)
  assert.match(stack, /stack_delete_tls/)
  assert.match(stack, /--sync-minimax/)
  assert.match(stack, /if \[ "\$sync_minimax" = true \]/)
  assert.match(stack, /TEST_MINIMAX_BASE_URL/)
  assert.match(stack, /TEST_MINIMAX_API_KEY/)
})

test('daemon entrypoint executes daemon start by the configured Environment name', () => {
  const result = runEntrypoint({ KK_STUDIO_DAEMON_ENVIRONMENT_NAME: 'z0-reliability' })
  assert.equal(result.status, 0, result.stderr)
  assert.deepEqual(result.argv, [
    'daemon', 'start', 'z0-reliability', '--card-root', '/workspace/.kk-studio/environments',
  ])
})

test('daemon entrypoint rejects a missing Environment name before executing kk-cli', () => {
  const result = runEntrypoint({ KK_STUDIO_DAEMON_ENVIRONMENT_NAME: '' })
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /KK_STUDIO_DAEMON_ENVIRONMENT_NAME must be set/)
  assert.deepEqual(result.argv, [])
})

test('reliability daemon image installs the entrypoint at the configured path', () => {
  const dockerfile = text(DOCKERFILE)
  assert.match(dockerfile, /daemon-entrypoint\.sh/)
  assert.match(dockerfile, /\/usr\/local\/bin\/kk-cli-entrypoint/)
  assert.match(dockerfile, /ENTRYPOINT \["\/usr\/local\/bin\/kk-cli-entrypoint"\]/)
})
