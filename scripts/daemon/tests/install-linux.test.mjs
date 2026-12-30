/**
 * Contract tests for `scripts/daemon/install.sh` on Linux (systemd): per-card selector layout, install
 * and update semantics, service ownership, status, uninstall and cleanup.
 *
 * The fixture shims curl/uname/service managers and provides a fake kk-cli for card binding,
 * validation and the lock helper. The installer still performs its real permission checks, SHA256
 * verification, archive validation, helper ordering and atomic publication from `.work`; no real
 * service is registered.
 */

import assert from 'node:assert/strict'
import { accessSync, chmodSync, constants, copyFileSync, existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, readlinkSync, rmdirSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { describe, it } from 'node:test'
import { spawnSync } from 'node:child_process'

import {
  SELECTOR,
  InstallFixture,
  SECOND_SELECTOR,
  sha256Of,
  withTempDir,
  writeExecutable,
} from './support/release-fixture.mjs'
import { writeTarGz } from './support/tar.mjs'
import { assertInOrder } from './support/source-order.mjs'

const mode = (file) => statSync(file).mode & 0o777
const text = (file) => readFileSync(file, 'utf8')
const bytes = (file) => readFileSync(file)
const envRoot = (fixture) => fixture.envRoot
const unitPath = (fixture) => fixture.unitPath
const wantsLink = (unit) => path.join(path.dirname(unit), 'default.target.wants', path.basename(unit))
const lastOperation = (fixture) => JSON.parse(text(path.join(envRoot(fixture), 'last-operation.json')))

/** Run `body(context)` with a fresh Linux fixture containing one already-bound card. */
function withInstall(body) {
  return withTempDir((tmp) => {
    const fixture = new InstallFixture(tmp)
    fixture.bindCard()
    const root = fixture.envRoot
    const context = {
      tmp,
      fixture,
      configFile: path.join(root, 'daemon.json'),
      tokenFile: path.join(root, 'daemon.token'),
      install: (extraEnv = {}, overrides = {}) => fixture.run([
        'install', '--env', overrides.environmentId ?? SELECTOR,
        '--version', overrides.version ?? '1.1.1', '--studio', 'https://studio.example.com',
      ], { extraEnv: { KK_STUDIO_BIND_CODE: 'binding-code-for-tests', ...extraEnv } }),
      update: (extraEnv = {}, overrides = {}) => fixture.run([
        'update', '--env', overrides.environmentId ?? SELECTOR,
        '--version', overrides.version ?? '1.2.0',
      ], { extraEnv }),
      status: (environmentId = SELECTOR) => fixture.run(['status', '--env', environmentId]),
      uninstall: (environmentId = SELECTOR, deleteCardData = false) => fixture.run([
        'uninstall', '--env', environmentId, ...(deleteCardData ? ['--delete-card-data'] : []),
      ]),
    }
    return body(context)
  })
}

/** Publish the bytes of `fixture.asset` under another release version (same program content). */
function addRelease(fixture, version) {
  const asset = `kk-cli-v${version}-${fixture.releaseOs}-${fixture.releaseArch}.tar.gz`
  const archive = path.join(fixture.httpDir, asset)
  fixture.buildArchive(archive, null, version)
  writeFileSync(`${archive}.sha256`, `${sha256Of(archive)}  ${asset}\n`)
  return asset
}

describe('install.sh on Linux', () => {
  it('binds a fresh card before acquiring the install lock, then checks the card', { skip: process.platform === 'win32' }, () =>
    withTempDir((tmp) => {
      const fixture = new InstallFixture(tmp)
      const result = fixture.run([
        'install', '--env', SELECTOR, '--version', '1.1.1', '--studio', 'http://[::1]:8080',
      ], { extraEnv: { KK_STUDIO_BIND_CODE: 'fresh-binding-code-for-tests' } })
      assert.equal(result.status, 0)
      const events = text(path.join(fixture.state, 'events'))
      assertInOrder(events, 'bind daemon bind --studio http://[::1]:8080 --env', 'lock hold', 'check daemon check')
      assert.equal(events.match(/check daemon check/g)?.length, 1)
      assert.ok(existsSync(path.join(fixture.envRoot, 'daemon.json')))
      assert.ok(existsSync(path.join(fixture.envRoot, 'daemon.token')))
      assert.ok(!existsSync(path.join(fixture.home, '.local')))
    }))

  it('stops and releases an existing card before rebinding and checking it', { skip: process.platform === 'win32' }, () =>
    withInstall(({ fixture, install, configFile, tokenFile }) => {
      assert.equal(install().status, 0)
      fixture.bindCard()
      const previousConfig = bytes(configFile)
      const previousToken = bytes(tokenFile)
      writeFileSync(path.join(fixture.state, 'events'), '')
      const result = install()
      assert.equal(result.status, 0)
      const events = text(path.join(fixture.state, 'events'))
      assertInOrder(
        events,
        'lock hold',
        'stop',
        'runtime lock released',
        'bind daemon bind --studio https://studio.example.com --env',
        'check daemon check',
      )
      assert.equal(events.match(/check daemon check/g)?.length, 1)
      assert.ok(!bytes(configFile).equals(previousConfig))
      assert.ok(!bytes(tokenFile).equals(previousToken))
    }))

  it('keeps update checks before locking and again after stopping without rebinding', () =>
    withInstall(({ fixture, install, update }) => {
      assert.equal(install().status, 0)
      addRelease(fixture, '1.2.0')
      writeFileSync(path.join(fixture.state, 'events'), '')
      assert.equal(update().status, 0)
      const events = text(path.join(fixture.state, 'events'))
      assertInOrder(events, 'check daemon check', 'lock hold', 'stop', 'runtime lock released', 'check daemon check')
      assert.equal(events.includes('bind daemon bind'), false)
    }))

  it('prints the fixed card layout', { skip: process.platform === 'win32' }, () =>
    withTempDir((tmp) => {
      const fixture = new InstallFixture(tmp)
      const result = fixture.run(['help'])
      assert.equal(result.status, 0, result.stderr)
      assert.match(result.stdout, /^  ~\/\.kk-studio\/environments\/install\.lock$/m)
      assert.match(result.stdout, /^  managed-launcher\.sh,last-operation\.json\}$/m)
    }))

  it('updates to a real daemon build and runs its --version command', { skip: process.platform === 'win32' }, () =>
    withInstall(({ fixture, install, update }) => {
      assert.equal(install().status, 0)
      // Supply a valid card for the real CLI without making a network request.
      fixture.bindCard()
      const daemonDir = path.join(process.cwd(), 'environment')
      const binary = path.join(fixture.root, 'actual-kk-cli')
      const go = process.env.GO_BIN ?? '/usr/local/opt/go/bin/go'
      const build = spawnSync(go, [
        'build', '-trimpath', '-ldflags',
        '-X github.com/fengwk/kk-studio/environment/internal/config.DaemonVersion=1.2.0',
        '-o', binary, './cmd/kk-cli',
      ], { cwd: daemonDir, encoding: 'utf8', env: { ...process.env, CGO_ENABLED: '0' } })
      assert.equal(build.status, 0, build.stderr)
      const asset = `kk-cli-v1.2.0-${fixture.releaseOs}-${fixture.releaseArch}.tar.gz`
      const archive = path.join(fixture.httpDir, asset)
      fixture.buildArchive(archive, null, '1.2.0', binary)
      writeFileSync(`${archive}.sha256`, `${sha256Of(archive)}  ${asset}\n`)

      const result = update()
      assert.equal(result.status, 0, result.stderr)
      const installedDaemon = path.join(envRoot(fixture), 'lib/kk-cli')
      const version = spawnSync(installedDaemon, ['--version'], { encoding: 'utf8' })
      assert.equal(version.status, 0, version.stderr)
      assert.equal(version.stdout.trim(), 'kk-cli 1.2.0')
    }))

  it('installs one card into its selector layout and cleans its staging area', () =>
    withInstall(({ fixture, install }) => {
      const result = install()
      assert.equal(result.status, 0, result.stderr)
      assert.match(result.stdout, /安装完成，环境已连接到 Studio。/)
      const root = envRoot(fixture)
      assert.ok(existsSync(path.join(root, 'lib/kk-cli')))
      accessSync(path.join(root, 'lib/kk-cli'), constants.X_OK)
      for (const name of ['daemon.json', 'daemon.token']) {
        assert.equal(mode(path.join(root, name)), 0o600, name)
      }
      // 安装只写入本卡片目录，完成后不留暂存区。
      assert.deepEqual(readdirSync(fixture.installRoot), ['environments'])
      assert.ok(!existsSync(path.join(root, '.work')))
      const unit = text(unitPath(fixture))
      assert.equal(unit.split('\n')[0], '# Managed by scripts/daemon/install.sh')
      assert.ok(unit.includes(`${root}/managed-launcher.sh`))
      assert.ok(existsSync(path.join(root, 'managed-launcher.sh')))
      const restart = () => spawnSync('/bin/bash', [path.join(root, 'managed-launcher.sh'), root, SELECTOR], {
        cwd: fixture.root, encoding: 'utf8', env: { ...process.env, HOME: fixture.home, FAKE_SERVICE_STATE: fixture.state },
      })
      const restarted = restart()
      assert.equal(restarted.status, 0, restarted.stderr)
      const work = path.join(root, '.work')
      assert.ok(!existsSync(work))
      mkdirSync(work, { mode: 0o755 })
      assert.equal(restart().status, 77)
      rmdirSync(work)
      symlinkSync(`${work}-missing`, work)
      assert.equal(restart().status, 77)
      assert.ok(unit.includes(SELECTOR))
      assert.ok(existsSync(path.join(fixture.state, 'active')))
      const record = lastOperation(fixture)
      assert.equal(record.type, 'install')
      assert.equal(record.targetVersion, '1.1.1')
      assert.equal(record.phase, 'done')
      assert.equal(record.result, 'succeeded')
      assert.equal(record.errorCode, null)
      assert.ok(text(path.join(root, 'last-operation.json')).length <= 4096)
      assert.doesNotMatch(result.stdout + result.stderr + unit, /daemon-token-for-tests/)
    }))

  it('isolates same-number cards across deployments during update and uninstall', () =>
    withInstall(({ fixture, install, update, uninstall }) => {
      fixture.environmentId = SELECTOR
      assert.equal(install().status, 0)
      fixture.bindCard(SECOND_SELECTOR)
      const second = fixture.run([
        'install', '--env', SECOND_SELECTOR, '--version', '1.1.1', '--studio', 'https://studio.example.com',
      ], { extraEnv: { KK_STUDIO_BIND_CODE: 'second-binding-code-for-tests' } })
      assert.equal(second.status, 0, second.stderr)
      const firstRoot = path.join(fixture.installRoot, 'environments', SELECTOR)
      const secondRoot = path.join(fixture.installRoot, 'environments', SECOND_SELECTOR)
      assert.ok(existsSync(path.join(firstRoot, 'lib/kk-cli')))
      assert.ok(existsSync(path.join(secondRoot, 'lib/kk-cli')))
      assert.notEqual(firstRoot, secondRoot)
      const firstUnit = path.join(fixture.home, `.config/systemd/user/kk-cli-${SELECTOR}.service`)
      const secondUnit = path.join(fixture.home, `.config/systemd/user/kk-cli-${SECOND_SELECTOR}.service`)
      assert.ok(existsSync(firstUnit) && existsSync(secondUnit))
      assert.equal(readlinkSync(wantsLink(firstUnit)), firstUnit)
      assert.equal(readlinkSync(wantsLink(secondUnit)), secondUnit)
      assert.ok(text(firstUnit).includes(firstRoot))
      assert.ok(text(secondUnit).includes(secondRoot))

      addRelease(fixture, '1.2.0')
      const previous = text(path.join(secondRoot, 'last-operation.json'))
      assert.equal(update().status, 0)
      assert.equal(JSON.parse(text(path.join(firstRoot, 'last-operation.json'))).targetVersion, '1.2.0')
      assert.equal(text(path.join(secondRoot, 'last-operation.json')), previous)

      // 卸载一张卡片只移除该卡片的服务与程序，另一张卡片的服务定义、程序和配置不受影响。
      writeFileSync(path.join(fixture.state, 'commands'), '')
      assert.equal(uninstall(SELECTOR).status, 0)
      assert.ok(!existsSync(firstUnit))
      // existsSync would miss a dangling enable link after the unit is removed.
      assert.throws(() => lstatSync(wantsLink(firstUnit)), { code: 'ENOENT' })
      assert.equal(readlinkSync(wantsLink(secondUnit)), secondUnit)
      assert.ok(!existsSync(path.join(firstRoot, 'lib')))
      assert.ok(existsSync(path.join(firstRoot, 'daemon.json')))
      assert.ok(existsSync(secondUnit))
      assert.ok(existsSync(path.join(secondRoot, 'lib/kk-cli')))
      const uninstallCommands = text(path.join(fixture.state, 'commands'))
      assert.ok(uninstallCommands.includes(
        `--user stop ${path.basename(firstUnit)}\n--user disable ${path.basename(firstUnit)}\n`,
      ))
      assert.doesNotMatch(uninstallCommands, new RegExp(SECOND_SELECTOR))
    }))

  it('records the operation id supplied by an online update and ignores invalid values', () =>
    withInstall(({ fixture, install }) => {
      const supplied = '9f1c1c5e-2f4b-4b6a-8f2e-3c4d5e6f7a8b'
      assert.equal(install({ KK_STUDIO_UPDATE_OPERATION_ID: supplied }).status, 0)
      assert.equal(lastOperation(fixture).operationId, supplied)
      writeFileSync(path.join(fixture.state, 'commands'), '')
      assert.equal(install({ KK_STUDIO_UPDATE_OPERATION_ID: 'not-a-uuid' }).status, 0)
      assert.notEqual(lastOperation(fixture).operationId, 'not-a-uuid')
    }))

  it('fails with a non-zero status when the bounded result record cannot be written', () =>
    withInstall(({ tmp, fixture, install }) => {
      const realMv = spawnSync('which', ['mv'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(realMv)
      writeExecutable(path.join(fixture.bindir, 'mv'), '#!/bin/sh\n' +
        'case "$*" in *last-operation.json*) echo "injected mv failure" >&2; exit 1;; esac\n' +
        `exec "${realMv}" "$@"\n`)
      const result = install()
      assert.notEqual(result.status, 0)
      // 发布可能已完成，但没有可信结果记录时绝不能输出成功文案。
      assert.doesNotMatch(result.stdout, /安装完成|READY/)
      assert.match(result.stderr, /无法写入本机诊断记录/)
      assert.ok(!existsSync(path.join(envRoot(fixture), 'last-operation.json')))
    }))

  it('does not report success when managed staging cannot be cleaned', () =>
    withInstall(({ fixture, install }) => {
      const realRm = spawnSync('which', ['rm'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(realRm)
      const counter = path.join(fixture.state, 'rm-count')
      writeExecutable(path.join(fixture.bindir, 'rm'), '#!/bin/sh\n' +
        'case "$1" in -rf) case "$2" in */.work)\n' +
        `  n=0; [ -f "'"$counter"'" ] && n=$(cat "'"$counter"'")\n` +
        `  n=$((n + 1)); printf '%s' "$n" > "'"$counter"'"\n` +
        '  [ "$n" -ge 2 ] && exit 1\n' +
        'esac;; esac\n' +
        `exec "${realRm}" "$@"\n`)
      const result = install()
      assert.notEqual(result.status, 0)
      assert.doesNotMatch(result.stdout, /安装完成|READY/)
      assert.match(result.stderr, /受管暂存未能完全清理/)
      assert.equal(lastOperation(fixture).result, 'failed')
      assert.equal(lastOperation(fixture).errorCode, 'cleanup')
      assert.ok(existsSync(path.join(envRoot(fixture), '.work')))
    }))

  it('update replaces only the program and service and preserves the bound card', () =>
    withInstall(({ fixture, install, update }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const config = bytes(path.join(root, 'daemon.json'))
      const token = bytes(path.join(root, 'daemon.token'))
      const unit = text(unitPath(fixture))
      // A marker inside the program directory proves the directory was replaced, not merged.
      writeFileSync(path.join(root, 'lib/old-marker'), 'old')
      addRelease(fixture, '1.2.0')
      const result = update()
      assert.equal(result.status, 0, result.stderr)
      assert.ok(result.stdout.includes('卡片数据未改动'))
      assert.ok(!existsSync(path.join(root, 'lib/old-marker')))
      assert.ok(bytes(path.join(root, 'daemon.json')).equals(config))
      assert.ok(bytes(path.join(root, 'daemon.token')).equals(token))
      assert.equal(text(unitPath(fixture)), unit)
      assert.deepEqual(readdirSync(root).filter((name) => name.startsWith('.daemon')), [])
      assert.deepEqual(readdirSync(path.join(root, '.work')), ['managed-live'])
      assert.equal(lastOperation(fixture).type, 'update')
      assert.equal(lastOperation(fixture).targetVersion, '1.2.0')
    }))

  it('finishes cleanup and failure recording when pre-publication cleanup rm fails in the EXIT trap', () =>
    withInstall(({ fixture, install, update }) => {
      assert.equal(install().status, 0)
      addRelease(fixture, '1.2.0')
      const previous = path.join(fixture.envRoot, '.work/previous-lib')
      const realRm = spawnSync('which', ['rm'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(realRm)
      writeExecutable(path.join(fixture.bindir, 'rm'), '#!/bin/sh\n' +
        `if [ "$1" = -rf ] && [ "$2" = "${previous}" ]; then echo injected cleanup rm failure >&2; exit 1; fi\n` +
        `exec "${realRm}" "$@"\n`)
      const result = update({ FAKE_DAEMON_LOCKED: '1' })
      assert.equal(result.status, 1)
      assert.match(result.stderr, /更新失败 .*服务停止后仍持有运行锁/)
      const record = lastOperation(fixture)
      assert.equal(record.type, 'update')
      assert.equal(record.result, 'failed')
      assert.equal(record.phase, 'wait-lock')
      assert.ok(!existsSync(path.join(fixture.envRoot, '.work')))
      assert.deepEqual(readdirSync(path.join(fixture.root, 'tmp')), [])
    }))

  // Inject faults at actual rename boundaries, using only the fixture's HOME and package files.
  for (const [fault, expectedStatus, expectedPhase] of [
    ['publish', 1, 'rollback-online'],
    ['restore', 1, 'rollback'],
    ['interrupted', null, null],
  ]) {
    it(`preserves a recoverable installation after a ${fault} rename fault`, () =>
      withInstall(({ fixture, install, update, uninstall }) => {
        assert.equal(install().status, 0)
        addRelease(fixture, '1.2.0')
        const root = envRoot(fixture)
        const lib = path.join(root, 'lib')
        const work = path.join(root, '.work')
        const previous = path.join(work, 'previous-lib')
        const executable = 'kk-cli'
        const original = bytes(path.join(lib, executable))
        const lastOperationBeforeUpdate = lastOperation(fixture)
        // The generated unit is otherwise identical across versions; detect premature rewriting.
        writeFileSync(unitPath(fixture), '\n# original definition\n', { flag: 'a' })
        const unchanged = [path.join(root, 'daemon.json'), path.join(root, 'daemon.token')]
        const snapshots = unchanged.map(bytes)
        const realMv = spawnSync('which', ['mv'], { encoding: 'utf8' }).stdout.trim()
        assert.ok(realMv)
        writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh
case "$1:$2:$RENAME_FAULT" in
  */.work/lib:*/lib:publish|*/.work/lib:*/lib:restore|*/.work/previous-lib:*/lib:restore) exit 1 ;;
  */lib:*/.work/displaced-lib:interrupted) "${realMv}" "$@" && kill -KILL "$PPID"; exit $? ;;
  */.work/lib:*/lib:published) "${realMv}" "$@" && kill -TERM "$PPID"; exit $? ;;
esac
exec "${realMv}" "$@"
`)
        const result = update({ RENAME_FAULT: fault })
        assert.equal(result.status, expectedStatus, result.stderr)
        assert.doesNotMatch(result.stdout, /更新完成|READY/)
        assert.equal(existsSync(path.join(fixture.state, 'active')), fault === 'publish')
        unchanged.forEach((file, index) => assert.deepEqual(bytes(file), snapshots[index], file))
        const pending = fault === 'restore' || fault === 'interrupted'
        if (pending) {
          assert.ok(!existsSync(lib))
          accessSync(path.join(previous, executable), constants.X_OK)
          assert.deepEqual(bytes(path.join(previous, executable)), original)
        } else {
          accessSync(path.join(lib, executable), constants.X_OK)
          assert.deepEqual(bytes(path.join(lib, executable)), original)
          assert.match(readFileSync(path.join(work, 'managed-transaction-result'), 'utf8'), /failed rollback online=true/)
        }
        if (expectedPhase && fault === 'restore') {
          // An incomplete rollback is not a terminal operation; keep the previous record intact.
          assert.deepEqual(lastOperation(fixture), lastOperationBeforeUpdate)
        } else if (expectedPhase) {
          const record = lastOperation(fixture)
          assert.equal(record.result, 'failed')
          assert.equal(record.phase, expectedPhase)
          assert.equal(record.errorCode, expectedPhase)
        }
        if (fault === 'restore') {
          assert.ok(result.stderr.includes(previous) || result.stderr.includes(path.join(work, 'managed-transaction')), result.stderr)
          assert.match(result.stderr, /自动恢复未完成|旧程序目录缺失|无法恢复旧程序目录/)
          const rejectedUninstall = uninstall()
          assert.equal(rejectedUninstall.status, 1, rejectedUninstall.stderr)
          assert.ok(rejectedUninstall.stderr.includes(previous))
          const transaction = path.join(work, 'managed-transaction')
          const pendingBytes = bytes(transaction)
          const priorRecord = lastOperation(fixture)
          const busy = update({ FAKE_DAEMON_BUSY: '1' })
          assert.equal(busy.status, 1, busy.stderr)
          assert.match(busy.stderr, /另一个安装操作正在执行/)
          assert.deepEqual(bytes(transaction), pendingBytes)
          assert.ok(!existsSync(lib))
          assert.deepEqual(bytes(path.join(previous, executable)), original)
          const stillBlocked = update({ RENAME_FAULT: 'restore' })
          assert.equal(stillBlocked.status, 1, stillBlocked.stderr)
          // Neither a busy installer nor a failed restore can complete the pending rollback.
          assert.deepEqual(lastOperation(fixture), priorRecord, stillBlocked.stderr)
          assert.deepEqual(bytes(transaction), pendingBytes)
          assert.ok(!existsSync(lib))
          assert.deepEqual(bytes(path.join(previous, executable)), original)
        }
        if (fault === 'interrupted') {
          // A busy runtime lock blocks recovery without discarding the durable transaction.
          const blocked = update({ FAKE_DAEMON_LOCKED: '1' })
          assert.equal(blocked.status, 1, blocked.stderr)
          assert.equal(lastOperation(fixture).phase, 'done')
          assert.ok(!existsSync(lib))
          assert.ok(existsSync(path.join(work, 'managed-transaction')))
        }
        const retry = update()
        assert.equal(retry.status, 0, retry.stderr)
        assert.equal(lastOperation(fixture).result, 'succeeded')
        assert.notDeepEqual(bytes(path.join(lib, executable)), original)
        assert.ok(existsSync(path.join(fixture.state, 'active')))
        assert.deepEqual(readdirSync(work), ['managed-live'])
      }))
  }

  it('names an unknown option before network access', () =>
    withInstall(({ fixture }) => {
      const log = path.join(fixture.state, 'update-curl')
      for (const args of [
        ['install', '--env', SELECTOR, '--version', '1.1.1', '--studio', 'https://studio.example.com', '--unexpected', 'x'],
        ['update', '--env', SELECTOR, '--version', '1.2.0', '--unexpected', 'x'],
      ]) {
        const result = fixture.run(args, { extraEnv: { FAKE_CURL_LOG: log, KK_STUDIO_BIND_CODE: 'validation-code' } })
        assert.notEqual(result.status, 0, JSON.stringify(args))
        assert.match(result.stderr, /unknown option/)
      }
      assert.equal(existsSync(log), false)
    }))

  it('update requires an existing managed installation', () =>
    withInstall(({ update }) => {
      const result = update()
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /未安装/)
    }))

  it('a failed bound-card check happens before stopping the service or replacing files', () =>
    withInstall(({ fixture, install, update }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      writeFileSync(path.join(root, 'lib/new-marker'), 'new')
      const metadata = bytes(path.join(root, 'daemon.json'))
      const token = bytes(path.join(root, 'daemon.token'))
      addRelease(fixture, '1.2.0')
      const result = update({ FAKE_CHECK_FAIL: '1' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /daemon check/)
      assert.ok(existsSync(path.join(root, 'lib/new-marker')))
      assert.deepEqual(bytes(path.join(root, 'daemon.json')), metadata)
      assert.deepEqual(bytes(path.join(root, 'daemon.token')), token)
      assert.ok(existsSync(path.join(fixture.state, 'active')))
      assert.equal(lastOperation(fixture).result, 'succeeded')
    }))

  it('cleans a previous .work residue only after taking the operation lock', () =>
    withInstall(({ fixture, install }) => {
      const root = envRoot(fixture)
      mkdirSync(path.join(root, '.work'), { recursive: true, mode: 0o700 })
      writeFileSync(path.join(root, '.work/residue'), 'stale')
      const result = install()
      assert.equal(result.status, 0, result.stderr)
      assert.ok(!existsSync(path.join(root, '.work')))
    }))

  it('reports a busy card and changes nothing', () =>
    withInstall(({ fixture, install }) => {
      const root = envRoot(fixture)
      mkdirSync(root, { recursive: true, mode: 0o700 })
      chmodSync(root, 0o700)
      const result = install({ FAKE_DAEMON_BUSY: '1' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /另一个安装操作正在执行/)
      assert.ok(!existsSync(path.join(root, 'lib')))
      assert.ok(!existsSync(path.join(fixture.state, 'active')))
      assert.ok(!existsSync(path.join(root, 'last-operation.json')))
    }))

  it('fails without touching the program when the runtime lock is not released', () =>
    withInstall(({ fixture, install }) => {
      const result = install({ FAKE_DAEMON_LOCKED: '1' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /\[6\/7 停止发布启动\].*运行锁/)
      assert.ok(!existsSync(path.join(fixture.state, 'daemon-argv.txt')), 'must not bind while the run lock is held')
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
      assert.ok(!existsSync(path.join(fixture.state, 'active')))
    }))

  it('reports status absent, active and inactive', () =>
    withInstall(({ fixture, install, status, uninstall }) => {
      assert.equal(status().status, 1)
      assert.equal(install().status, 0)
      assert.equal(status().status, 0)
      unlinkSync(path.join(fixture.state, 'active'))
      assert.equal(status().status, 3)
      assert.equal(uninstall().status, 0)
      assert.equal(status().status, 1)
    }))

  it('uninstall removes only the owned service and program without touching user PATH links', () =>
    withInstall(({ fixture, install, uninstall }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const link = path.join(fixture.home, '.local/bin/kk-cli')
      const target = path.join(root, 'lib/kk-cli')
      mkdirSync(path.dirname(link), { recursive: true })
      symlinkSync(target, link)
      const result = uninstall()
      assert.equal(result.status, 0, result.stderr)
      assert.equal(readlinkSync(link), target)
      assert.ok(!existsSync(path.join(root, 'lib')))
      assert.ok(!existsSync(unitPath(fixture)))
      assert.ok(existsSync(path.join(root, 'daemon.json')))
      assert.ok(existsSync(path.join(root, 'daemon.token')))
      assert.equal(lastOperation(fixture).type, 'uninstall')
      assert.equal(lastOperation(fixture).result, 'succeeded')
      // 再次卸载保持成功且不虚构错误。
      assert.equal(uninstall().status, 0)
    }))

  it('always deletes only this card skills directory without following links', () =>
    withInstall(({ fixture, install, uninstall }) => {
      const outside = path.join(fixture.home, 'outside')
      mkdirSync(outside)
      writeFileSync(path.join(outside, 'keep.txt'), 'keep')
      const root = envRoot(fixture)
      const skills = path.join(root, 'skills')

      assert.equal(install().status, 0)
      const nested = path.join(skills, '11111111-1111-4111-8111-111111111111')
      mkdirSync(nested, { recursive: true })
      writeFileSync(path.join(nested, 'generated.log'), 'run')
      symlinkSync(outside, path.join(nested, 'directory-link'))
      symlinkSync(path.join(outside, 'keep.txt'), path.join(nested, 'file-link'))
      const otherSkill = path.join(path.dirname(root), SECOND_SELECTOR, 'skills/keep.txt')
      const personalSkill = path.join(fixture.home, '.agents/skills/keep.txt')
      const cardData = path.join(root, 'ide/keep.txt')
      for (const file of [otherSkill, personalSkill, cardData]) {
        mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 })
        writeFileSync(file, 'keep')
      }
      const result = uninstall()
      assert.equal(result.status, 0, result.stderr)
      assert.throws(() => lstatSync(skills), { code: 'ENOENT' })
      assert.match(result.stdout, /技能已移除/)
      for (const file of [otherSkill, personalSkill, cardData, path.join(outside, 'keep.txt')]) {
        assert.equal(text(file), 'keep')
      }

      // skills 本身是链接时只删除链接。
      assert.equal(install().status, 0)
      symlinkSync(outside, skills)
      const linked = uninstall()
      assert.equal(linked.status, 0, linked.stderr)
      assert.throws(() => lstatSync(skills), { code: 'ENOENT' })
      assert.equal(text(path.join(outside, 'keep.txt')), 'keep')

      // 没有受管程序就无法取得操作锁，不能声称已删除。
      mkdirSync(skills)
      const unlocked = uninstall()
      assert.equal(unlocked.status, 1)
      assert.match(unlocked.stderr, /未删除技能目录/)
      assert.ok(existsSync(skills))
    }))

  it('explicitly deletes the entire card directory when requested, leaving no residual files', () =>
    withInstall(({ fixture, install, uninstall }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const envsRoot = path.dirname(root)
      mkdirSync(path.join(root, 'ide/nested'), { recursive: true, mode: 0o700 })
      chmodSync(path.join(root, 'ide'), 0o700)
      writeFileSync(path.join(root, 'ide/nested/user.txt'), 'card data')
      writeFileSync(path.join(root, 'daemon.lock'), '')
      writeFileSync(path.join(root, 'install.lock'), '')
      const result = uninstall(SELECTOR, true)
      assert.equal(result.status, 0, result.stderr)
      assert.ok(!existsSync(root), 'card directory itself must be completely removed')
      assert.ok(existsSync(envsRoot), 'outer environments directory must remain')
      assert.ok(!existsSync(unitPath(fixture)))
      assert.match(result.stdout, /卡片目录已彻底移除/)
      assert.ok(text(path.join(fixture.state, 'events')).includes(`lock hold ${envsRoot}`))
    }))

  it('does not disable an unowned Linux unit', () =>
    withInstall(({ fixture, install, uninstall }) => {
      assert.equal(install().status, 0)
      const unit = unitPath(fixture)
      const foreign = text(unit).replace('# Managed by scripts/daemon/install.sh', '# Unmanaged')
      writeFileSync(unit, foreign)
      const commands = path.join(fixture.state, 'commands')
      writeFileSync(commands, '')
      const result = uninstall()
      assert.equal(result.status, 1, result.stderr)
      assert.match(result.stderr, /拒绝操作非受管服务/)
      assert.doesNotMatch(text(commands), /--user (stop|disable) /)
      assert.equal(text(unit), foreign)
      assert.equal(readlinkSync(wantsLink(unit)), unit)
    }))

  for (const [phase, extraEnv, error] of [
    ['wait-lock', { FAKE_DAEMON_LOCKED: '1' }, /仍持有运行锁/],
    ['disable', { FAKE_MANAGER_FAIL: 'disable' }, /未能禁用用户服务/],
  ]) {
    it(`preserves the Linux installation when uninstall is blocked at ${phase}`, () =>
      withInstall(({ fixture, install, uninstall }) => {
        assert.equal(install().status, 0)
        const unit = unitPath(fixture)
        const files = [unit, ...['lib/kk-cli', 'daemon.json', 'daemon.token'].map(
          (name) => path.join(envRoot(fixture), name),
        )]
        const snapshots = files.map(bytes)
        const commands = path.join(fixture.state, 'commands')
        writeFileSync(commands, '')
        const result = fixture.run(['uninstall', '--env', SELECTOR], { extraEnv })
        assert.equal(result.status, 1, result.stderr)
        assert.match(result.stderr, error)
        assert.doesNotMatch(result.stdout, /环境已卸载/)
        files.forEach((file, index) => assert.deepEqual(bytes(file), snapshots[index], file))
        assert.equal(readlinkSync(wantsLink(unit)), unit)
        assert.ok(!existsSync(path.join(fixture.state, 'active')))
        assert.equal(text(commands).includes(`--user disable ${path.basename(unit)}\n`), phase === 'disable')
        assert.equal(lastOperation(fixture).result, 'failed')
        assert.equal(lastOperation(fixture).errorCode, phase)
        assert.equal(uninstall().status, 0)
        assert.throws(() => lstatSync(wantsLink(unit)), { code: 'ENOENT' })
      }))
  }

  it('uninstall still removes a program left behind after the service definition disappeared', () =>
    withInstall(({ fixture, install, uninstall }) => {
      // 上一次卸载可能已移除服务定义但未能删除 lib；再次卸载必须完成清理而不是报告“无事可做”。
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const unit = unitPath(fixture)
      unlinkSync(unit)
      const result = uninstall()
      assert.equal(result.status, 0, result.stderr)
      assert.ok(!existsSync(path.join(root, 'lib')))
      assert.ok(existsSync(path.join(root, 'daemon.json')))
      // 找不到受管定义时不能据此声称拥有残留的链接。
      assert.equal(readlinkSync(wantsLink(unit)), unit)
    }))

  it('uninstall refuses to delete a program whose helper copy is unavailable', () =>
    withInstall(({ fixture, install, uninstall }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      // 缺少受管可执行文件时无法取得管理副本：必须 fail closed，不能无锁删除。
      unlinkSync(path.join(root, 'lib/kk-cli'))
      const result = uninstall()
      assert.notEqual(result.status, 0)
      assert.ok(existsSync(unitPath(fixture)))
      assert.ok(!existsSync(path.join(root, 'lib/kk-cli')))
    }))

  it('rejects duplicate, missing and malformed inputs before network access', () =>
    withInstall(({ fixture, status, uninstall }) => {
      const log = path.join(fixture.state, 'invalid-curl')
      for (const args of [
        ['install', '--env', SELECTOR, '--env', SELECTOR, '--version', '1.1.1', '--studio', 'https://studio.example.com'],
        ['install', '--env', 'AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA.1', '--version', '1.1.1', '--studio', 'https://studio.example.com'],
        ['install', '--env', '../bad', '--version', '1.1.1', '--studio', 'https://studio.example.com'],
        ['install', '--env', SELECTOR, '--version', '../bad', '--studio', 'https://studio.example.com'],
        ['install', '--env', SELECTOR, '--version', '', '--studio', 'https://studio.example.com'],
        ['install', '--env', SELECTOR, '--version', '1.1.1'],
        ['update', '--env', SELECTOR],
        ['update', '--env', SELECTOR, '--version', 'x', '--version', 'y'],
        ['status', '--env', SELECTOR, '--version', '1'],
        ['uninstall', '--env', SELECTOR, '--version', '1'],
      ]) {
        const result = fixture.run(args, { extraEnv: { FAKE_CURL_LOG: log, KK_STUDIO_BIND_CODE: 'validation-code' } })
        assert.notEqual(result.status, 0, JSON.stringify(args))
      }
      assert.equal(existsSync(log), false)
      assert.equal(status().status, 1)
      assert.equal(uninstall().status, 0)
    }))

  it('rejects bare identifiers, noncanonical numbers and int64 overflow', () =>
    withInstall(({ install, status }) => {
      const [deployment, number] = SELECTOR.split('.')
      for (const invalid of [deployment, number, ...['0', '01', '+1', '1.1', '9223372036854775808'].map(n => `${deployment}.${n}`)]) {
        const result = install({}, { environmentId: invalid })
        assert.notEqual(result.status, 0)
        assert.match(result.stderr, /--env requires/)
      }
      const maximum = `${deployment}.9223372036854775807`
      assert.equal(install({}, { environmentId: maximum }).status, 0)
      assert.equal(status(maximum).status, 0)
    }))

  it('rejects a checksum mismatch and unsafe archive paths without publishing', () =>
    withInstall(({ tmp, fixture, install }) => {
      const archive = path.join(fixture.httpDir, fixture.asset)
      writeFileSync(path.join(fixture.httpDir, `${fixture.asset}.sha256`), `${'0'.repeat(64)}  ${fixture.asset}\n`)
      assert.notEqual(install().status, 0)
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))

      // 即使 SHA 已通过，也必须在解包前拒绝逃逸路径。
      fixture.buildArchive(archive)
      writeFileSync(path.join(fixture.httpDir, `${fixture.asset}.sha256`), `${sha256Of(archive)}  ${fixture.asset}\n`)
      const extracted = path.join(tmp, 'extract-called')
      const realTar = spawnSync('which', ['tar'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(realTar)
      writeExecutable(path.join(fixture.bindir, 'tar'), `#!/bin/sh\nif [ "$1" = "-xzf" ]; then : > "${extracted}"; fi\nexec "${realTar}" "$@"\n`)
      const outside = path.join(tmp, 'absolute-escape')
      writeTarGz(archive, [{ name: '../escape', type: 'file', content: 'evil' }, { name: outside, type: 'file', content: 'evil' }])
      writeFileSync(path.join(fixture.httpDir, `${fixture.asset}.sha256`), `${sha256Of(archive)}  ${fixture.asset}\n`)
      const result = install()
      assert.notEqual(result.status, 0)
      assert.ok(result.stderr.includes('不安全路径'), result.stderr)
      assert.ok(!existsSync(extracted))
      assert.ok(!existsSync(outside))
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
    }))

  it('rejects non-release SHA256 formats even when the digest matches', { skip: process.platform === 'win32' }, () => {
    const formats = [
      (digest, asset) => `${digest.toUpperCase()}  ${asset}\n`,
      (digest, asset) => `${digest} ${asset}\n`,
      (digest, asset) => `${digest}   ${asset}\n`,
      (digest, asset) => `${digest}\t${asset}\n`,
      (digest, asset) => `${digest} *${asset}\n`,
      (digest, asset) => `${digest}  ${asset}`,
      (digest, asset) => `${digest}  ${asset}\n\n`,
      (digest, asset) => `${digest}  ${asset}\r\n`,
      (digest, asset) => `${digest}  other.tar.gz\n`,
    ]
    for (const [index, format] of formats.entries()) {
      withTempDir((tmp) => {
        const fixture = new InstallFixture(tmp)
        fixture.bindCard()
        const digest = sha256Of(path.join(fixture.httpDir, fixture.asset))
        writeFileSync(path.join(fixture.httpDir, `${fixture.asset}.sha256`), format(digest, fixture.asset))
        const result = fixture.run([
          'install', '--env', SELECTOR, '--version', '1.1.1', '--studio', 'https://studio.example.com',
        ], { extraEnv: { KK_STUDIO_BIND_CODE: 'format-test-code' } })
        assert.notEqual(result.status, 0, `format variant ${index} was accepted`)
        assert.match(result.stderr, /SHA256 文件格式无效/, `format variant ${index}`)
      })
    }
  })

  it('documents and enforces the 0 to 3600 verification window range', { skip: process.platform === 'win32' }, () => {
    withTempDir((tmp) => {
      const fixture = new InstallFixture(tmp)
      fixture.bindCard()
      const help = fixture.run(['help'])
      assert.equal(help.status, 0, help.stderr)
      assert.match(help.stdout, /DAEMON_VERIFY_TIMEOUT_SECONDS=30 and DAEMON_VERIFY_STABLE_SECONDS=3[^\n]*0 to 3600/)
      const curlLog = path.join(fixture.state, 'range-curl-log')
      for (const name of ['DAEMON_VERIFY_TIMEOUT_SECONDS', 'DAEMON_VERIFY_STABLE_SECONDS']) {
        const result = fixture.run(['update', '--env', SELECTOR, '--version', '1.2.0'], {
          extraEnv: { [name]: '3601', FAKE_CURL_LOG: curlLog },
        })
        assert.equal(result.status, 1)
      }
      assert.equal(existsSync(curlLog), false)
    })
  })

  it('rejects a version mismatch before publishing', () =>
    withInstall(({ fixture, install }) => {
      assert.notEqual(install({ FAKE_DAEMON_VERSION: '9.9.9' }).status, 0)
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
      assert.ok(!existsSync(unitPath(fixture)))
    }))

  it('uses the system bash and prints help', () =>
    withInstall(({ fixture, install }) => {
      writeExecutable(path.join(fixture.bindir, 'bash'), '#!/bin/sh\nexit 99\n')
      assert.equal(install().status, 0)
      assert.equal(fixture.run(['help']).status, 0)
      assert.notEqual(fixture.run(['unknown-command']).status, 0)
    }))
})
