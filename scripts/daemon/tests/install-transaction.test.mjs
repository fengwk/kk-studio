import assert from 'node:assert/strict'
import { chmodSync, copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, unlinkSync, writeFileSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import path from 'node:path'
import { describe, it } from 'node:test'

import {
  SELECTOR,
  InstallFixture,
  sha256Of,
  withTempDir,
  writeExecutable,
} from './support/release-fixture.mjs'

const HOST_OS = process.env.TEST_INSTALLER_HOST_OS ?? (process.platform === 'darwin' ? 'Darwin' : 'Linux')
const markerPath = (fixture) => path.join(fixture.envRoot, '.work', 'managed-live')
const transactionResultPath = (fixture) => path.join(fixture.envRoot, '.work', 'managed-transaction-result')
const installedVersion = (fixture) => spawnSync(path.join(fixture.envRoot, 'lib/kk-cli'), ['--version'], { encoding: 'utf8' }).stdout.trim()

function waitForOperation(fixture, operationId) {
  const file = path.join(fixture.envRoot, 'last-operation.json')
  for (let attempt = 0; attempt < 200; attempt += 1) {
    if (existsSync(file)) {
      const record = JSON.parse(readFileSync(file, 'utf8'))
      if (record.operationId === operationId && record.phase.startsWith('rollback-')) return record
    }
    spawnSync('/bin/sleep', ['0.01'])
  }
  throw new Error(`recovery did not publish its terminal diagnostic: ${file}`)
}

function addUpdateRelease(fixture, binary = null) {
  const asset = `kk-cli-v1.2.0-${fixture.releaseOs}-${fixture.releaseArch}.tar.gz`
  const archive = path.join(fixture.httpDir, asset)
  fixture.buildArchive(archive, null, '1.2.0', binary)
  writeFileSync(`${archive}.sha256`, `${sha256Of(archive)}  ${asset}\n`)
}

function withUpgrade(body) {
  return withTempDir((tmp) => {
    const fixture = new InstallFixture(tmp, { hostOs: HOST_OS })
    const standaloneScript = path.join(tmp, 'downloaded-installer', 'install.sh')
    mkdirSync(path.dirname(standaloneScript), { recursive: true })
    copyFileSync(fixture.script, standaloneScript)
    chmodSync(standaloneScript, 0o755)
    fixture.script = standaloneScript
    fixture.bindCard()
    assert.equal(fixture.run([
      'install', '--env', SELECTOR, '--version', '1.1.1', '--studio', 'https://studio.example.com',
    ], { extraEnv: { KK_STUDIO_BIND_CODE: 'upgrade-test-binding' } }).status, 0)
    addUpdateRelease(fixture)
    const update = (extraEnv = {}) => fixture.run([
      'update', '--env', SELECTOR, '--version', '1.2.0',
    ], { extraEnv: {
      FAKE_SERVICE_VERSION: '1.2.0',
      ...extraEnv,
    } })
    return body({ fixture, update })
  })
}

describe('managed Unix upgrade connection gate', () => {
  it('waits for an exact-version live marker and keeps one PID/generation stable', () =>
    withUpgrade(({ fixture, update }) => {
      const result = update()
      assert.equal(result.status, 0, result.stderr)
      const [version, pid, generation, timestamp] = readFileSync(markerPath(fixture), 'utf8').trim().split(' ')
      assert.equal(version, '1.2.0')
      assert.equal(pid, String(process.pid))
      assert.equal(generation, 'fixture-generation-1')
      assert.match(timestamp, /^\d+$/)
      assert.ok(existsSync(path.join(fixture.envRoot, 'lib/kk-cli')))
    }))

  it('updates and uninstalls an unloaded LaunchAgent without trying to boot it out', { skip: HOST_OS !== 'Darwin' }, () =>
    withUpgrade(({ fixture, update }) => {
      const active = path.join(fixture.state, 'active')
      assert.ok(existsSync(fixture.unitPath))
      unlinkSync(active)
      const result = update()
      assert.equal(result.status, 0, result.stderr)

      unlinkSync(active)
      const uninstalled = fixture.run(['uninstall', '--env', SELECTOR])
      assert.equal(uninstalled.status, 0, uninstalled.stderr)
      assert.ok(!existsSync(fixture.unitPath))
      assert.ok(!existsSync(path.join(fixture.envRoot, 'lib')))
      assert.ok(existsSync(path.join(fixture.envRoot, 'daemon.json')))
      assert.ok(existsSync(path.join(fixture.envRoot, 'daemon.token')))
      const commands = readFileSync(path.join(fixture.state, 'commands'), 'utf8')
      assert.doesNotMatch(commands, /bootout|kickstart/)
    }))

  it('does not accept a nested PID from a stopped LaunchAgent and restores the old version', { skip: HOST_OS !== 'Darwin' }, () =>
    withUpgrade(({ fixture, update }) => {
      const result = update({ FAKE_LAUNCHD_STOPPED: '1' })
      assert.notEqual(result.status, 0)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      assert.match(readFileSync(transactionResultPath(fixture), 'utf8'), /^failed rollback online=false /)
      assert.doesNotMatch(readFileSync(path.join(fixture.state, 'commands'), 'utf8'), /kickstart/)
    }))

  it('rejects a missing live acknowledgement and records its operation identity after rollback', () =>
    withUpgrade(({ fixture, update }) => {
      const operationId = '44444444-4444-4444-8444-444444444444'
      const result = update({ FAKE_WITHHOLD_LIVE: '1', KK_STUDIO_UPDATE_OPERATION_ID: operationId })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /未在期限内确认精确版本连接到 Studio/)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      assert.equal(readFileSync(transactionResultPath(fixture), 'utf8').trim(), `failed rollback online=false target=1.2.0 previous=1.1.1 operationId=${operationId}`)
      const terminal = JSON.parse(readFileSync(path.join(fixture.envRoot, 'last-operation.json'), 'utf8'))
      assert.equal(terminal.operationId, operationId)
      assert.equal(terminal.phase, 'rollback-offline')
      assert.equal(terminal.errorCode, 'rollback-offline')
    }))

  it('rejects a marker for a different exact release version', () =>
    withUpgrade(({ fixture, update }) => {
      const result = update({ FAKE_MARKER_VERSION: '1.1.1' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /未在期限内确认精确版本连接到 Studio/)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      assert.match(readFileSync(transactionResultPath(fixture), 'utf8'), /^failed rollback online=true target=1\.2\.0 previous=1\.1\.1 operationId=[0-9a-f-]{36}\n$/)
    }))

  it('restores only allowlisted journals/config while leaving credential and workspace state untouched', () =>
    withUpgrade(({ fixture, update }) => {
      const root = fixture.envRoot
      const config = path.join(root, `configuration-${'a'.repeat(64)}.json`)
      const journal = path.join(root, 'runtime-invocations.json')
      const token = path.join(root, 'daemon.token')
      const workspace = path.join(root, 'ide', 'workspaces', 'draft.txt')
      mkdirSync(path.dirname(workspace), { recursive: true, mode: 0o700 })
      chmodSync(path.join(root, 'ide'), 0o700)
      chmodSync(path.join(root, 'ide', 'workspaces'), 0o700)
      writeFileSync(config, 'old-config', { mode: 0o600 })
      writeFileSync(journal, 'old-journal', { mode: 0o600 })
      writeFileSync(token, 'old-token', { mode: 0o600 })
      writeFileSync(workspace, 'old-workspace', { mode: 0o600 })
      const result = update({
        FAKE_MARKER_VERSION: '9.9.9',
        FAKE_MUTATE_STATE_FILE: config,
        FAKE_MUTATE_TOKEN_FILE: token,
        FAKE_MUTATE_WORKSPACE_FILE: workspace,
      })
      assert.notEqual(result.status, 0, result.stderr)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      assert.equal(readFileSync(config, 'utf8'), 'old-config')
      assert.equal(readFileSync(journal, 'utf8'), 'old-journal')
      assert.ok(existsSync(path.join(fixture.state, 'state-mutated')), result.stderr)
      assert.equal(readFileSync(token, 'utf8').trim(), 'candidate-token')
      assert.equal(readFileSync(workspace, 'utf8').trim(), 'candidate-workspace')
      assert.match(readFileSync(transactionResultPath(fixture), 'utf8'), /online=false/)
    }))

  it('recovers a published swap from the independent service launcher after installer death', () =>
    withUpgrade(({ fixture }) => {
      const root = fixture.envRoot
      const realMv = spawnSync('which', ['mv'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(realMv)
      const targetLib = path.join(root, 'lib')
      writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh
case "$1:$2" in
  "$FAKE_CARD_WORK/lib:${targetLib}") "${realMv}" "$@" && kill -KILL "$PPID"; exit $? ;;
esac
exec "${realMv}" "$@"
`)
      const operationId = '33333333-3333-4333-8333-333333333333'
      const interrupted = fixture.run(['update', '--env', SELECTOR, '--version', '1.2.0'], {
        extraEnv: { FAKE_SERVICE_VERSION: '1.2.0', KK_STUDIO_UPDATE_OPERATION_ID: operationId },
      })
      assert.notEqual(interrupted.status, 0)
      const transaction = readFileSync(path.join(root, '.work/managed-transaction'), 'utf8').trim().split('|')
      assert.equal(transaction[0], '1')
      assert.equal(transaction[1], 'swap-started')
      assert.equal(transaction[2], '1.2.0')
      assert.equal(transaction[3], '1.1.1')
      assert.equal(transaction[6], operationId)
      assert.match(transaction[7], /^\d+$/)
      assert.equal(installedVersion(fixture), 'kk-cli 1.2.0')

      const launcher = path.join(root, 'managed-launcher.sh')
      const recoveryEnv = {
        ...process.env,
        PATH: `${fixture.bindir}:${process.env.PATH}`,
        HOME: fixture.home,
        FAKE_SERVICE_STATE: fixture.state,
        FAKE_CARD_WORK: path.join(root, '.work'),
        FAKE_SERVICE_PID: String(process.pid),
        FAKE_SERVICE_GENERATION: 'fixture-generation-1',
        TMPDIR: path.join(fixture.root, 'tmp'),
      }
      const busy = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: { ...recoveryEnv, FAKE_DAEMON_BUSY: '1' },
      })
      assert.equal(busy.status, 75, busy.stderr)
      assert.equal(installedVersion(fixture), 'kk-cli 1.2.0')
      assert.match(readFileSync(path.join(root, '.work/managed-transaction'), 'utf8'), /^1\\|swap-started\\|/)

      const recovered = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: recoveryEnv,
      })
      assert.equal(recovered.status, 0, recovered.stderr)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      assert.equal(spawnSync(path.join(root, '.work/failed-lib/kk-cli'), ['--version'], { encoding: 'utf8' }).stdout.trim(), 'kk-cli 1.2.0')
      assert.equal(readFileSync(transactionResultPath(fixture), 'utf8').trim(), `failed rollback online=pending target=1.2.0 previous=1.1.1 operationId=${operationId}`)
      const terminal = waitForOperation(fixture, operationId)
      assert.equal(terminal.operationId, operationId)
      assert.equal(terminal.type, 'update')
      assert.equal(terminal.targetVersion, '1.2.0')
      assert.equal(terminal.phase, 'rollback-offline')
      assert.equal(terminal.result, 'failed')
      assert.equal(terminal.errorCode, 'rollback-offline')
      const terminalRecord = readFileSync(path.join(root, 'last-operation.json'), 'utf8')
      const repeatedStart = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: recoveryEnv,
      })
      assert.equal(repeatedStart.status, 0, repeatedStart.stderr)
      assert.equal(readFileSync(path.join(root, 'last-operation.json'), 'utf8'), terminalRecord)
      assert.match(readFileSync(path.join(root, '.work/managed-transaction'), 'utf8'), /^1\\|rolled-back\\|/)
    }))

  it('stops a failed rollback rename instead of nesting previous-lib and marking the candidate rolled back', () =>
    withUpgrade(({ fixture }) => {
      const root = fixture.envRoot
      const work = path.join(root, '.work')
      const lib = path.join(root, 'lib')
      const targetLib = lib
      const realMv = spawnSync('which', ['mv'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(realMv)
      writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh
case "$1:$2" in
  "$FAKE_CARD_WORK/lib:${targetLib}") "${realMv}" "$@" && kill -KILL "$PPID"; exit $? ;;
esac
exec "${realMv}" "$@"
`)
      const interrupted = fixture.run(['update', '--env', SELECTOR, '--version', '1.2.0'], {
        extraEnv: { FAKE_SERVICE_VERSION: '1.2.0' },
      })
      assert.notEqual(interrupted.status, 0)
      assert.match(readFileSync(path.join(work, 'managed-transaction'), 'utf8'), /^1\|swap-started\|/)

      writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh
if [ "$1" = "${lib}" ] && [ "$2" = "${work}/failed-lib" ]; then
  echo injected rollback rename failure >&2
  exit 1
fi
exec "${realMv}" "$@"
`)
      const launcher = path.join(root, 'managed-launcher.sh')
      const recoveryEnv = {
        ...process.env,
        PATH: `${fixture.bindir}:${process.env.PATH}`,
        HOME: fixture.home,
        FAKE_SERVICE_STATE: fixture.state,
        FAKE_CARD_WORK: work,
        FAKE_SERVICE_PID: String(process.pid),
        FAKE_SERVICE_GENERATION: 'fixture-generation-1',
        TMPDIR: path.join(fixture.root, 'tmp'),
      }
      const failed = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: recoveryEnv,
      })
      assert.notEqual(failed.status, 0, failed.stderr)
      assert.equal(installedVersion(fixture), 'kk-cli 1.2.0')
      assert.ok(!existsSync(path.join(lib, 'previous-lib')), 'old program must not be moved inside candidate lib')
      assert.ok(existsSync(path.join(work, 'previous-lib/kk-cli')), 'old program snapshot must remain available')
      assert.match(readFileSync(path.join(work, 'managed-transaction'), 'utf8'), /^1\|rolling-back\|/)
      assert.equal(existsSync(transactionResultPath(fixture)), false)

      writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh\nexec "${realMv}" "$@"\n`)
      const retried = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: recoveryEnv,
      })
      assert.equal(retried.status, 0, retried.stderr)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      assert.match(readFileSync(path.join(work, 'managed-transaction'), 'utf8'), /^1\|rolled-back\|/)
    }))

  it('restarts an orphaned candidate even without READY, but not a committed candidate', async () => {
    async function exercise(committed) {
      return withUpgrade(async ({ fixture }) => {
        const root = fixture.envRoot
        const work = path.join(root, '.work')
        mkdirSync(work, { recursive: true, mode: 0o700 })
        chmodSync(work, 0o700)
        const operationId = committed ? '66666666-6666-4666-8666-666666666666' : '77777777-7777-4777-8777-777777777777'
        const boot = HOST_OS === 'Linux'
          ? readFileSync('/proc/sys/kernel/random/boot_id', 'utf8').trim()
          : spawnSync(path.join(fixture.bindir, 'sysctl'), ['-n', 'kern.boottime'], { encoding: 'utf8' }).stdout.replace(/\D/g, '')
        const owner = committed ? String(process.pid) : '99999999'
        const started = Date.now()
        const previous = path.join(work, 'previous-lib')
        renameSync(path.join(root, 'lib'), previous)
        mkdirSync(path.join(root, 'lib'), { mode: 0o700 })
        addUpdateRelease(fixture)
        const archive = path.join(fixture.httpDir, `kk-cli-v1.2.0-${fixture.releaseOs}-${fixture.releaseArch}.tar.gz`)
        assert.equal(spawnSync('tar', ['-xzf', archive, '-C', path.join(root, 'lib')]).status, 0)
        const pid = process.pid
        writeFileSync(path.join(work, 'managed-transaction'),
          `1|candidate-pending|1.2.0|1.1.1|${owner}|${boot}|${operationId}|${started}\n`, { mode: 0o600 })
        const env = {
          ...process.env,
          PATH: `${fixture.bindir}:${process.env.PATH}`,
          HOME: fixture.home,
          FAKE_SERVICE_STATE: fixture.state,
          FAKE_CARD_WORK: work,
          FAKE_SERVICE_PID: String(pid),
          FAKE_SERVICE_GENERATION: 'stable-generation',
          FAKE_DAEMON_BUSY: committed ? '1' : '0',
          TMPDIR: path.join(fixture.root, 'tmp'),
        }
        const commandsPath = path.join(fixture.state, 'commands')
        const restartPattern = HOST_OS === 'Linux' ? /--user restart kk-cli-/g : /kickstart -k/g
        const restartCount = () => (readFileSync(commandsPath, 'utf8').match(restartPattern) ?? []).length
        const baselineRestartCount = restartCount()
        const launch = spawnSync('/bin/bash', [path.join(root, 'managed-launcher.sh'), root, SELECTOR], {
          cwd: fixture.root, encoding: 'utf8', env,
        })
        assert.equal(launch.status, 0, `${launch.stderr}${launch.stdout}`)
        assert.equal(readFileSync(path.join(work, 'managed-transaction'), 'utf8').split('|')[1], 'candidate-started')
        if (committed) {
          writeFileSync(path.join(work, 'managed-transaction'),
            `1|committed|1.2.0|1.1.1|${owner}|${boot}|${operationId}|${started}\n`, { mode: 0o600 })
          await new Promise((resolve) => setTimeout(resolve, 1300))
          assert.equal(restartCount(), baselineRestartCount)
        } else {
          for (let attempt = 0; attempt < 200; attempt += 1) {
            if (restartCount() > baselineRestartCount) break
            await new Promise((resolve) => setTimeout(resolve, 10))
          }
          assert.equal(restartCount(), baselineRestartCount + 1)
        }
      })
    }
    await exercise(false)
    await exercise(true)
  })

  for (const [failure, env, message] of [
    ['busy', { FAKE_DAEMON_BUSY: '1' }, /另一个安装操作正在执行/],
    ['preflight', { FAKE_CHECK_FAIL: '1' }, /daemon check .* failed/],
    ['invalid owner', {}, /无法记录未发布升级事务/],
  ]) {
    it(`preserves another prepared upgrade on ${failure}`, () =>
      withUpgrade(({ fixture, update }) => {
        const work = path.join(fixture.envRoot, '.work')
        const owner = failure === 'invalid owner' ? 'invalid' : process.pid
        const files = [
          ['managed-transaction', `1|prepared|1.2.0|1.1.1|${owner}|test-boot|55555555-5555-4555-8555-555555555555|${Date.now()}\n`],
          ['rollback-state/runtime-invocations.json', 'snapshot'],
          ['lib/kk-cli', 'stage'],
        ]
        for (const [name, content] of files) {
          mkdirSync(path.dirname(path.join(work, name)), { recursive: true, mode: 0o700 })
          writeFileSync(path.join(work, name), content, { mode: 0o600 })
        }
        const commands = path.join(fixture.state, 'commands')
        const before = readFileSync(commands)
        const result = update(env)
        assert.equal(result.status, 1, result.stderr)
        assert.match(result.stderr, message)
        for (const [name, content] of files) {
          assert.deepEqual(readFileSync(path.join(work, name)), Buffer.from(content))
        }
        const added = readFileSync(commands).subarray(before.length).toString()
        assert.doesNotMatch(added, /\b(stop|start|restart|bootout|bootstrap|kickstart)\b/)
        assert.ok(existsSync(path.join(fixture.state, 'active')))
        assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
      }))
  }

  function assertReleased(fixture) {
    assert.deepEqual(readdirSync(path.join(fixture.root, 'tmp')), [])
    for (const dir of [fixture.envRoot, path.dirname(fixture.unitPath)]) {
      assert.deepEqual(readdirSync(dir).filter(name => name.includes('.tmp.')), [])
    }
  }

  function exitingLockHelper(fixture, fault) {
    const waitForSignal = fault !== 'readiness'
    const binary = path.join(fixture.root, 'exiting-helper')
    copyFileSync(path.join(fixture.envRoot, 'lib/kk-cli'), `${binary}.delegate`)
    writeExecutable(binary, `#!/bin/sh
case "$1" in
  --version) echo 'kk-cli 1.2.0' ;;
  install-lock)
    if [ "$2" = wait ]; then
      if grep -q '^1|${fault}|' "$FAKE_CARD_WORK/managed-transaction"; then
        kill -USR1 "$PPID"
      fi
      exit 0
    fi
    echo locked
    ${waitForSignal ? 'read -r signal && [ "$signal" = prepared ] || exit 1' : ':'} ;;
  *) exec "${binary}.delegate" "$@" ;;
esac
`)
    addUpdateRelease(fixture, binary)
    // Run these shims in the installer shell so wait can reap its own child.
    const shims = path.join(fixture.root, 'lock-shims.bash')
    if (fault === 'mkdir') return { BASH_ENV: shims }
    writeFileSync(shims, ['prepared', 'candidate-pending'].includes(fault) ? `
lose_lock() {
  echo prepared >&9 && wait "$HELPER_PID" || exit 2
  echo successor > "$FAKE_CARD_WORK/rollback-state/stage"
  echo '1|committed|1.3.0|1.2.0|1234|boot|55555555-5555-4555-8555-555555555555|123456' > "$FAKE_CARD_WORK/managed-transaction"
}
trap lose_lock USR1
sync() { :; }
` : waitForSignal ? `
sync() {
  grep -q '^1|prepared|' "$FAKE_CARD_WORK/managed-transaction" || return 1
  echo prepared >&9 || return 1
  wait "$HELPER_PID" || return 1
  command sync
}
` : `
grep() {
  if [ "\${2:-}" = locked ]; then wait "$HELPER_PID" || return 1; fi
  command grep "$@"
}
sync() { return 1; }
`)
    return { BASH_ENV: shims }
  }

  for (const [step, suffix, target] of [
    ['archive copy', '', 'archive.tar.gz'],
    ['archive extraction', '/lib', 'lib/kk-cli'],
  ]) {
    it(`preserves successor staging on lock loss before ${step}`, () =>
      withUpgrade(({ fixture, update }) => {
        const env = exitingLockHelper(fixture, 'mkdir')
        writeFileSync(env.BASH_ENV, `
mkdir() {
  command mkdir "$@" || return 1
  [ "\${3:-}" = "$FAKE_CARD_WORK${suffix}" ] || return 0
  echo prepared >&9 && wait "$HELPER_PID" || exit 2
  rm -rf "$FAKE_CARD_WORK"
  command mkdir -p "$FAKE_CARD_WORK/lib"
  cp "$DOWNLOADED_ARCHIVE" "$FAKE_CARD_WORK/archive.tar.gz"
  echo successor > "$FAKE_CARD_WORK/${target}"
}
`)
        const result = update(env)
        assert.equal(result.status, 1, result.stderr)
        assert.match(result.stderr, /安装操作锁已失效/)
        assertReleased(fixture)
        const staged = readFileSync(path.join(fixture.envRoot, '.work', target))
        assert.ok(staged.equals(Buffer.from('successor\n')), `unexpected ${step}`)
      }))
  }

  for (const phase of ['prepared', 'candidate-pending']) {
    it(`preserves successor during runtime lock wait at ${phase}`, () =>
      withUpgrade(({ fixture, update }) => {
        const work = path.join(fixture.envRoot, '.work')
        const result = update({ ...exitingLockHelper(fixture, phase), FAKE_WITHHOLD_LIVE: '1' })
        assert.equal(result.status, 1, result.stderr)
        assertReleased(fixture)
        assert.equal(installedVersion(fixture), phase === 'prepared' ? 'kk-cli 1.1.1' : 'kk-cli 1.2.0')
        assert.match(readFileSync(path.join(work, 'managed-transaction'), 'utf8'), /^1\|committed\|1\.3\.0\|/)
        assert.equal(readFileSync(path.join(work, 'rollback-state/stage'), 'utf8'), 'successor\n')
        assert.equal(existsSync(transactionResultPath(fixture)), false)
      }))
  }

  it('leaves existing staging untouched when the lock helper exits at readiness', () =>
    withUpgrade(({ fixture, update }) => {
      const work = path.join(fixture.envRoot, '.work')
      mkdirSync(work, { recursive: true, mode: 0o700 })
      writeFileSync(path.join(work, 'stage'), 'untouched')
      const record = path.join(fixture.envRoot, 'last-operation.json')
      const before = readFileSync(record)
      const result = update(exitingLockHelper(fixture, 'readiness'))
      assert.equal(result.status, 1, result.stderr)
      assert.match(result.stderr, /安装操作锁已失效/)
      assert.equal(readFileSync(path.join(work, 'stage'), 'utf8'), 'untouched')
      assert.deepEqual(readFileSync(record), before)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
    }))

  for (const fault of ['lost lock', 'lost lock before stop', 'changed operation']) {
    it(`preserves successor staging and diagnostics after prepared with ${fault}`, () =>
      withUpgrade(({ fixture, update }) => {
        const root = fixture.envRoot
        const work = path.join(root, '.work')
        const operation = '33333333-3333-4333-8333-333333333333'
        const successor = '55555555-5555-4555-8555-555555555555'
        const lostLock = fault !== 'changed operation'
        const env = lostLock ? exitingLockHelper(fixture, 'sync') : {}
        writeExecutable(path.join(fixture.bindir, 'sync'), `#!/bin/sh
set -e
cd "$FAKE_CARD_WORK"
grep -q '^1|prepared|' managed-transaction
if [ '${lostLock}' = true ]; then
  rm -rf managed-transaction lib rollback-state previous-lib
  mkdir lib
else
  sed 's/${operation}/${successor}/' managed-transaction > replacement
  mv replacement managed-transaction
fi
echo successor > lib/stage
echo '{"operationId":"${successor}"}' > ../last-operation.json
exit ${fault === 'lost lock before stop' ? 0 : 1}
`)
        const commands = path.join(fixture.state, 'commands')
        const before = readFileSync(commands).length
        const result = update({ ...env, KK_STUDIO_UPDATE_OPERATION_ID: operation })
        assert.equal(result.status, 1, result.stderr)
        assert.match(result.stderr, fault === 'lost lock before stop' ? /安装操作锁已失效/ : /无法持久化升级事务/)
        assert.doesNotMatch(readFileSync(commands).subarray(before).toString(), /\b(stop|bootout)\b/)
        assert.equal(readFileSync(path.join(root, 'last-operation.json'), 'utf8'), `{"operationId":"${successor}"}\n`)
        assert.equal(readFileSync(path.join(work, 'lib/stage'), 'utf8'), 'successor\n')
        const txn = path.join(work, 'managed-transaction')
        if (lostLock) {
          assert.equal(existsSync(txn), false)
        } else {
          assert.equal(readFileSync(txn, 'utf8').split('|')[6], successor)
          assert.ok(existsSync(path.join(work, 'previous-lib/kk-cli')))
        }
      }))
  }

  for (const [initial, current] of [
    ['committed', 'helper exited'],
    ['candidate-started', 'removed'],
    ['candidate-started', 'committed'],
    ['prepared', 'corrupt'],
    ['prepared', 'truncated suffix'],
  ]) {
    it(`rechecks ${initial} at lock acquisition when transaction is ${current}`, () =>
      withUpgrade(({ fixture, update }) => {
        const result = update()
        assert.equal(result.status, 0, result.stderr)
        const root = fixture.envRoot
        const txn = path.join(root, '.work/managed-transaction')
        const record = `1|${initial}|1.2.0|1.1.1|${process.pid}|test-boot|55555555-5555-4555-8555-555555555555|${Date.now()}\n`
        writeFileSync(txn, record, { mode: 0o600 })
        // Complete the installer transition between the initial read and the lock acknowledgement.
        const helper = path.join(root, 'lib/kk-cli')
        renameSync(helper, `${helper}.real`)
        writeExecutable(helper, `#!/bin/sh
set -e
if [ "$1" = install-lock ] && [ "$2" = hold ]; then
  case "${current}" in
    'helper exited') echo locked; exit 0 ;;
    removed) rm "${txn}" ;;
    committed) printf '%s' '${record.replace(initial, 'committed')}' > "${txn}" ;;
    corrupt) echo invalid > "${txn}" ;;
    'truncated suffix') printf partial >> "${txn}" ;;
  esac
fi
exec "$0.real" "$@"
`)
        const shim = path.join(fixture.root, 'recovery-shim')
        writeFileSync(shim, 'grep() { wait "$LOCK_PID" && command grep "$@"; }\n')
        const launch = spawnSync('/bin/bash', [path.join(root, 'managed-launcher.sh'), root, SELECTOR], {
          cwd: fixture.root, encoding: 'utf8', env: {
            ...(current === 'helper exited' && { BASH_ENV: shim }),
            ...process.env, PATH: `${fixture.bindir}:${process.env.PATH}`, HOME: fixture.home,
            FAKE_SERVICE_STATE: fixture.state, TMPDIR: path.join(fixture.root, 'tmp'),
          },
        })
        const invalid = current === 'corrupt' || current === 'truncated suffix'
        if (current === 'helper exited') {
          assert.equal(launch.status, 1, launch.stderr)
          assertReleased(fixture)
          assert.equal(readFileSync(txn, 'utf8'), record)
          assert.doesNotMatch(readFileSync(path.join(fixture.state, 'events'), 'utf8'), /daemon start/)
          return
        }
        assert.equal(launch.status, invalid ? 1 : 0, launch.stderr)
        const events = readFileSync(path.join(fixture.state, 'events'), 'utf8')
        if (invalid) {
          assert.equal(readFileSync(txn, 'utf8'), current === 'corrupt' ? 'invalid\n' : `${record}partial`)
          assert.doesNotMatch(events, /daemon start/)
        } else {
          assert.equal(existsSync(txn), false)
          assert.match(events, /daemon start .*version=kk-cli 1\.2\.0/)
        }
        assert.equal(installedVersion(fixture), 'kk-cli 1.2.0')
        assert.equal(existsSync(path.join(root, '.work/failed-lib')), false)
      }))
  }

  it('locks and re-reads an abandoned prepared transaction, then records failure without deleting the stage', () =>
    withUpgrade(({ fixture, update }) => {
      const root = fixture.envRoot
      const work = path.join(root, '.work')
      const stage = path.join(work, 'lib')
      mkdirSync(stage, { recursive: true, mode: 0o700 })
      chmodSync(work, 0o700)
      writeExecutable(path.join(stage, 'kk-cli'), '#!/bin/sh\nprintf "kk-cli 1.2.0\\n"\n')
      mkdirSync(path.join(work, 'previous-lib'), { recursive: true })
      mkdirSync(path.join(work, 'rollback-state'), { recursive: true })
      writeFileSync(path.join(work, 'rollback-state', 'state'), 'snapshot')
      const operationId = '55555555-5555-4555-8555-555555555555'
      writeFileSync(path.join(work, 'managed-transaction'), `1|prepared|1.2.0|1.1.1|99999999|test-boot|${operationId}|${Date.now()}\n`, { mode: 0o600 })
      const launcher = path.join(root, 'managed-launcher.sh')
      const env = {
        ...process.env,
        PATH: `${fixture.bindir}:${process.env.PATH}`,
        HOME: fixture.home,
        FAKE_SERVICE_STATE: fixture.state,
        FAKE_CARD_WORK: work,
        FAKE_SERVICE_PID: String(process.pid),
        TMPDIR: path.join(fixture.root, 'tmp'),
      }
      const busy = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: { ...env, FAKE_DAEMON_BUSY: '1' },
      })
      assert.equal(busy.status, 75, busy.stderr)
      assert.equal(readFileSync(path.join(work, 'managed-transaction'), 'utf8').split('|')[1], 'prepared')
      assert.ok(existsSync(path.join(stage, 'kk-cli')))
      const recovered = spawnSync('/bin/bash', [launcher, root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env,
      })
      assert.equal(recovered.status, 0, recovered.stderr)
      assert.equal(readFileSync(path.join(work, 'managed-transaction'), 'utf8').split('|')[1], 'abandoned')
      assert.ok(existsSync(path.join(stage, 'kk-cli')))
      assert.equal(readFileSync(path.join(work, 'managed-transaction-result'), 'utf8').trim(),
        `failed prepared target=1.2.0 previous=1.1.1 operationId=${operationId} stage=retained`)
      const terminal = JSON.parse(readFileSync(path.join(root, 'last-operation.json'), 'utf8'))
      assert.equal(terminal.operationId, operationId)
      assert.equal(terminal.phase, 'failed')
      assert.equal(terminal.errorCode, 'interrupted-before-publication')
      const retry = update()
      assert.equal(retry.status, 0, retry.stderr)
      assert.equal(installedVersion(fixture), 'kk-cli 1.2.0')
    }))

  function seedRolledBackTransaction(fixture, operationId) {
    const work = path.join(fixture.envRoot, '.work')
    mkdirSync(work, { recursive: true, mode: 0o700 })
    writeFileSync(path.join(work, 'managed-transaction'),
      `1|rolled-back|1.2.0|1.1.1|${process.pid}|test-boot|${operationId}|${Date.now()}\n`, { mode: 0o600 })
    writeFileSync(path.join(work, 'managed-transaction-result'),
      `failed rollback online=pending target=1.2.0 previous=1.1.1 operationId=${operationId}\n`, { mode: 0o600 })
    const liveMarker = path.join(work, 'managed-live')
    const seedMarker = () => writeFileSync(liveMarker,
      `1.1.1 ${process.pid} fixture-generation-1 ${Math.floor(Date.now() / 1000)}\n`, { mode: 0o600 })
    return { seedMarker }
  }

  it('rejects a rolled-back record with a truncated suffix before taking over', () =>
    withUpgrade(({ fixture, update }) => {
      seedRolledBackTransaction(fixture, '66666666-6666-4666-8666-666666666666').seedMarker()
      const txn = path.join(fixture.envRoot, '.work/managed-transaction')
      const damaged = `${readFileSync(txn, 'utf8')}partial`
      writeFileSync(txn, damaged)
      const result = update()
      assert.equal(result.status, 1, result.stderr)
      assert.match(result.stderr, /受管升级事务记录无效/)
      assert.equal(readFileSync(txn, 'utf8'), damaged)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
    }))

  it('continues a new update after an online rolled-back recovery without leaking the old identity', () =>
    withUpgrade(({ fixture, update }) => {
      const oldOperationId = '66666666-6666-4666-8666-666666666666'
      const newOperationId = '77777777-7777-4777-8777-777777777777'
      const { seedMarker } = seedRolledBackTransaction(fixture, oldOperationId)
      seedMarker()
      const result = update({ KK_STUDIO_UPDATE_OPERATION_ID: newOperationId })
      assert.equal(result.status, 0, result.stderr)
      const record = JSON.parse(readFileSync(path.join(fixture.envRoot, 'last-operation.json'), 'utf8'))
      assert.equal(record.operationId, newOperationId)
      assert.equal(record.type, 'update')
      assert.equal(record.targetVersion, '1.2.0')
      assert.equal(record.phase, 'done')
      assert.equal(record.result, 'succeeded')
      assert.equal(record.errorCode, null)
      assert.equal(installedVersion(fixture), 'kk-cli 1.2.0')
    }))

  it('serializes terminal watcher publication with uninstall', async () =>
    withUpgrade(async ({ fixture }) => {
      const operationId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
      const { seedMarker } = seedRolledBackTransaction(fixture, operationId)
      seedMarker()
      const root = fixture.envRoot
      const last = path.join(root, 'last-operation.json')
      const daemon = path.join(root, 'lib/kk-cli')
      const fixtureDaemon = path.join(fixture.root, 'fixture-daemon')
      const lockHelper = path.join(fixture.bindir, 'test-install-lock')
      const gate = path.join(fixture.state, 'terminal-gate')
      const realMv = spawnSync('which', ['mv'], { encoding: 'utf8' }).stdout.trim()
      renameSync(daemon, fixtureDaemon)
      // Both the generated watcher and the uninstall management copy use this same private kernel lock.
      writeExecutable(lockHelper, `#!/usr/bin/env python3
import fcntl, sys
assert sys.argv[1] == ${JSON.stringify(path.dirname(root))}
with open(sys.argv[1] + '/install.lock', 'a') as lock:
    if sys.argv[2:] == ['wait']:
        fcntl.flock(lock, fcntl.LOCK_EX)
        sys.exit(0)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        sys.exit(75)
    print('locked', flush=True)
    sys.stdin.buffer.read()
`)
      writeExecutable(daemon, `#!/bin/sh
if [ "$1:$2" = install-lock:hold ]; then exec "${lockHelper}" "$3"; fi
exec "${fixtureDaemon}" "$@"
`)
      writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh
if [ "$3" = "${last}" ] && grep -Fq '"operationId":"${operationId}"' "$2"; then
  : > "${gate}.ready"
  for attempt in $(seq 1 500); do
    [ ! -f "${gate}.release" ] || break
    /bin/sleep 0.02
  done
  [ -f "${gate}.release" ] || exit 1
  "${realMv}" "$@" || exit $?
  : > "${gate}.published"
  exit 0
fi
exec "${realMv}" "$@"
`)
      const waitForGate = async (phase) => {
        for (let attempt = 0; attempt < 250; attempt += 1) {
          if (existsSync(`${gate}.${phase}`)) return
          await new Promise((resolve) => setTimeout(resolve, 20))
        }
        assert.fail(`terminal watcher did not reach ${phase}`)
      }
      const uninstall = () => fixture.run(['uninstall', '--env', SELECTOR])
      const launch = spawnSync('/bin/bash', [path.join(root, 'managed-launcher.sh'), root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: {
          ...process.env,
          PATH: `${fixture.bindir}:${process.env.PATH}`,
          HOME: fixture.home,
          TMPDIR: path.join(fixture.root, 'tmp'),
          FAKE_SERVICE_STATE: fixture.state,
          FAKE_CARD_WORK: path.join(root, '.work'),
          FAKE_SERVICE_PID: String(process.pid),
        },
      })
      assert.equal(launch.status, 0, launch.stderr)
      let competing
      try {
        await waitForGate('ready')
        competing = uninstall()
      } finally {
        writeFileSync(`${gate}.release`, '')
        await waitForGate('published')
        const released = spawnSync(lockHelper, [path.dirname(root), 'wait'], { timeout: 5000 })
        assert.equal(released.status, 0, released.stderr?.toString())
      }
      assert.notEqual(competing.status, 0, 'uninstall must not run during terminal publication')
      assert.match(competing.stderr, /另一个安装操作正在执行/)
      assert.equal(JSON.parse(readFileSync(last, 'utf8')).phase, 'rollback-online')
      const retry = uninstall()
      assert.equal(retry.status, 0, retry.stderr)
      assert.equal(existsSync(transactionResultPath(fixture)), false)
      const record = JSON.parse(readFileSync(last, 'utf8'))
      assert.equal(record.type, 'uninstall')
      assert.equal(record.result, 'succeeded')
    }))

  it('preserves the interrupted operation diagnostic when a rolled-back recovery stays offline', () =>
    withUpgrade(({ fixture, update }) => {
      const oldOperationId = '88888888-8888-4888-8888-888888888888'
      const currentOperationId = '99999999-9999-4999-8999-999999999999'
      seedRolledBackTransaction(fixture, oldOperationId)
      const result = update({
        FAKE_WITHHOLD_LIVE: '1',
        KK_STUDIO_UPDATE_OPERATION_ID: currentOperationId,
      })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /旧程序已恢复，但未确认重新连接 Studio/)
      const record = JSON.parse(readFileSync(path.join(fixture.envRoot, 'last-operation.json'), 'utf8'))
      assert.equal(record.operationId, oldOperationId)
      assert.equal(record.type, 'update')
      assert.equal(record.targetVersion, '1.2.0')
      assert.equal(record.phase, 'rollback-offline')
      assert.equal(record.result, 'failed')
      assert.equal(record.errorCode, 'rollback-offline')
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
    }))

  it('ignores stale or wrong-process markers', () =>
    withUpgrade(({ fixture, update }) => {
      const result = update({ FAKE_SERVICE_PID: '1' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /未在期限内确认精确版本连接到 Studio/)
      assert.equal(installedVersion(fixture), 'kk-cli 1.1.1')
    }))
})
