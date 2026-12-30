import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../dev/lib/repo-root.mjs'
import { writeExecutable } from './support/release-fixture.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'scripts/daemon/smoke-candidate.sh')
const readScript = () => readFileSync(SCRIPT, 'utf8')

function runGate(args) {
  const dir = mkdtempSync(path.join(tmpdir(), 'smoke-candidate-gate-'))
  try {
    const bin = path.join(dir, 'bin')
    writeExecutable(path.join(bin, 'uname'), '#!/bin/sh\ncase "$1" in -s) echo Linux ;; -m) echo x86_64 ;; esac\n')
    writeExecutable(path.join(bin, 'docker'), '#!/bin/sh\n[ "$1 $2" = "compose version" ] && exit 0\nexit 1\n')
    const javaHome = path.join(dir, 'jdk')
    writeExecutable(path.join(javaHome, 'bin/keytool'), '#!/bin/sh\nexit 0\n')
    return spawnSync('bash', [SCRIPT, ...args], {
      encoding: 'utf8',
      env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, JAVA_HOME: javaHome, KK_LOCALAGENT_TEST_BINARY: '' },
    })
  }
  finally {
    rmSync(dir, { recursive: true, force: true })
  }
}

function writeArchivePair(dir, name) {
  mkdirSync(dir, { recursive: true })
  const archive = path.join(dir, name)
  writeFileSync(archive, `archive for ${name}`)
  writeFileSync(`${archive}.sha256`, `${'0'.repeat(64)}  ${name}\n`)
  return archive
}

test('smoke-candidate has valid bash syntax', () => {
  const syntax = spawnSync('bash', ['-n', SCRIPT], { encoding: 'utf8' })
  assert.equal(syntax.status, 0, syntax.stderr)
})

test('smoke-candidate help and source expect different versions installed A then updated to B', () => {
  const help = spawnSync('bash', [SCRIPT, '--help'], { encoding: 'utf8' })
  assert.equal(help.status, 0, help.stderr)
  assert.match(help.stdout, /different versions/)
  assert.doesNotMatch(help.stdout, /same-version/)

  const source = readScript()
  assertIncludesOrdered(source, [
    'environment_id=${daemon_selector#*.}',
    '"$app_origin/api/auth/deployment"',
    '[ "$daemon_selector" = "$api_selector" ]',
    'card_dir="/workspace/.kk-studio/environments/$daemon_selector"',
    'issue-bind-code.mjs" --studio "$app_origin" --environment-id "$environment_id"',
    '_ "$daemon_selector" "$VERSION_A"',
    'wait_ready "$VERSION_A"',
    'update --env "$daemon_selector"',
    'wait_ready "$VERSION_B"',
    'uninstall --env "$daemon_selector"',
  ])
  assertIncludesOrdered(source, ['"$VERSION_A"', '"$VERSION_B"'])
  assert.match(source, /install\.sh install[^\n]*--version "\$2"[^\n]*\n[^\n]*"\$VERSION_A"/)
  assert.match(source, /install\.sh update[^\n]*"\$VERSION_B"/)
  assert.ok(!source.includes('(same version)'))
  assert.ok(source.includes('_ "$ASSET_A" "$ASSET_B"'), 'container validation must receive both asset names')
  assert.ok(source.includes('[ "$VERSION_A" != "$VERSION_B" ]'))
})

function assertIncludesOrdered(source, needles) {
  let previous = -1
  for (const needle of needles) {
    const current = source.indexOf(needle, previous + 1)
    assert.ok(current > previous, `${needle} missing or out of order`)
    previous = current
  }
}

test('smoke-candidate rejects same-version inputs and accepts distinct versions past the gate', (t) => {
  const dir = mkdtempSync(path.join(tmpdir(), 'smoke-candidate-archives-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  const oldArchive = writeArchivePair(path.join(dir, 'old'), 'kk-cli-v1.1.1-linux-amd64.tar.gz')
  const sameOtherDir = writeArchivePair(path.join(dir, 'same'), 'kk-cli-v1.1.1-linux-amd64.tar.gz')
  const newArchive = writeArchivePair(path.join(dir, 'new'), 'kk-cli-v1.2.0-linux-amd64.tar.gz')

  const same = runGate([oldArchive, sameOtherDir])
  assert.notEqual(same.status, 0)
  assert.match(same.stderr, /different versions/)
  assert.doesNotMatch(same.stderr, /KK_LOCALAGENT_TEST_BINARY/)

  const distinct = runGate([oldArchive, newArchive])
  assert.notEqual(distinct.status, 0)
  assert.doesNotMatch(distinct.stderr, /different versions|expected kk-cli-v/)
  assert.match(distinct.stderr, /KK_LOCALAGENT_TEST_BINARY/)
})
