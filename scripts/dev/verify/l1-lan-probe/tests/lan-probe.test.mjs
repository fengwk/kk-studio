import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const PROBE_DIR = path.dirname(HERE)
const REPO_ROOT = path.resolve(PROBE_DIR, '..', '..', '..', '..')
const browserModule = await import('../browser.cjs')
const { collectProbeFailures } = browserModule.default ?? browserModule

const secureApis = ['randomUUID', 'subtle', 'webLocks', 'serviceWorker']

function passingEvidence() {
  const business = ['twoTabs', 'broadcastChannel', 'websocket', 'sha256', 'httpUpload', 'tempPublish', 'P720', 'P1080', 'ORIGINAL', 'rtc']
  const checks = Object.fromEntries([...business, ...secureApis].map((name) => [name, { ok: true }]))
  const bridge = structuredClone(checks)
  for (const name of secureApis) bridge[name] = { ok: false, status: 'unsupported' }
  const ide = () => ({
    savedOnDisk: true,
    ...Object.fromEntries(
      ['load', 'secureContext', 'openEditSave', 'search', 'terminal', 'refresh', 'webview'].map((name) => [name, { ok: true }]),
    ),
  })
  return {
    synthetic: { bridge: { checks: bridge }, localhost: { checks } },
    ide: { bridge: ide(), localhost: ide() },
  }
}

test('only bridge expects unavailable secure APIs; business checks remain mandatory', () => {
  assert.deepEqual(collectProbeFailures(passingEvidence()), [])
  function reject(label, name, result) {
    const evidence = passingEvidence()
    const { checks } = evidence.synthetic[label]
    if (result) checks[name] = result
    else delete checks[name]
    const failures = collectProbeFailures(evidence)
    assert.equal(failures.length, 1)
    assert.ok(failures[0].startsWith(`synthetic ${label} ${name}:`))
  }
  for (const name of secureApis) {
    reject('localhost', name, { ok: false, status: 'unsupported' })
    reject('bridge', name, { ok: true })
    reject('bridge', name, { ok: false, error: 'unexpected exception' })
    reject('bridge', name)
  }
  for (const label of ['bridge', 'localhost']) {
    reject(label, 'httpUpload', { ok: false, status: 'unsupported' })
    reject(label, 'rtc')
  }
})

test('collectProbeFailures flags failed, not-run, or missing checks and run errors', () => {
  assert.equal(typeof collectProbeFailures, 'function')
  assert.deepEqual(collectProbeFailures(passingEvidence()), [])

  const failedCheck = passingEvidence()
  failedCheck.synthetic.bridge.checks.websocket = { ok: false, error: 'timeout' }
  assert.ok(collectProbeFailures(failedCheck).some((line) => line.includes('bridge') && line.includes('websocket')))

  const notRun = passingEvidence()
  notRun.synthetic.localhost.checks.sha256 = { ok: false, status: 'not-run' }
  assert.ok(collectProbeFailures(notRun).some((line) => line.includes('sha256')))

  const syntheticError = passingEvidence()
  syntheticError.synthetic.localhost = { error: 'did not load the synthetic probe' }
  assert.ok(collectProbeFailures(syntheticError).some((line) => line.includes('localhost')))

  const ideFailure = passingEvidence()
  ideFailure.ide.bridge.terminal = { ok: false, status: 'failed', error: 'marker missing' }
  assert.ok(collectProbeFailures(ideFailure).some((line) => line.includes('bridge') && line.includes('terminal')))

  const unconfirmedSave = passingEvidence()
  unconfirmedSave.ide.bridge.savedOnDisk = false
  delete unconfirmedSave.ide.localhost.savedOnDisk
  assert.deepEqual(collectProbeFailures(unconfirmedSave), [
    'ide bridge savedOnDisk: edited line not verified',
    'ide localhost savedOnDisk: edited line not verified',
  ])

  const missingLabel = passingEvidence()
  missingLabel.ide.localhost = undefined
  assert.ok(collectProbeFailures(missingLabel).length > 0)
})

test('in-container.sh exits with browser probe status and still writes listener report', (t) => {
  // Container script must not abort before recording post-stop listener state.
  const base = mkdtempSync(path.join(tmpdir(), 'kk-l1-incontainer-'))
  t.after(() => rmSync(base, { recursive: true, force: true }))
  const binDir = path.join(base, 'bin')
  mkdirSync(binDir)
  writeStub(binDir, 'mkdir', `#!/usr/bin/env bash
set -eu
[[ $1 == -p ]]
shift
for dir in "$@"; do
  printf '%s\\n' "$dir" >> "$SANDBOX_WORK/dirs"
  resolved=$(realpath -m -- "$dir")
  [[ $resolved == "$SANDBOX_WORK/"* ]] || exit 91
done
exec /bin/mkdir -p -- "$@"
`)
  writeStub(binDir, 'ip', `#!/usr/bin/env bash
if [[ "$*" == '-4 -o addr show scope global' ]]; then
  echo '2: eth0 inet 172.20.0.2/16 brd 172.20.255.255 scope global eth0'
fi
`)
  writeStub(binDir, 'curl', '#!/usr/bin/env bash\nexit 0\n')
  writeStub(binDir, 'ss', '#!/usr/bin/env bash\nexit 0\n')
  writeStub(binDir, 'node', `#!/usr/bin/env bash
if [[ "$1" == "$SANDBOX_WORK/browser.cjs" ]]; then
  printf '%s\\n' "$HOME" "$XDG_CONFIG_HOME" "$XDG_CACHE_HOME" > "$SANDBOX_WORK/browser-env"
  printf '{"failed":true}\\n' > "$SANDBOX_WORK/reports/results.json"
  exit "$TEST_BROWSER_RC"
fi
exec "$REAL_NODE" "$@"
`)

  const scriptTemplate = readFileSync(path.join(PROBE_DIR, 'in-container.sh'), 'utf8')
  for (const rc of [0, 7]) {
    const runWork = path.join(base, `run-${rc}`)
    mkdirSync(path.join(runWork, 'reports'), { recursive: true })
    mkdirSync(path.join(runWork, 'code-server/bin'), { recursive: true })
    writeFileSync(path.join(runWork, 'probe-server'), '#!/bin/sh\nsleep 30\n')
    writeFileSync(path.join(runWork, 'code-server/bin/code-server'), '#!/bin/sh\necho code-server-test\n')
    chmodSync(path.join(runWork, 'probe-server'), 0o755)
    chmodSync(path.join(runWork, 'code-server/bin/code-server'), 0o755)
    const scriptPath = path.join(base, `in-container-${rc}.sh`)
    writeFileSync(scriptPath, scriptTemplate.replace(/\/work\b/g, () => runWork).replaceAll('/tmp/l1-home', () => `${runWork}/l1-home`))

    const result = spawnSync('bash', [scriptPath], {
      env: {
        ...process.env,
        PATH: `${binDir}:${process.env.PATH}`,
        REAL_NODE: process.execPath,
        SANDBOX_WORK: runWork,
        TEST_BROWSER_RC: String(rc),
      },
      encoding: 'utf8',
      timeout: 30_000,
    })
    assert.equal(result.error, undefined)
    assert.equal(result.status, rc, `${result.stdout}\n${result.stderr}`)
    const home = path.join(runWork, 'l1-home')
    const dirs = readFileSync(path.join(runWork, 'dirs'), 'utf8').trimEnd().split('\n')
    assert.deepEqual(dirs.slice(0, 2), [`${home}/config`, `${home}/cache`])
    assert.deepEqual(readFileSync(path.join(runWork, 'browser-env'), 'utf8').trimEnd().split('\n'),
      [home, `${home}/config`, `${home}/cache`])
    assert.ok(existsSync(path.join(runWork, 'reports/results.json')))
    assert.ok(existsSync(path.join(runWork, 'reports/remaining-listeners.txt')))
  }
})

function writeStub(binDir, name, content) {
  const file = path.join(binDir, name)
  writeFileSync(file, content)
  chmodSync(file, 0o755)
}

test('run.sh exits with container exit code and copies probe reports on failure', (t) => {
  // Fake docker never contacts a daemon; it only simulates container exit codes and bind-mount reports.
  const base = mkdtempSync(path.join(tmpdir(), 'kk-l1-runsh-'))
  t.after(() => rmSync(base, { recursive: true, force: true }))
  const binDir = path.join(base, 'bin')
  mkdirSync(binDir)
  mkdirSync(path.join(base, 'fake-root/environment'), { recursive: true })
  copyFileSync(
    path.join(REPO_ROOT, 'environment/runtime-manifest.json'),
    path.join(base, 'fake-root/environment/runtime-manifest.json'),
  )
  const browser = path.join(base, 'chrome-headless-shell')
  writeStub(binDir, 'browser-stub', '#!/bin/sh\nexit 0\n')
  writeStub(path.dirname(browser), path.basename(browser), '#!/bin/sh\nexit 0\n')
  chmodSync(browser, 0o755)

  writeStub(binDir, 'mktemp', '#!/bin/sh\nexec /usr/bin/mktemp -d "$FAKE_STATE_DIR/l1-lan-probe.XXXXXXXX"\n')
  writeStub(binDir, 'git', '#!/usr/bin/env bash\nif [[ "$1" == "-C" ]]; then echo "$FAKE_ROOT"; exit 0; fi\nexit 0\n')
  writeStub(binDir, 'curl', `#!/usr/bin/env bash
while (($#)); do
  if [[ "$1" == "-o" ]]; then printf 'tarball' > "$2"; shift 2; continue; fi
  shift
done
exit 0
`)
  writeStub(binDir, 'sha256sum', '#!/usr/bin/env bash\nwhile IFS= read -r _line; do :; done || true\necho "archive: OK"\nexit 0\n')
  writeStub(binDir, 'tar', `#!/usr/bin/env bash
while (($#)); do
  if [[ "$1" == "-C" ]]; then mkdir -p "$2/bin"; shift 2; continue; fi
  shift
done
exit 0
`)
  writeStub(binDir, 'npm', '#!/usr/bin/env bash\nexit 0\n')
  writeStub(binDir, 'go', `#!/usr/bin/env bash
while (($#)); do
  if [[ "$1" == "-o" ]]; then printf '#!/bin/sh\\n' > "$2"; chmod +x "$2"; shift 2; continue; fi
  shift
done
exit 0
`)
  writeStub(binDir, 'docker', `#!/usr/bin/env bash
set -u
[[ "$1" == "--host" ]] && shift 2
case "$1" in
  context) echo "unix:///tmp/fake-docker.sock" ;;
  image) exit 0 ;;
  network)
    case "$2" in
      create) echo net-id ;;
      inspect) echo "driver=bridge internal=true" ;;
      ls) : ;;
      rm) : ;;
    esac
    ;;
  create)
    for arg in "$@"; do
      case "$arg" in
        type=bind,src=*,dst=/work)
          rest="\${arg#type=bind,src=}"
          printf '%s' "\${rest%,dst=/work}" > "$FAKE_STATE_DIR/mount-src"
          ;;
      esac
    done
    echo container-id
    ;;
  inspect)
    if [[ "$*" == *".State.ExitCode"* ]]; then echo "$FAKE_CONTAINER_RC"; else echo "ports={} dns=[\\"127.0.0.1\\"]"; fi
    ;;
  start)
    src=$(cat "$FAKE_STATE_DIR/mount-src")
    printf '{"checks":{"rtc":{"ok":false}}}\\n' > "$src/reports/results.json"
    exit "$FAKE_CONTAINER_RC"
    ;;
  ps) : ;;
  rm) exit 0 ;;
  *) exit 0 ;;
esac
`)

  for (const rc of [0, 7]) {
    const fakeRoot = path.join(base, `root-${rc}`)
    const stateDir = path.join(base, `state-${rc}`)
    mkdirSync(path.join(fakeRoot, 'environment'), { recursive: true })
    mkdirSync(stateDir)
    copyFileSync(
      path.join(REPO_ROOT, 'environment/runtime-manifest.json'),
      path.join(fakeRoot, 'environment/runtime-manifest.json'),
    )
    const result = spawnSync('bash', [path.join(PROBE_DIR, 'run.sh')], {
      cwd: base,
      env: {
        ...process.env,
        PATH: `${binDir}:${process.env.PATH}`,
        L1_CHROMIUM: browser,
        DOCKER_CONTEXT: '',
        DOCKER_HOST: 'unix:///tmp/fake.sock',
        FAKE_ROOT: fakeRoot,
        FAKE_STATE_DIR: stateDir,
        FAKE_CONTAINER_RC: String(rc),
      },
      encoding: 'utf8',
      timeout: 60_000,
    })
    assert.equal(result.error, undefined)
    assert.equal(result.status, rc, `${result.stdout}\n${result.stderr}`)
    const reportRoot = path.join(fakeRoot, 'reports/l1-lan-probe')
    const dirs = readdirSync(reportRoot)
    assert.equal(dirs.length, 1, JSON.stringify(dirs))
    const runDir = path.join(reportRoot, dirs[0])
    assert.ok(existsSync(path.join(runDir, 'results.json')))
    const cleanup = readFileSync(path.join(runDir, 'cleanup.txt'), 'utf8')
    assert.ok(cleanup.includes(`runner_exit=${rc}`), cleanup)
    assert.ok(cleanup.includes('cleanup_verified=true'), cleanup)
  }
})
