import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { releaseGuards } from '../release-guards.mjs'
import { runDeadcode, unexpectedFindings } from '../deadcode.mjs'
function check(files) {
  const root = mkdtempSync(path.join(tmpdir(), 'release-guards-'))
  try {
    for (const [file, text] of Object.entries(files)) {
      mkdirSync(path.dirname(path.join(root, file)), { recursive: true })
      writeFileSync(path.join(root, file), text)
    }
    return releaseGuards(root, {})
  } finally { rmSync(root, { recursive: true, force: true }) }
}
test('test gates require assignments, not mentions; reachable scripts and child setters enable them', () => {
  for (const source of [
    '@EnabledIfEnvironmentVariable(named = "PROBE", matches = "1")',
    '@DisabledIfSystemProperty(named = "PROBE", matches = "1")',
    'Assumptions.assumeTrue(System.getenv("PROBE") != null);',
    'Assumptions.assumeTrue(System.getProperty("PROBE") != null);',
    'it.runIf(process.env.PROBE === "1")("probe", () => {})',
    'it.skipIf(!process.env.PROBE)("probe", () => {})',
    'const peer = process.env.PROBE; describe.runIf(peer)("probe", () => {})',
    'if os.Getenv("PROBE") == "" { t.Skip("peer") }',
  ]) {
    const files = { 'server/ProbeTest.java': source }
    assert.equal(check(files).length, 1, source)
    assert.equal(check({ ...files, '.github/workflows/test.yml': '# PROBE' }).length, 1)
    assert.deepEqual(check({ ...files, '.github/workflows/test.yml': 'run: scripts/probe.sh', 'scripts/probe.sh': 'PROBE=1 test' }), [])
    assert.deepEqual(check({ ...files, 'server/DriverTest.java': 'env.put("PROBE", "peer");' }), [])
  }
})
test('Go skip instructions do not enable a gate without a reachable CI assignment', () => {
  const file = 'environment/internal/lsp/typescript_library_test.go'
  const files = {
    [file]: `if os.Getenv("KK_STUDIO_TEST_TS_LSP") != "1" {
      t.Skip("set KK_STUDIO_TEST_TS_LSP=1 to install pinned npm packages and run the real server")
    }`,
    'scripts/dev/verify/production-interop.sh': '(cd environment && KK_STUDIO_TEST_TS_LSP=1 go test -count=1 ./internal/localagent ./internal/skillstore ./internal/lsp)',
  }
  const error = `${file}: test gate KK_STUDIO_TEST_TS_LSP has no CI or child-process assignment`
  assert.deepEqual(check(files), [error])
  const workflow = '.github/workflows/test.yml'
  assert.deepEqual(check({ ...files, [workflow]: '# run: scripts/dev/verify/production-interop.sh\nrun: echo KK_STUDIO_TEST_TS_LSP=1' }), [error])
  assert.deepEqual(check({ ...files, [workflow]: 'run: scripts/dev/verify/production-interop.sh' }), [])
})
test('CI assignments must precede the command, not appear in its arguments', () => {
  const files = { 'server/ProbeTest.java': '@EnabledIfEnvironmentVariable(named = "PROBE", matches = "1")' }
  const workflow = '.github/workflows/test.yml'
  assert.deepEqual(check({ ...files, [workflow]: 'run: A=1 PROBE=1 test' }), [])
  assert.deepEqual(check({ ...files, [workflow]: 'run: echo A=1 PROBE=1' }), [
    'server/ProbeTest.java: test gate PROBE has no CI or child-process assignment',
  ])
})
test('only explicit child setters count in test sources', () => {
  const files = { 'environment/probe_test.go': 'if os.Getenv("PROBE") == "" { t.Skip("PROBE=1") }' }
  assert.equal(check({ ...files, 'client/driver.test.ts': 'const PROBE = 1; // example' }).length, 1)
  for (const [file, setter] of [
    ['server/DriverTest.java', 'System.setProperty("PROBE", "1");'],
    ['server/DriverTest.java', 'builder.command("java", "-DPROBE=1");'],
    ['environment/driver_test.go', 't.Setenv("PROBE", "1")'],
    ['environment/driver_test.go', 'cmd.Env = append(os.Environ(), "PROBE=1")'],
    ['client/driver.test.ts', 'process.env.PROBE = "1"'],
    ['client/driver.test.ts', 'const env = { ...process.env, PROBE: "1" }'],
    ['client/driver.test.ts', 'spawn(cmd, [], { env: { PROBE: "1" } })'],
  ]) {
    assert.deepEqual(check({ ...files, [file]: setter }), [], setter)
  }
})
test('protocol docs and Go must match Java, stale claims fail', () => {
  const base = { 'server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodec.java': 'PROTOCOL_VERSION = 9;' }
  assert.deepEqual(check({ ...base, 'docs/protocol.md': '版本 7，version=7，capability_version=7' }), [])
  for (const claim of ['控制协议版本：', 'REGISTER(v', 'protocolVersion: ', 'protocol_version=']) {
    assert.deepEqual(check({ ...base, 'docs/protocol.md': claim + '9)' }), [])
    assert.equal(check({ ...base, 'docs/protocol.md': claim + '7)' }).length, 1)
  }
  assert.equal(check({ ...base, 'environment/internal/protocol/codec.go': 'ControlProtocolVersion = 7' }).length, 1)
  const register = 'server/platform/daemon-server/src/main/protocol/golden/register/register.textproto'
  assert.deepEqual(check({ ...base, [register]: 'protocol_version: 9\n' }), [])
  assert.equal(check({ ...base, [register]: 'protocol_version: 7\n' }).length, 1)
  assert.equal(check({ ...base, [register]: '' }).length, 1)
})
test('deadcode accepts only the exact reflection exception; seeded unused function fails', () => {
  assert.deepEqual(unexpectedFindings('internal/lsp/protocol.go:274:25: unreachable func: SymbolKind.UnmarshalJSON\n'), [])
  assert.equal(unexpectedFindings('internal/lsp/protocol.go:300:1: unreachable func: unused\n').length, 1)
})
test('npm-only audit fails closed on a seeded vulnerability without invoking Maven', async () => {
  const { spawnSync } = await import('node:child_process')
  const { chmodSync } = await import('node:fs')
  const root = mkdtempSync(path.join(tmpdir(), 'audit-guard-'))
  try {
    const npm = path.join(root, 'npm')
    // Arguments are --prefix <project> audit --audit-level=low.
    writeFileSync(npm, '#!/bin/sh\n[ "$3" = audit ] && [ "$4" = "--audit-level=low" ] || exit 9\nexit "${AUDIT_RESULT:-0}"\n')
    chmodSync(npm, 0o755)
    const script = new URL('../../supply-chain/audit.sh', import.meta.url)
    const run = result => spawnSync('bash', [script.pathname, 'npm'], {
      env: { ...process.env, PATH: root + ':' + process.env.PATH, AUDIT_RESULT: result }, encoding: 'utf8',
    })
    assert.equal(run('0').status, 0)
    assert.equal(run('1').status, 1)
  } finally { rmSync(root, { recursive: true, force: true }) }
})

test('deadcode installs once for the host before analyzing all target OSes', () => {
  const calls = []
  const run = (command, args, options) => {
    calls.push({ command, args, env: options.env })
    if (command === 'go') {
      assert.deepEqual(args, ['install', 'golang.org/x/tools/cmd/deadcode@v0.52.0'])
      assert.equal(options.env.GOOS, undefined)
      assert.equal(options.env.GOARCH, undefined)
    } else {
      assert.equal(calls[0].command, 'go')
      assert.equal(path.dirname(command), calls[0].env.GOBIN)
      assert.deepEqual(args, ['./...'])
    }
    return { status: 0, stdout: '', stderr: '' }
  }
  assert.equal(runDeadcode(run, { GOOS: 'windows', GOARCH: 'arm64' }), 0)
  assert.equal(calls.length, 4)
  assert.deepEqual(calls.slice(1).map(call => call.env.GOOS), ['linux', 'darwin', 'windows'])
})
