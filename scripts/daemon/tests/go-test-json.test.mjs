import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import test from 'node:test'
import path from 'node:path'

import { repositoryRoot } from '../../dev/lib/repo-root.mjs'

const ROOT = repositoryRoot()
const SCRIPT = '../scripts/daemon/go-test-json.mjs'
const NATIVE_PACKAGE = 'github.com/fengwk/kk-studio/environment/internal/native'
const required = [
  'TestWindowsInstallerACLAndProgramSnapshot',
  'TestWindowsInstallerACLAndProgramSnapshot/recovery_from_PowerShell_7',
  'TestWindowsJobProtocol_OwnerCloseJoinsWaitBeforeClosingHandles',
  'TestWindowsEnvironmentBlock_FiltersAndSortsEntries',
  'TestWindowsSupervisor_EnvironmentBlockNormalizesKeysAndRejectsInvalidNames',
]

function run(events, runnerOs) {
  const scratch = mkdtempSync(path.join(tmpdir(), 'kk-go-test-json-'))
  try {
    const file = path.join(scratch, 'events.json')
    writeFileSync(file, `${events.map((event) => JSON.stringify(event)).join('\n')}\n`)
    return spawnSync(process.execPath, [SCRIPT, file], {
      cwd: path.join(ROOT, 'environment'),
      encoding: 'utf8',
      env: { ...process.env, RUNNER_OS: runnerOs },
    })
  } finally {
    rmSync(scratch, { recursive: true, force: true })
  }
}

const event = (Test, Action, Package = NATIVE_PACKAGE, extra = {}) => ({ Package, Test, Action, ...extra })
const lifecycle = (name, Package = NATIVE_PACKAGE) => [
  event(name, 'run', Package),
  event(name, 'output', Package, { Output: 'private fixture output must not be printed' }),
  event(name, 'pause', Package),
  event(name, 'cont', Package),
]

test('Go JSON acceptance counts only terminal pass/skip events for all packages and native', () => {
  const result = run([
    ...lifecycle('TestSmall', 'example/small'),
    event('TestSmall', 'pass', 'example/small'),
    ...lifecycle('TestSmall/sub', 'example/small'),
    event('TestSmall/sub', 'skip', 'example/small'),
    ...lifecycle('TestNative', NATIVE_PACKAGE),
    event('TestNative', 'pass', NATIVE_PACKAGE),
  ], 'Linux')
  assert.equal(result.status, 0, result.stderr)
  assert.match(result.stdout, /^Go test events: pass=2, skip=1; internal\/native: pass=1, skip=0$/m)
  assert.doesNotMatch(result.stdout, /Package|Action|private fixture|example\/small/)
})

test('rejects empty reports and diagnoses failures without printing subtest arguments', () => {
  assert.equal(run([], 'Linux').status, 1)
  const result = run([
    ...lifecycle('TestNative/private-argument'),
    event('TestNative/private-argument', 'output', NATIVE_PACKAGE, { Output: '    logic_test.go:42: private diagnostic' }),
    event('TestNative/private-argument', 'output', NATIVE_PACKAGE, { Output: '    install-windows-acl.ps1:123\n' }),
    event('TestNative/private-argument', 'output', NATIVE_PACKAGE, { Output: '    install.ps1:456\n' }),
    event('TestNative/private-argument', 'output', NATIVE_PACKAGE, { Output: '    private.ps1:987\n' }),
    event('TestNative/private-argument', 'fail'),
    { Action: 'build-output', ImportPath: 'example/util', Output: 'C:\\private\\file.go:17:4: private error' },
    { Package: 'example/build', Action: 'fail', FailedBuild: 'example/util' },
  ], 'Linux')
  assert.equal(result.status, 1)
  assert.match(result.stderr, /internal\/native:TestNative \(logic_test\.go:42, install-windows-acl\.ps1:123, install\.ps1:456\)/)
  assert.match(result.stderr, /example\/build/)
  assert.match(result.stderr, /example\/util \(file\.go:17:4\)/)
  assert.doesNotMatch(result.stderr + result.stdout, /private/)
})

test('a package timeout exposes only the unfinished top-level test and source location', () => {
  const pkg = 'example/timeout'
  const events = [
    event('TestNative', 'pass'),
    ...lifecycle('TestFinished', pkg),
    event('TestFinished', 'pass', pkg),
    ...lifecycle('TestBlocked', pkg),
    event('TestBlocked/private-value', 'output', pkg, { Output: '/private/worker_test.go:81 +0x45' }),
  ]
  for (const report of [events, [...events, { Package: pkg, Action: 'fail' }]]) {
    const result = run(report, 'Linux')
    assert.equal(result.status, 1)
    assert.match(result.stderr, /unfinished: example\/timeout:TestBlocked \(worker_test\.go:81\)/)
    assert.doesNotMatch(result.stderr + result.stdout, /private|Finished/)
  }
})

test('Windows native acceptance requires exactly one passing result in the exact package', () => {
  const result = run(required.flatMap((name) => [...lifecycle(name), event(name, 'pass')]), 'Windows')
  assert.equal(result.status, 0, result.stderr)
  for (const name of required) {
    assert.match(result.stdout, new RegExp(`${name}: pass`))
  }
})

test('Windows native acceptance rejects missing, skips, failures, duplicates, and wrong-package lookalikes', () => {
  const valid = required.map((name) => event(name, 'pass'))
  const cases = [
    valid.slice(1),
    valid.map((item, index) => (index === 1 ? { ...item, Action: 'skip' } : item)),
    [...valid.slice(0, -1), { ...valid.at(-1), Action: 'fail' }],
    [...valid, valid[0]],
    valid.map((item) => ({ ...item, Package: 'github.com/fengwk/kk-studio/other' })),
  ]
  for (const events of cases) {
    const result = run(events, 'Windows')
    assert.notEqual(result.status, 0)
    assert.doesNotMatch(result.stdout + result.stderr, /private fixture output|Output|args|arguments/)
  }
})
