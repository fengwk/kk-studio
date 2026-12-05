/** Permanent guards for the reliability kk-cli image and card-start entrypoint. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const ENTRYPOINT = path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon-entrypoint.sh')
const DOCKERFILE = path.join(REPOSITORY_ROOT, 'deploy/reliability/daemon.Dockerfile')
const COMPOSE = path.join(REPOSITORY_ROOT, 'deploy/test/compose.yaml')
const STACK = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/reliability/stack.sh')
const VALIDATE_CARD = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/reliability/validate-card.mjs')
const text = (file) => readFileSync(file, 'utf8')
const CARD_ID = '22222222-2222-2222-2222-222222222222'

function withTempDir(body) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-cli-entrypoint-'))
  try {
    return body(directory)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}

function runEntrypoint(env = {}) {
  return withTempDir((temporary) => {
    const dist = path.join(temporary, 'dist')
    const argvFile = path.join(temporary, 'argv')
    const cardRoot = path.join(temporary, '.kk-studio', 'environments')
    const executable = path.join(dist, 'kk-cli')
    const childEnv = { ...process.env, ...env, KK_STUDIO_DAEMON_DIST: dist, KK_STUDIO_DAEMON_CARD_ROOT: cardRoot, PROBE_ARGV: argvFile }
    mkdirSync(dist)
    writeFileSync(executable, '#!/bin/sh\nprintf \'%s\\n\' "$@" >"$PROBE_ARGV"\n')
    chmodSync(executable, 0o755)
    const result = runScript(ENTRYPOINT, childEnv)
    return { ...result, cardRoot, argv: existsSync(argvFile) ? readFileSync(argvFile, 'utf8').trim().split('\n') : [] }
  })
}

function runScript(script, env) {
  const result = spawnSync('bash', [script], { env, encoding: 'utf8' })
  return { status: result.status, stdout: result.stdout, stderr: result.stderr }
}

test('test intent: reliability compose mounts only an owner-provisioned native card store and no legacy credentials', () => {
  const compose = text(COMPOSE)
  const daemon = compose.slice(compose.indexOf('  daemon:\n'), compose.indexOf('\nvolumes:'))
  assert.ok(daemon.includes('KK_STUDIO_DAEMON_ENVIRONMENT_ID:'))
  assert.ok(daemon.includes('${RELIABILITY_CARD_ROOT:-/dev/null}'))
  assert.ok(daemon.includes('create_host_path: false'))
  assert.ok(daemon.includes('target: /workspace/.kk-studio/environments'))
  assert.ok(daemon.includes('${RELIABILITY_DAEMON_UID:-10001}:${RELIABILITY_DAEMON_GID:-10001}'))
  assert.ok(!daemon.includes('REGISTRATION_TOKEN'))
  assert.ok(!daemon.includes('KK_STUDIO_DAEMON_STUDIO_URL'))
  assert.ok(text(STACK).includes('validate-card.mjs'))
})

test('test intent: reliability image extracts and runs the fixed kk-cli archive executable', () => {
  const dockerfile = text(DOCKERFILE)
  assert.ok(dockerfile.includes('kk-cli-v$version-linux-$arch.tar.gz'))
  assert.ok(dockerfile.includes('test -x /distribution/kk-cli'))
  assert.ok(dockerfile.includes('test -x /opt/kk-studio/daemon/kk-cli'))
  assert.ok(dockerfile.includes('daemon-entrypoint.sh'))
  assert.ok(dockerfile.includes('/usr/local/bin/kk-cli-entrypoint'))
  assert.ok(!dockerfile.includes('daemon-config-cache.mjs'))
  assert.ok(!dockerfile.includes('e2e-studio-login.mjs'))
})

test('test intent: reliability entrypoint executes daemon start with the fixed Environment UUID', () => {
  const entrypoint = text(ENTRYPOINT)
  assert.match(entrypoint, /mkdir -p "\$card_parent"/)
  assert.match(entrypoint, /chmod 700 "\$card_parent"/)
  const result = runEntrypoint()
  assert.equal(result.status, 0, result.stderr)
  assert.deepEqual(result.argv, ['daemon', 'start', CARD_ID, '--card-root', result.cardRoot])
})

test('test intent: an explicit canonical Environment UUID is passed unchanged', () => {
  const id = '123e4567-e89b-12d3-a456-426614174000'
  const result = runEntrypoint({ KK_STUDIO_DAEMON_ENVIRONMENT_ID: id })
  assert.equal(result.status, 0, result.stderr)
  assert.deepEqual(result.argv.slice(0, 3), ['daemon', 'start', id])
  assert.equal(result.argv[3], '--card-root')
  assert.equal(result.argv[4], result.cardRoot)
})

test('test intent: card mount validation accepts private native HTTPS cards and rejects HTTP origins', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-native-card-'))
  const id = CARD_ID
  const card = path.join(root, id)
  mkdirSync(card, { mode: 0o700 })
  const metadataPath = path.join(card, 'daemon.json')
  const tokenPath = path.join(card, 'daemon.token')
  writeFileSync(metadataPath, JSON.stringify({
    studioOrigin: 'https://studio.example.test',
    environmentId: id,
    environmentName: 'docker-reliability',
    studioPublicKey: 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=',
  }), { mode: 0o600 })
  writeFileSync(tokenPath, 'test-token', { mode: 0o600 })
  try {
    let result = spawnSync(process.execPath, [VALIDATE_CARD, root, id, 'docker-reliability'], { encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr)
    writeFileSync(metadataPath, JSON.stringify({
      studioOrigin: 'http://app:8080',
      environmentId: id,
      environmentName: 'docker-reliability',
      studioPublicKey: 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=',
    }), { mode: 0o600 })
    result = spawnSync(process.execPath, [VALIDATE_CARD, root, id, 'docker-reliability'], { encoding: 'utf8' })
    assert.notEqual(result.status, 0)
    assert.match(result.stderr, /trusted HTTPS Studio origin/)
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('test intent: invalid Environment selectors fail before kk-cli executes', () => {
  const result = runEntrypoint({ KK_STUDIO_DAEMON_ENVIRONMENT_ID: 'docker-reliability' })
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /canonical Environment UUID/)
})
