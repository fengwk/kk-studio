/**
 * install.sh safety contracts for the per-card layout: bound card files mutated during download,
 * foreign service definitions and program directories, unsafe managed permissions, failed
 * reinstalls, data retention and the bounded last-operation record.
 */

import assert from 'node:assert/strict'
import { chmodSync, existsSync, mkdirSync, readFileSync, renameSync, rmSync, statSync, symlinkSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { describe, it } from 'node:test'
import { spawnSync } from 'node:child_process'

import {
  ENVIRONMENT_ID,
  InstallFixture,
  SECOND_ENVIRONMENT_ID,
  sha256Of,
  withTempDir,
  writeExecutable,
} from './support/release-fixture.mjs'

const mode = (file) => statSync(file).mode & 0o777
const bytes = (file) => readFileSync(file)
const unitPath = (fixture) => fixture.unitPath
const envRoot = (fixture) => fixture.envRoot
// Test-only host override lets Linux hosts exercise the Darwin fixture; CI uses the real host.
const HOST_OS = process.env.TEST_INSTALLER_HOST_OS ?? (process.platform === 'darwin' ? 'Darwin' : 'Linux')
const MACHINE = process.env.TEST_INSTALLER_MACHINE ?? (process.arch === 'arm64' ? 'arm64' : 'x86_64')
const managedMarker = (fixture) =>
  fixture.hostOs === 'Linux' ? '# Managed by scripts/daemon/install.sh' : '<!-- Managed by scripts/daemon/install.sh -->'

function withInstall(body) {
  return withTempDir((tmp) => {
    const fixture = new InstallFixture(tmp, { hostOs: HOST_OS, machine: MACHINE })
    fixture.bindCard()
    const root = fixture.envRoot
    const context = {
      tmp, fixture,
      configFile: path.join(root, 'daemon.json'),
      tokenFile: path.join(root, 'daemon.token'),
    }
    context.install = (extraEnv = {}, studio = 'https://studio.example.com') => fixture.run([
      'install', '--env', ENVIRONMENT_ID, '--version', '1.1.1', '--studio', studio,
    ], { extraEnv: { KK_STUDIO_BIND_CODE: 'binding-code-for-tests', ...extraEnv } })
    context.update = (extraEnv = {}) => fixture.run([
      'update', '--env', ENVIRONMENT_ID, '--version', '1.2.0',
    ], { extraEnv })
    return body(context)
  })
}

describe('install.sh safety', () => {
  it('validates required binding input and Studio address shape before network or artifact creation', () =>
    withTempDir((tmp) => {
      const fixture = new InstallFixture(tmp)
      const baseArgs = ['install', '--env', ENVIRONMENT_ID, '--version', '1.1.1']
      const invalidStudio = /--studio 必须是 Studio 的地址，例如 https:\/\/studio\.example\.com。/
      for (const [args, extraEnv, expected] of [
        [[...baseArgs, '--studio', 'https://studio.example.com'], {}, /缺少安装凭据/],
        [[...baseArgs, '--studio', 'https://studio.example.com'], { KK_STUDIO_BIND_CODE: '' }, /缺少安装凭据/],
        [[...baseArgs], { KK_STUDIO_BIND_CODE: 'validation-code' }, invalidStudio],
        ...['', 'https:///', 'file:///tmp/studio', 'https://studio.example.com/app/..',
          'https://user@studio.example.com', 'https://studio .example.com',
          'https://studio.example.com?x=1', 'https://studio.example.com#fragment', 'https://studio\u001b.example.com',
        ].map((studio) => [[...baseArgs, '--studio', studio], { KK_STUDIO_BIND_CODE: 'validation-code' }, invalidStudio]),
        [['update', '--env', ENVIRONMENT_ID, '--version', '1.2.0', '--studio', 'https://studio.example.com'], {}, /studio/i],
      ]) {
        const result = fixture.run(args, { extraEnv: { FAKE_CURL_LOG: path.join(fixture.state, 'curl-log'), ...extraEnv } })
        assert.notEqual(result.status, 0)
        assert.equal(expected.test(result.stderr), true)
      }
      assert.equal(existsSync(path.join(fixture.state, 'curl-log')), false)
      assert.equal(existsSync(fixture.installRoot), false)
    }))

  it('passes the binding code only on stdin, not argv, child environment, output or diagnostics', () =>
    withInstall(({ fixture, install }) => {
      const secret = 'secret-bind-code-stdin-only'
      const result = install({ KK_STUDIO_BIND_CODE: secret })
      assert.equal(result.status, 0)
      const argv = readFileSync(path.join(fixture.state, 'daemon-argv.txt'), 'utf8')
      const childEnv = readFileSync(path.join(fixture.state, 'child-env'), 'utf8')
      const output = `${result.stdout}${result.stderr}`
      const diagnostic = readFileSync(path.join(envRoot(fixture), 'last-operation.json'), 'utf8')
      assert.equal(argv.includes(secret), false)
      assert.equal(childEnv.includes('present'), false)
      assert.equal(output.includes(secret), false)
      assert.equal(diagnostic.includes(secret), false)
    }))

  it('rejects a running but unregistered service even with an old install receipt', () =>
    withInstall(({ fixture, install }) => {
      const work = path.join(fixture.envRoot, '.work')
      mkdirSync(work, { mode: 0o700 })
      writeFileSync(path.join(work, 'ready'), '')
      const result = install({ FAKE_WITHHOLD_READY: '1', DAEMON_VERIFY_TIMEOUT_SECONDS: '1' })
      assert.ok(existsSync(path.join(fixture.state, 'active')), 'a running process is not proof of registration')
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /尚未确认连接到 Studio/)
      assert.doesNotMatch(result.stdout, /安装完成/)
      assert.equal(JSON.parse(bytes(path.join(fixture.envRoot, 'last-operation.json'))).result, 'failed')
    }))

  it('maps an invalid binding code to the reinstall-command guidance', () =>
    withInstall(({ fixture, install }) => {
      const result = install({ KK_STUDIO_BIND_CODE: 'invalid-bind-code-for-tests', FAKE_BIND_FAIL: 'invalid' })
      assert.notEqual(result.status, 0)
      assert.equal(result.stderr.includes('安装命令已失效（已使用、已过期或已被新复制的命令取代），请在 Studio 中重新复制安装命令后运行。'), true)
      assert.equal(`${result.stdout}${result.stderr}`.includes('invalid-bind-code-for-tests'), false)
      assert.equal(existsSync(path.join(fixture.state, 'active')), false)
    }))

  it('resumes a running service when reinstall binding fails with an invalid code', () =>
    withInstall(({ fixture, install, configFile, tokenFile }) => {
      assert.equal(install().status, 0)
      const active = path.join(fixture.state, 'active')
      assert.ok(existsSync(active), 'the original service must be running before reinstall')
      const files = [configFile, tokenFile, path.join(envRoot(fixture), 'lib/kk-cli'), unitPath(fixture)]
      const before = files.map(bytes)
      const commandsPath = path.join(fixture.state, 'commands')
      if (fixture.hostOs === 'Linux') {
        writeFileSync(commandsPath, '')
      }

      const result = install({ FAKE_BIND_FAIL: 'invalid' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /安装命令已失效/)
      assert.ok(existsSync(active), 'the original service must be active again after failed binding')
      assert.match(result.stderr, /已请求重新启动原服务，请在 Studio 确认连接状态。/)
      files.forEach((file, index) => assert.deepEqual(bytes(file), before[index], file))
      if (fixture.hostOs === 'Linux') {
        const commands = readFileSync(commandsPath, 'utf8').split('\n')
        const serviceName = `kk-cli-${ENVIRONMENT_ID}.service`
        const stop = commands.indexOf(`--user stop ${serviceName}`)
        const start = commands.indexOf(`--user start ${serviceName}`)
        assert.ok(stop >= 0 && start > stop, 'systemctl must stop and then start the original service')
      }
    }))

  it('reports both binding rejection and a failed attempt to restart the original service', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const result = install({
        FAKE_BIND_FAIL: 'invalid',
        FAKE_MANAGER_FAIL: fixture.hostOs === 'Linux' ? 'start' : 'bootstrap',
      })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /安装命令已失效/)
      assert.match(result.stderr, /原服务未能重新启动/)
      assert.ok(!existsSync(path.join(fixture.state, 'active')))
    }))

  it('keeps an installed but stopped service inactive when reinstall binding fails with an invalid code', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const active = path.join(fixture.state, 'active')
      rmSync(active)
      assert.ok(existsSync(unitPath(fixture)))

      const result = install({ FAKE_BIND_FAIL: 'invalid' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /安装命令已失效/)
      assert.doesNotMatch(result.stderr, /已请求重新启动原服务/)
      assert.ok(!existsSync(active), 'a previously stopped service must not be started')
    }))

  it('defers origin trust to kk-cli and reports its failure with a redacted detail line', () =>
    withInstall(({ fixture, install }) => {
      const secret = 'maliciously-emitted-bind-secret'
      const studio = 'http://studio.example.com/'
      const result = install({ KK_STUDIO_BIND_CODE: secret, FAKE_BIND_FAIL: 'malicious' }, studio)
      assert.notEqual(result.status, 0)
      const output = `${result.stdout}${result.stderr}`
      const message = `无法与 Studio 完成连接。请确认这台电脑可以访问 ${studio} 后重新运行安装命令。详细信息：BIND_FAILED: rejected code [已脱敏]`
      assert.equal(output.includes(secret), false)
      assert.ok(result.stderr.split('\n').some((line) => line.endsWith(message)), 'report the requested origin and redacted kk-cli error')
      const diagnostic = readFileSync(path.join(envRoot(fixture), 'last-operation.json'), 'utf8')
      assert.equal(diagnostic.includes(secret), false)
    }))

  it('update rejects bound-card files mutated during the download before stopping the service', () =>
    withInstall(({ fixture, install, update, configFile, tokenFile }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const before = [configFile, tokenFile].map(bytes)
      const program = path.join(root, 'lib/kk-cli')
      const installed = bytes(program)
      const asset = `kk-cli-v1.2.0-${fixture.releaseOs}-${fixture.releaseArch}.tar.gz`
      const archive = path.join(fixture.httpDir, asset)
      fixture.buildArchive(archive, null, '1.2.0')
      writeFileSync(`${archive}.sha256`, `${sha256Of(archive)}  ${asset}\n`)
      const real = path.join(fixture.bindir, 'curl.real')
      renameSync(path.join(fixture.bindir, 'curl'), real)
      for (const [label, mutation] of [
        ['metadata symlink', `rm -f "${configFile}"; ln -s "${tokenFile}" "${configFile}"`],
        ['missing token', `rm -f "${tokenFile}"`],
      ]) {
        for (const [index, file] of [configFile, tokenFile].entries()) {
          rmSync(file, { force: true })
          writeFileSync(file, before[index], { mode: 0o600 })
        }
        writeExecutable(path.join(fixture.bindir, 'curl'),
          '#!/bin/sh\n' +
          `"${real}" "$@" || exit $?\n` +
          `case "$*" in *.tar.gz) ${mutation} ;; esac\n`)
        const result = update()
        assert.notEqual(result.status, 0, `${label}: ${result.stdout}`)
        assert.match(result.stderr, /daemon check/, label)
        assert.ok(!result.stderr.includes('fixture-bound-credential'), label)
        assert.ok(installed.equals(bytes(program)), label)
        assert.ok(existsSync(path.join(fixture.state, 'active')), 'the running service must stay untouched')
        assert.ok(!existsSync(path.join(root, '.work')), 'no staging may precede card verification')
      }
    }))

  it('does not publish a program when the post-bind card check fails', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const program = path.join(root, 'lib/kk-cli')
      const before = bytes(program)
      const result = install({ FAKE_CHECK_FAIL: '1' })
      assert.notEqual(result.status, 0)
      assert.match(result.stderr, /daemon check/)
      assert.ok(before.equals(bytes(program)))
      assert.ok(!existsSync(path.join(fixture.state, 'active')))
    }))

  it('reinstall replaces a different build with the same version without deleting card data', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const program = path.join(fixture.envRoot, 'lib/kk-cli')
      const expected = sha256Of(program)
      const userFile = path.join(fixture.envRoot, 'notes.txt')
      writeFileSync(userFile, 'keep', { mode: 0o600 })
      // The fixture executable still reports the same version, but its bytes differ.
      writeFileSync(program, '\n# different build\n', { flag: 'a' })
      assert.notEqual(sha256Of(program), expected)
      assert.equal(install().status, 0)
      assert.equal(sha256Of(program), expected)
      assert.equal(readFileSync(userFile, 'utf8'), 'keep')
      assert.ok(existsSync(path.join(fixture.state, 'active')))
    }))

  it('a failed reinstall keeps the running installation unchanged', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const files = [path.join(root, 'daemon.json'), path.join(root, 'daemon.token'), path.join(root, 'lib/kk-cli'), unitPath(fixture)]
      const before = files.map((file) => bytes(file))
      const result = install({ FAKE_DAEMON_VERSION: '9.9.9' })
      assert.notEqual(result.status, 0)
      files.forEach((file, index) => assert.ok(before[index].equals(bytes(file)), file))
      assert.ok(existsSync(path.join(fixture.state, 'active')), 'the running service must not be stopped')
    }))

  it('rejects unsafe managed path permissions without repairing them', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const program = bytes(path.join(root, 'lib/kk-cli'))
      chmodSync(root, 0o770)
      const result = install()
      assert.notEqual(result.status, 0)
      assert.ok(result.stderr.includes('unsafe permissions'), result.stderr)
      assert.equal(mode(root), 0o770)
      assert.ok(program.equals(bytes(path.join(root, 'lib/kk-cli'))))
      assert.ok(existsSync(path.join(fixture.state, 'active')))
    }))

  it('rejects a foreign service definition without touching it', () =>
    withInstall(({ fixture, install }) => {
      const unit = unitPath(fixture)
      mkdirSync(path.dirname(unit), { recursive: true })
      writeFileSync(unit, fixture.hostOs === 'Linux'
        ? `${managedMarker(fixture)}\n[Service]\nExecStart=/bin/true\n`
        : `<?xml version="1.0" encoding="UTF-8"?>\n${managedMarker(fixture)}\n<plist version="1.0"><dict/></plist>\n`)
      const nativeStat = spawnSync('which', ['stat'], { encoding: 'utf8' }).stdout.trim()
      assert.ok(nativeStat)
      writeExecutable(
        path.join(fixture.bindir, 'stat'),
        '#!/bin/sh\n' +
          `if { [ "$1" = -c ] || [ "$1" = -f ]; } && [ "$2" = %u ] && [ "$3" = '${unit}' ]; then\n` +
          '  printf "%s\\n" "$(( $(id -u) + 1 ))"\n' +
          'else\n' +
          `  exec ${nativeStat} "$@"\n` +
          'fi\n',
      )
      const before = bytes(unit)
      // Run with the default locale and a C locale: Bash 3 must keep the UTF-8 diagnostic and a
      // non-zero status without treating the adjacent punctuation as part of the variable name.
      for (const extraEnv of [{}, { LC_ALL: 'C', LANG: 'C' }]) {
        const result = install(extraEnv)
        assert.notEqual(result.status, 0, `${result.stdout}\n${result.stderr}`)
        for (const expected of ['belongs to another user', unit, '不要伪造所有权标记']) {
          assert.ok(result.stderr.includes(expected), expected)
        }
        assert.ok(!result.stderr.includes('token-value'))
      }
      assert.ok(before.equals(bytes(unit)))
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
    }))

  it('rejects a definition that does not run this card program', () =>
    withInstall(({ fixture, install }) => {
      const unit = unitPath(fixture)
      const other = path.join(fixture.installRoot, 'environments', SECOND_ENVIRONMENT_ID)
      mkdirSync(path.dirname(unit), { recursive: true })
      const lines = fixture.hostOs === 'Linux'
        ? [
            managedMarker(fixture),
            '[Service]',
            `ExecStart="${other}/lib/kk-cli" daemon start ${SECOND_ENVIRONMENT_ID} --runtime-dir "${other}/lib"`,
          ]
        : [
            '<?xml version="1.0" encoding="UTF-8"?>',
            managedMarker(fixture),
            '<plist version="1.0"><dict><key>ProgramArguments</key><array>',
            `<string>${other}/lib/kk-cli</string>`,
            '<string>daemon</string>',
            '<string>start</string>',
            `<string>${SECOND_ENVIRONMENT_ID}</string>`,
            '<string>--runtime-dir</string>',
            `<string>${other}/lib</string>`,

            '</array></dict></plist>',
          ]
      writeFileSync(unit, lines.join('\n') + '\n')
      const result = install()
      assert.notEqual(result.status, 0, `${result.stdout}\n${result.stderr}`)
      assert.match(result.stderr, /does not run this environment program/)
      assert.ok(existsSync(unit))
      assert.ok(!existsSync(path.join(envRoot(fixture), 'lib')))
    }))

  it('rejects a program directory without the owned service', () =>
    withInstall(({ fixture, install }) => {
      const root = envRoot(fixture)
      mkdirSync(path.join(root, 'lib'), { recursive: true, mode: 0o700 })
      writeFileSync(path.join(root, 'lib/unknown'), 'unknown')
      const result = install()
      assert.notEqual(result.status, 0, `${result.stdout}\n${result.stderr}`)
      assert.match(result.stderr, /program directory exists without the owned service/)
      assert.ok(existsSync(path.join(root, 'lib/unknown')))
      assert.ok(!existsSync(path.join(fixture.state, 'active')))
    }))

  it('never adopts a symlink as the installed or recovery program directory', () =>
    withInstall(({ fixture, install }) => {
      assert.equal(install().status, 0)
      const root = envRoot(fixture)
      const lib = path.join(root, 'lib')
      const work = path.join(root, '.work')
      const external = path.join(fixture.root, 'external-program')
      renameSync(lib, external)
      mkdirSync(work, { mode: 0o700 })
      for (const link of [lib, path.join(work, 'previous-lib')]) {
        symlinkSync(external, link)
        const result = install()
        assert.equal(result.status, 1, result.stderr)
        assert.ok(result.stderr.includes(`symbolic link directory is unsafe: ${link}`), result.stderr)
        assert.ok(existsSync(path.join(external, 'kk-cli')))
        assert.ok(existsSync(link))
        assert.ok(existsSync(path.join(fixture.state, 'active')))
        rmSync(link)
      }
    }))

  it('update failure keeps bound-card files, unrelated user data and the previous program', () =>
    withInstall(({ fixture, install, update }) => {
      const initial = install()
      const stage = initial.stderr.match(/^\[[1-7]\/7 /gm)?.at(-1)?.[1] ?? 'unknown'
      assert.equal(initial.status, 0,
        `initial install: stage=${stage}, lockTimeout=${initial.stderr.includes('取得安装操作锁超时')}`)
      const root = envRoot(fixture)
      mkdirSync(path.join(root, 'user-data'), { recursive: true, mode: 0o700 })
      writeFileSync(path.join(root, 'user-data/keep.txt'), 'retained-private-data')
      const metadata = bytes(path.join(root, 'daemon.json'))
      const token = bytes(path.join(root, 'daemon.token'))
      writeFileSync(path.join(root, 'lib/previous-marker'), 'previous')
      const result = update({ FAKE_DAEMON_VERSION: '9.9.9' })
      assert.notEqual(result.status, 0)
      assert.deepEqual(bytes(path.join(root, 'daemon.json')), metadata)
      assert.deepEqual(bytes(path.join(root, 'daemon.token')), token)
      assert.ok(existsSync(path.join(root, 'user-data/keep.txt')))
      assert.ok(existsSync(path.join(root, 'lib/previous-marker')))
      const record = JSON.parse(readFileSync(path.join(root, 'last-operation.json'), 'utf8'))
      assert.deepEqual(Object.keys(record).sort(), [
        'errorCode', 'operationId', 'phase', 'result', 'targetVersion', 'time', 'type',
      ])
      assert.equal(record.type, 'install')
      assert.equal(record.result, 'succeeded')
      assert.ok(JSON.stringify(record).length <= 4096)
      assert.doesNotMatch(JSON.stringify(record), /daemon-token-for-tests|retained-private-data/)
    }))
})
