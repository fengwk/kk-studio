/**
 * Contract tests for `scripts/daemon/install.sh` on Linux (systemd): per-card UUID layout, install
 * and update semantics, service ownership, status, uninstall and cleanup.
 *
 * The fixture shims curl/uname/service managers and runs a real host Node for the installer's
 * JSON envelope/manifest checks; the installer still performs its real ownership/permission
 * checks, real SHA256 verification, real daemon `--check-config` preflight, real kernel-lock
 * helper ordering (a faithful directory-marker stand-in) and real atomic program publication from
 * its own `.work` staging directory. No real service is registered.
 */

import assert from 'node:assert/strict'
import { accessSync, chmodSync, constants, copyFileSync, existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, readlinkSync, statSync, unlinkSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { describe, it } from 'node:test'
import { spawnSync } from 'node:child_process'

import {
  ENVIRONMENT_ID,
  ENVIRONMENT_VERSION,
  InstallFixture,
  SECOND_ENVIRONMENT_ID,
  daemonJson,
  sha256Of,
  withTempDir,
  writeExecutable,
} from './support/release-fixture.mjs'
import { writeTarGz } from './support/tar.mjs'

const mode = (file) => statSync(file).mode & 0o777
const text = (file) => readFileSync(file, 'utf8')
const bytes = (file) => readFileSync(file)
const envRoot = (fixture) => fixture.envRoot
const unitPath = (fixture) => fixture.unitPath
const wantsLink = (unit) => path.join(path.dirname(unit), 'default.target.wants', path.basename(unit))
const lastOperation = (fixture) => JSON.parse(text(path.join(envRoot(fixture), 'last-operation.json')))

/** Run `body(context)` with a fresh Linux install fixture, its private inputs and CLI shortcuts. */
function withInstall(body) {
  return withTempDir((tmp) => {
    const fixture = new InstallFixture(tmp)
    fixture.environmentId = ENVIRONMENT_ID
    const [configFile, tokenFile] = fixture.makeInputs()
    const context = {
      tmp,
      fixture,
      configFile,
      tokenFile,
      install: (extraEnv = {}, overrides = {}) =>
        fixture.run([
          'install',
          '--environment-id', overrides.environmentId ?? ENVIRONMENT_ID,
          '--version', overrides.version ?? '1.1.1',
          '--config-file', overrides.configFile ?? context.configFile,
          '--token-file', overrides.tokenFile ?? context.tokenFile,
        ], { extraEnv }),
      update: (extraEnv = {}, overrides = {}) =>
        fixture.run([
          'update',
          '--environment-id', overrides.environmentId ?? ENVIRONMENT_ID,
          '--version', overrides.version ?? '1.2.0',
        ], { extraEnv }),
      status: (environmentId = ENVIRONMENT_ID) => fixture.run(['status', '--environment-id', environmentId]),
      uninstall: (environmentId = ENVIRONMENT_ID) => fixture.run(['uninstall', '--environment-id', environmentId]),
    }
    return body(context)
  })
}

/** Publish the bytes of `fixture.asset` under another release version (same program content). */
function addRelease(fixture, version) {
  const asset = `kk-studio-daemon-v${version}-${fixture.releaseOs}-${fixture.releaseArch}.tar.gz`
  const archive = path.join(fixture.httpDir, asset)
  fixture.buildArchive(archive, null, version)
  writeFileSync(`${archive}.sha256`, `${sha256Of(archive)}  ${asset}\n`)
  return asset
}

describe('install.sh on Linux', () => {
  it('installs a real daemon build and runs its --version command', { skip: process.platform === 'win32' }, () =>
    withInstall(({ fixture, install }) => {
      const daemonDir = path.join(process.cwd(), 'daemon')
      const binary = path.join(fixture.root, 'actual-kk-studio-daemon')
      const go = process.env.GO_BIN ?? '/usr/local/opt/go/bin/go'
      const build = spawnSync(go, [
        'build', '-trimpath', '-ldflags',
        '-X github.com/fengwk/kk-studio/daemon/internal/config.DaemonVersion=1.1.1',
        '-o', binary, './cmd/kk-studio-daemon',
      ], { cwd: daemonDir, encoding: 'utf8', env: { ...process.env, CGO_ENABLED: '0' } })
      assert.equal(build.status, 0, build.stderr)
      const archive = path.join(fixture.httpDir, fixture.asset)
      fixture.buildArchive(archive, null, '1.1.1', binary)
      writeFileSync(`${archive}.sha256`, `${sha256Of(archive)}  ${fixture.asset}\n`)

      const result = install()
      assert.equal(result.status, 0, result.stderr)
      const installedDaemon = path.join(envRoot(fixture), 'lib/kk-studio-daemon')
      const version = spawnSync(installedDaemon, ['--version'], { encoding: 'utf8' })
      assert.equal(version.status, 0, version.stderr)
      assert.equal(version.stdout.trim(), 'kk-studio-daemon 1.1.1')
    }))

  it('installs one card into its UUID layout without backups and cleans its staging area', () =>
    withInstall(({ fixture, install }) => {
      const result = install()
      assert.equal(result.status, 0, result.stderr)
      assert.ok(result.stdout.includes('READY'))
      const root = envRoot(fixture)
      assert.ok(existsSync(path.join(root, 'lib/kk-studio-daemon')))
      accessSync(path.join(root, 'lib/kk-studio-daemon'), constants.X_OK)
      for (const name of ['daemon.json', 'daemon.token']) {
        assert.equal(mode(path.join(root, name)), 0o600, name)
      }
      // 同卡片只有一套受管服务；根目录不再有全局 daemon.json/token、backups 或 .work 残留。
      assert.ok(!existsSync(path.join(fixture.installRoot, 'daemon.json')))
      assert.ok(!existsSync(path.join(fixture.installRoot, 'daemon.token')))
      assert.ok(!existsSync(path.join(fixture.installRoot, 'backups')))
      assert.ok(!existsSync(path.join(root, '.work')))
      const unit = text(unitPath(fixture))
      assert.equal(unit.split('\n')[0], '# Managed by scripts/daemon/install.sh')
      assert.ok(unit.includes(`${root}/lib/kk-studio-daemon`))
      assert.ok(unit.includes(`${root}/daemon.json`))
      assert.ok(unit.includes(ENVIRONMENT_ID))
      assert.ok(existsSync(path.join(fixture.state, 'active')))
      const record = lastOperation(fixture)
      assert.equal(record.type, 'install')
      assert.equal(record.targetVersion, '1.1.1')
      assert.equal(record.phase, 'done')
      assert.equal(record.result, 'succeeded')
      assert.equal(record.errorCode, null)
      assert.ok(text(path.join(root, 'last-operation.json')).length <= 4096)
      assert.doesNotMatch(result.stdout + result.stderr + unit, /token-value/)
    }))

  it('keeps two cards of the same user independent', () =>
    withInstall(({ fixture, install, uninstall }) => {
      fixture.environmentId = ENVIRONMENT_ID
      assert.equal(install().status, 0)
      const [secondConfig, secondToken] = fixture.makeInputs({ environmentId: SECOND_ENVIRONMENT_ID })
      fixture.environmentId = SECOND_ENVIRONMENT_ID
      const second = fixture.run([
        'install', '--environment-id', SECOND_ENVIRONMENT_ID, '--version', '1.1.1',
        '--config-file', secondConfig, '--token-file', secondToken,
      ])
      assert.equal(second.status, 0, second.stderr)
      const firstRoot = path.join(fixture.installRoot, 'environments', ENVIRONMENT_ID)
      const secondRoot = path.join(fixture.installRoot, 'environments', SECOND_ENVIRONMENT_ID)
      assert.ok(existsSync(path.join(firstRoot, 'lib/kk-studio-daemon')))
      assert.ok(existsSync(path.join(secondRoot, 'lib/kk-studio-daemon')))
      assert.notEqual(firstRoot, secondRoot)
      const firstUnit = path.join(fixture.home, `.config/systemd/user/kk-studio-daemon-${ENVIRONMENT_ID}.service`)
      const secondUnit = path.join(fixture.home, `.config/systemd/user/kk-studio-daemon-${SECOND_ENVIRONMENT_ID}.service`)
      assert.ok(existsSync(firstUnit) && existsSync(secondUnit))
      assert.equal(readlinkSync(wantsLink(firstUnit)), firstUnit)
      assert.equal(readlinkSync(wantsLink(secondUnit)), secondUnit)
      assert.ok(text(firstUnit).includes(firstRoot))
      assert.ok(text(secondUnit).includes(secondRoot))

      // 卸载一张卡片只移除该卡片的服务与程序，另一张卡片的服务定义、程序和配置不受影响。
      writeFileSync(path.join(fixture.state, 'commands'), '')
      assert.equal(uninstall(ENVIRONMENT_ID).status, 0)
      assert.ok(!existsSync(firstUnit))
      // existsSync would miss a dangling enable link after the unit is removed.
      assert.throws(() => lstatSync(wantsLink(firstUnit)), { code: 'ENOENT' })
      assert.equal(readlinkSync(wantsLink(secondUnit)), secondUnit)
      assert.ok(!existsSync(path.join(firstRoot, 'lib')))
      assert.ok(existsSync(path.join(firstRoot, 'daemon.json')))
      assert.ok(existsSync(secondUnit))
      assert.ok(existsSync(path.join(secondRoot, 'lib/kk-studio-daemon')))
      const uninstallCommands = text(path.join(fixture.state, 'commands'))
      assert.ok(uninstallCommands.includes(
        `--user stop ${path.basename(firstUnit)}\n--user disable ${path.basename(firstUnit)}\n`,
      ))
      assert.doesNotMatch(uninstallCommands, new RegExp(SECOND_ENVIRONMENT_ID))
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

  it('reinstalls with a new credential only after validating the exact named pair that is published', () =>
    withInstall(({ fixture, install }) => {
      // 真实预检从配置同目录读取 daemon.token；重装时必须验证新凭据而不是旧文件。
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const [configFile, tokenFile] = fixture.makeInputs({ token: 'new-token-value' })
      const result = install({}, { configFile, tokenFile })
      assert.equal(result.status, 0, result.stderr)
      assert.equal(text(path.join(root, 'daemon.token')), 'new-token-value')
      assert.equal(text(path.join(root, 'daemon.json')), text(configFile))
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

  it('update replaces only the program and service and never writes config or token', () =>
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
      assert.ok(result.stdout.includes('配置与凭据未改动'))
      assert.ok(!existsSync(path.join(root, 'lib/old-marker')))
      assert.ok(bytes(path.join(root, 'daemon.json')).equals(config))
      assert.ok(bytes(path.join(root, 'daemon.token')).equals(token))
      assert.equal(text(unitPath(fixture)), unit)
      assert.deepEqual(readdirSync(root).filter((name) => name.startsWith('.daemon')), [])
      assert.ok(!existsSync(path.join(root, '.work')))
      assert.equal(lastOperation(fixture).type, 'update')
      assert.equal(lastOperation(fixture).targetVersion, '1.2.0')
    }))

  // Inject faults at actual rename boundaries, using only the fixture's HOME and package files.
  for (const [fault, expectedStatus, expectedPhase] of [
    ['publish', 1, 'publish'],
    ['restore', 1, 'restore'],
    ['interrupted', null, null],
    ['published', 143, 'publish'],
  ]) {
    it(`preserves a recoverable installation after a ${fault} rename fault`, () =>
      withInstall(({ fixture, install, update, uninstall }) => {
        assert.equal(install().status, 0)
        addRelease(fixture, '1.2.0')
        const root = envRoot(fixture)
        const lib = path.join(root, 'lib')
        const work = path.join(root, '.work')
        const previous = path.join(work, 'previous-lib')
        const executable = 'kk-studio-daemon'
        const original = bytes(path.join(lib, executable))
        // The generated unit is otherwise identical across versions; detect premature rewriting.
        writeFileSync(unitPath(fixture), '\n# original definition\n', { flag: 'a' })
        const unchanged = [path.join(root, 'daemon.json'), path.join(root, 'daemon.token'), unitPath(fixture)]
        const snapshots = unchanged.map(bytes)
        const realMv = spawnSync('which', ['mv'], { encoding: 'utf8' }).stdout.trim()
        assert.ok(realMv)
        writeExecutable(path.join(fixture.bindir, 'mv'), `#!/bin/sh
case "$1:$2:$RENAME_FAULT" in
  */.work/lib:*/lib:publish|*/.work/lib:*/lib:restore|*/.work/previous-lib:*/lib:restore) exit 1 ;;
  */lib:*/.work/previous-lib:interrupted) "${realMv}" "$@" && kill -KILL "$PPID"; exit $? ;;
  */.work/lib:*/lib:published) "${realMv}" "$@" && kill -TERM "$PPID"; exit $? ;;
esac
exec "${realMv}" "$@"
`)
        const result = update({ RENAME_FAULT: fault })
        assert.equal(result.status, expectedStatus, result.stderr)
        assert.doesNotMatch(result.stdout, /更新完成|READY/)
        assert.ok(!existsSync(path.join(fixture.state, 'active')))
        unchanged.forEach((file, index) => assert.deepEqual(bytes(file), snapshots[index], file))
        const pending = fault === 'restore' || fault === 'interrupted'
        if (pending) {
          assert.ok(!existsSync(lib))
          accessSync(path.join(previous, executable), constants.X_OK)
          assert.deepEqual(bytes(path.join(previous, executable)), original)
        } else {
          assert.ok(!existsSync(work))
          accessSync(path.join(lib, executable), constants.X_OK)
          if (fault === 'publish') {
            assert.deepEqual(bytes(path.join(lib, executable)), original)
            assert.match(result.stderr, /无法发布新程序目录.*\n受管程序尚未替换/)
          } else {
            assert.notDeepEqual(bytes(path.join(lib, executable)), original)
            assert.match(result.stderr, /操作被中断.*\n新程序已发布/)
          }
        }
        if (expectedPhase) {
          const record = lastOperation(fixture)
          assert.equal(record.result, 'failed')
          assert.equal(record.phase, expectedPhase)
          assert.equal(record.errorCode, expectedPhase)
        }
        if (fault === 'restore') {
          assert.ok(result.stderr.includes(previous), result.stderr)
          assert.match(result.stderr, /update --environment-id .*不要删除 \.work/)
          assert.doesNotMatch(result.stderr, /受管程序尚未替换|新程序已发布/)
          const rejectedUninstall = uninstall()
          assert.equal(rejectedUninstall.status, 1, rejectedUninstall.stderr)
          assert.ok(rejectedUninstall.stderr.includes(previous))
          const busy = update({ FAKE_DAEMON_BUSY: '1' })
          assert.match(busy.stderr, /另一个安装操作正在执行/)
          const stillBlocked = update({ RENAME_FAULT: 'restore' })
          assert.equal(stillBlocked.status, 1, stillBlocked.stderr)
          assert.equal(lastOperation(fixture).phase, 'restore')
          assert.deepEqual(bytes(path.join(previous, executable)), original)
        }
        if (fault === 'interrupted') {
          // A retry blocked before publication must already have recovered the old executable.
          const blocked = update({ FAKE_DAEMON_LOCKED: '1' })
          assert.equal(blocked.status, 1, blocked.stderr)
          assert.equal(lastOperation(fixture).phase, 'wait-lock')
          assert.deepEqual(bytes(path.join(lib, executable)), original)
          assert.ok(!existsSync(work))
        }
        const retry = update()
        assert.equal(retry.status, 0, retry.stderr)
        assert.equal(lastOperation(fixture).result, 'succeeded')
        assert.notDeepEqual(bytes(path.join(lib, executable)), original)
        assert.ok(existsSync(path.join(fixture.state, 'active')))
        assert.ok(!existsSync(work))
      }))
  }

  it('update rejects configuration options before any network access', () =>
    withInstall(({ fixture, configFile, tokenFile }) => {
      const log = path.join(fixture.state, 'update-curl')
      for (const suffix of [
        ['--config-file', configFile], ['--token-file', tokenFile],
      ]) {
        const result = fixture.run([
          'update', '--environment-id', ENVIRONMENT_ID, '--version', '1.2.0', ...suffix,
        ], { extraEnv: { FAKE_CURL_LOG: log } })
        assert.notEqual(result.status, 0, JSON.stringify(suffix))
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

  it('update rejects an invalid current configuration before stopping the service', () =>
    withInstall(({ fixture, install, update }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      writeFileSync(path.join(root, 'lib/new-marker'), 'new')
      const config = daemonJson({ environmentId: ENVIRONMENT_ID, studioUrl: 'invalid' })
      writeFileSync(path.join(root, 'daemon.json'), config)
      addRelease(fixture, '1.2.0')
      const result = update()
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /\[4\/7 校验解包配置\]/)
      // 预检失败必须发生在服务停止前，旧程序与配置保持不变。
      assert.ok(existsSync(path.join(root, 'lib/new-marker')))
      assert.equal(text(path.join(root, 'daemon.json')), config)
      // 失败发生在取得安装锁之前，现有诊断记录仍保留上次成功的操作。
      assert.equal(lastOperation(fixture).result, 'succeeded')
      assert.equal(lastOperation(fixture).phase, 'done')
      assert.ok(existsSync(path.join(fixture.state, 'active')))
    }))

  it('rejects the old flat configuration before downloading', () =>
    withInstall(({ fixture, configFile, install }) => {
      writeFileSync(configFile, '{"studioUrl":"https://studio.example.com"}')
      const log = path.join(fixture.state, 'old-config-curl')
      const result = install({ FAKE_CURL_LOG: log })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /配置格式不是当前版本/)
      assert.equal(existsSync(log), false)
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
    }))

  it('rejects another card configuration without touching the installation', () =>
    withInstall(({ fixture, install, configFile, tokenFile }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const before = bytes(path.join(root, 'daemon.json'))
      const [otherConfig, otherToken] = fixture.makeInputs({ environmentId: SECOND_ENVIRONMENT_ID })
      const result = install({}, { configFile: otherConfig, tokenFile: otherToken })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /配置属于另一张环境卡片/)
      assert.ok(bytes(path.join(root, 'daemon.json')).equals(before))
      assert.ok(existsSync(path.join(fixture.state, 'active')))
    }))

  it('rejects an invalid daemonConfig through the release preflight', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const before = bytes(path.join(root, 'daemon.json'))
      const config = JSON.stringify({
        environmentId: ENVIRONMENT_ID,
        version: ENVIRONMENT_VERSION,
        daemonConfig: { invalid: true, studioUrl: 'https://studio.example.com' },
      })
      const [configFile, tokenFile] = fixture.makeInputs({ config })
      const result = install({}, { configFile, tokenFile })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /配置校验失败：Invalid daemon configuration: invalid test config 现有安装未改动。/)
      assert.ok(bytes(path.join(root, 'daemon.json')).equals(before))
      assert.ok(existsSync(path.join(fixture.state, 'active')))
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

  it('uninstall removes only the owned service and program', () =>
    withInstall(({ fixture, install, uninstall }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      mkdirSync(path.join(root, 'skills/skill-a'), { recursive: true, mode: 0o700 })
      chmodSync(path.join(root, 'skills'), 0o700)
      writeFileSync(path.join(root, 'skills/skill-a/SKILL.md'), 'user data')
      const result = uninstall()
      assert.equal(result.status, 0, result.stderr)
      assert.ok(!existsSync(path.join(root, 'lib')))
      assert.ok(!existsSync(unitPath(fixture)))
      assert.ok(existsSync(path.join(root, 'daemon.json')))
      assert.ok(existsSync(path.join(root, 'daemon.token')))
      assert.ok(existsSync(path.join(root, 'skills/skill-a/SKILL.md')))
      assert.equal(lastOperation(fixture).type, 'uninstall')
      assert.equal(lastOperation(fixture).result, 'succeeded')
      // 再次卸载保持成功且不虚构错误。
      assert.equal(uninstall().status, 0)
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
        const files = [unit, ...['lib/kk-studio-daemon', 'daemon.json', 'daemon.token'].map(
          (name) => path.join(envRoot(fixture), name),
        )]
        const snapshots = files.map(bytes)
        const commands = path.join(fixture.state, 'commands')
        writeFileSync(commands, '')
        const result = fixture.run(['uninstall', '--environment-id', ENVIRONMENT_ID], { extraEnv })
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
      unlinkSync(path.join(root, 'lib/kk-studio-daemon'))
      const result = uninstall()
      assert.notEqual(result.status, 0)
      assert.ok(existsSync(unitPath(fixture)))
      assert.ok(!existsSync(path.join(root, 'lib/kk-studio-daemon')))
    }))

  it('rejects duplicate, unknown and non-UUID options before network access', () =>
    withInstall(({ fixture, configFile, tokenFile, install, status, uninstall }) => {
      const log = path.join(fixture.state, 'invalid-curl')
      for (const args of [
        ['install', '--environment-id', ENVIRONMENT_ID, '--environment-id', ENVIRONMENT_ID, '--version', '1.1.1', '--config-file', configFile, '--token-file', tokenFile],
        ['install', '--environment-id', ENVIRONMENT_ID, '--version', '1.1.1', '--config-file', configFile, '--token-file', tokenFile, '--unknown-option', 'x'],
        ['install', '--environment-id', 'AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA', '--version', '1.1.1', '--config-file', configFile, '--token-file', tokenFile],
        ['install', '--environment-id', '../bad', '--version', '1.1.1', '--config-file', configFile, '--token-file', tokenFile],
        ['install', '--environment-id', ENVIRONMENT_ID, '--version', '../bad', '--config-file', configFile, '--token-file', tokenFile],
        ['install', '--environment-id', ENVIRONMENT_ID, '--version', '', '--config-file', configFile, '--token-file', tokenFile],
        ['update', '--environment-id', ENVIRONMENT_ID],
        ['update', '--environment-id', ENVIRONMENT_ID, '--version', 'x', '--version', 'y'],
        ['status', '--environment-id', ENVIRONMENT_ID, '--version', '1'],
        ['uninstall', '--environment-id', ENVIRONMENT_ID, '--config-file', configFile],
      ]) {
        const result = fixture.run(args, { extraEnv: { FAKE_CURL_LOG: log } })
        assert.notEqual(result.status, 0, JSON.stringify(args))
      }
      assert.equal(existsSync(log), false)
      assert.equal(status().status, 1)
      assert.equal(uninstall().status, 0)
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

  it('rejects a version mismatch and unsafe input permissions', () =>
    withInstall(({ fixture, configFile, install }) => {
      assert.notEqual(install({ FAKE_DAEMON_VERSION: '9.9.9' }).status, 0)
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
      chmodSync(configFile, 0o644)
      assert.notEqual(install().status, 0)
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
    }))

  it('uses the system bash and prints help', () =>
    withInstall(({ fixture, install }) => {
      writeExecutable(path.join(fixture.bindir, 'bash'), '#!/bin/sh\nexit 99\n')
      assert.equal(install().status, 0)
      assert.equal(fixture.run(['help']).status, 0)
      assert.notEqual(fixture.run(['unknown-command']).status, 0)
    }))
})
