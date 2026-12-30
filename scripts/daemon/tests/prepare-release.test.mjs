import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { test } from 'node:test'

import { repositoryRoot } from '../../dev/lib/repo-root.mjs'
import { tarNames, writeTarGz } from './support/tar.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'scripts/daemon/prepare-release.sh')

const run = (args, env = {}) => spawnSync('bash', [SCRIPT, ...args], {
  cwd: ROOT,
  encoding: 'utf8',
  env: { ...process.env, GO_BIN: process.execPath, ...env },
})

test('prepare-release documents its target contract without staging artifacts', () => {
  const result = run(['--help'])
  assert.equal(result.status, 0, result.stderr)
  assert.match(result.stdout, /environment\/release/)
})

test('prepare-release rejects unsupported targets before dependency resolution', () => {
  const result = run(['v1.0.0', 'windows', 'arm64'], { GO_BIN: '/missing/go' })
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /windows-arm64 has no bundled code-server runtime/)
})

test('prepare-release requires a version-matched tag before downloading runtime assets', () => {
  const release = path.join(ROOT, 'environment/release')
  const entries = () => existsSync(release) ? readdirSync(release) : null
  const before = entries()
  const result = run(['v0.0.0', 'linux', 'amd64'])
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /release tag must equal the daemon version/)
  assert.deepEqual(entries(), before)
})

test('prepare-release rejects unsafe or oversized tags before staging', () => {
  for (const tag of ['v', 'v1/2', `v${'a'.repeat(65)}`]) {
    const result = run([tag, 'linux', 'amd64'])
    assert.equal(result.status, 1)
    assert.match(result.stderr, /invalid release tag/)
  }
})

const digest = (bytes) => createHash('sha256').update(bytes).digest('hex')

test('prepare-release stages native theme assets into reproducible archives and preserves IDE search', async (t) => {
  const tar = spawnSync('tar', ['--version'], { encoding: 'utf8' })
  if (!tar.stdout?.includes('GNU tar')) {
    t.skip('release staging requires GNU tar')
    return
  }
  const git = spawnSync('git', ['rev-parse', '--absolute-git-dir'], { cwd: ROOT, encoding: 'utf8' })
  assert.equal(git.status, 0, git.stderr)
  const fixture = mkdtempSync(path.join(tmpdir(), 'kk-prepare-release-'))
  t.after(() => rmSync(fixture, { recursive: true, force: true }))
  const write = (relative, contents, options) => {
    const file = path.join(fixture, relative)
    mkdirSync(path.dirname(file), { recursive: true })
    writeFileSync(file, contents, options)
  }
  const runtime = path.join(fixture, 'runtime.tar.gz')
  const ripgrep = 'lib/vscode/node_modules/@vscode/ripgrep-universal'
  const runtimeFiles = [
    'out/node/entry.js', 'package.json', 'lib/node.exe', 'lib/vscode/package.json',
    'lib/vscode/extensions/theme-defaults/package.json',
    'lib/vscode/extensions/theme-defaults/themes/dark_modern.json',
    'lib/vscode/out/server-main.js', 'lib/vscode/out/vs/code/browser/workbench/workbench.html',
    'lib/vscode/out/vs/code/browser/workbench/workbench.js',
    `${ripgrep}/package.json`, `${ripgrep}/lib/index.js`, `${ripgrep}/bin/win32-x64/rg.exe`,
  ]
  writeTarGz(runtime, [
    ...runtimeFiles.map(file => ({
      name: `code-server/${file}`,
      content: file === 'package.json' ? '{"version":"fixture"}' : `fixture ${file}\n`,
    })),
    {
      name: 'code-server/lib/node',
      mode: 0o755,
      content: '#!/usr/bin/env bash\n[ "$1" = --version ] || exit 2\nprintf "%s\\n" "$FIXTURE_NODE_VERSION"\n',
    },
  ])
  write('LICENSE', 'fixture license\n')
  write('environment/THIRD_PARTY_NOTICES', 'fixture notices\n')
  write('environment/ide-extension/extension.cjs', 'fixture extension\n')
  const version = `1.0.0+${'a'.repeat(58)}` // Exercise '+' at the 64-character limit.
  write('environment/internal/config/version.go', `var DaemonVersion = "${version}"\n`)
  const asset = {
    url: 'https://github.com/fengwk/code-server/releases/download/fixture/runtime.tar.gz',
    sha256: digest(readFileSync(runtime)),
  }
  const nodeLicense = 'fixture Node license\n'
  const localAgentNode = {
    source: 'code-server', version: '24.22.1', licenseSha256: digest(nodeLicense),
    licenseUrl: 'https://raw.githubusercontent.com/nodejs/node/v24.22.1/LICENSE',
  }
  write('node-LICENSE', nodeLicense)
  write('environment/runtime-manifest.json', JSON.stringify({
    codeServerVersion: 'fixture',
    codeServer: { 'windows-amd64': asset, 'macos-arm64': asset, 'macos-amd64': asset, 'linux-arm64': asset },
    localAgentNode,
  }))
  for (const file of ['package.json', 'package-lock.json', 'main.mjs']) write(`environment/localagent-bridge/${file}`, 'fixture\n')
  write('bin/npm', '#!/usr/bin/env bash\nset -eu\ncase "$1" in ci) test "$2" = --ignore-scripts;; run) test "$2" = build; mkdir dist; printf fixture > dist/bridge.mjs; printf fixture > dist/bottega.cjs;; *) exit 1;; esac\n', { mode: 0o755 })
  // Fake the overlay CLI to check ordering and failure propagation with a synthetic tarball.
  write('bin/fixture-cli', '#!/usr/bin/env bash\n[ "$1" = --version ] || exit 2\nprintf "%s\\n" "$FIXTURE_CLI_VERSION"\n', { mode: 0o755 })
  write('bin/go', '#!/usr/bin/env bash\nset -eu\nwhile [ "$1" != -o ]; do shift; done\ncp "$KK_STUDIO_REPO_ROOT/bin/fixture-cli" "$2"\n', { mode: 0o755 })
  write('bin/uname', '#!/usr/bin/env bash\ncase "$1" in -s) echo Darwin;; -m) echo arm64;; *) exit 2;; esac\n', { mode: 0o755 })
  const nodeBin = path.join(fixture, 'bin/node with spaces')
  symlinkSync(process.execPath, nodeBin)
  write('bin/curl', '#!/usr/bin/env bash\nset -eu\nwhile [ "$1" != --output ]; do shift; done\ncase "$3" in https://raw.githubusercontent.com/*) cp "$FIXTURE_NODE_LICENSE" "$2";; *) cp "$FIXTURE_RUNTIME" "$2";; esac\n', { mode: 0o755 })
  write('bin/python3', `#!/usr/bin/env bash
set -eu
[[ "$#" -eq 4 && "$1" = -B && "$2" = "$KK_STUDIO_REPO_ROOT/scripts/dev/preview/vscode-theme/build_managed.py" ]]
[[ "$3" = --staged-runtime && "$4" = "$KK_STUDIO_REPO_ROOT/environment/.kk-cli-stage."*/runtime/code-server ]]
[[ "$(<"$4/out/node/entry.js")" = 'fixture out/node/entry.js' && ! -e "$4/lib/vscode/extensions/theme-defaults/themes/kk-studio-dark.json" ]]
app="$4/lib/vscode/extensions/theme-defaults"
printf '{"contributes":{"themes":[{"id":"KK Studio Dark","label":"KK Studio Dark","uiTheme":"vs-dark","path":"./themes/kk-studio-dark.json"}]}}\\n' > "$app/package.json"
printf '{"name":"KK Studio Dark","type":"dark","colors":{"editor.background":"#171719"},"tokenColors":[{"scope":"comment","settings":{"foreground":"#888888"}}]}\\n' > "$app/themes/kk-studio-dark.json"
[ "$FIXTURE_OVERLAY_FAIL" != yes ] || { echo 'fixture overlay failed' >&2; exit 42; }
printf '{"codeServerVersion":"fixture","vscodeVersion":"fixture","stagedFiles":{"lib/vscode/extensions/theme-defaults/package.json":"fixture","lib/vscode/extensions/theme-defaults/themes/kk-studio-dark.json":"fixture"}}\\n'
`, { mode: 0o755 })
  write('invalid-runtime.tar.gz', 'not the pinned runtime\n')
  const build = (env = {}, target = ['windows', 'amd64']) => run([`v${version}`, ...target], {
    KK_STUDIO_REPO_ROOT: fixture,
    GIT_DIR: git.stdout.trim(),
    GO_BIN: '', // Use the fixture compiler through the default PATH lookup.
    NODE_BIN: nodeBin,
    PATH: `${path.join(fixture, 'bin')}${path.delimiter}${process.env.PATH}`,
    IDE_ARCHIVE_DIR: '',
    FIXTURE_RUNTIME: runtime,
    FIXTURE_NODE_LICENSE: path.join(fixture, 'node-LICENSE'),
    FIXTURE_OVERLAY_FAIL: 'no',
    FIXTURE_CLI_VERSION: `kk-cli ${version}`,
    FIXTURE_NODE_VERSION: `v${localAgentNode.version}`,
    ...env,
  })
  const badInput = build({ FIXTURE_RUNTIME: path.join(fixture, 'invalid-runtime.tar.gz') })
  assert.equal(badInput.status, 1)
  assert.match(badInput.stderr, /code-server SHA256 mismatch/)
  const cache = path.join(fixture, 'release cache')
  const missing = build({ IDE_ARCHIVE_DIR: cache })
  assert.notEqual(missing.status, 0)
  assert.match(missing.stderr, /runtime\.tar\.gz/)
  write('release cache/runtime.tar.gz', 'damaged')
  const corrupted = build({ IDE_ARCHIVE_DIR: cache })
  assert.equal(corrupted.status, 1)
  assert.match(corrupted.stderr, /code-server SHA256 mismatch/)
  const badLicense = build({ FIXTURE_NODE_LICENSE: runtime })
  assert.equal(badLicense.status, 1)
  assert.match(badLicense.stderr, /Node license SHA256 mismatch/)
  const failedOverlay = build({ FIXTURE_OVERLAY_FAIL: 'yes' })
  assert.equal(failedOverlay.status, 42)
  assert.match(failedOverlay.stderr, /fixture overlay failed/)
  await t.test('native macOS rejects wrong versions from kk-cli and bundled Node', () => {
    const badCli = build({ FIXTURE_CLI_VERSION: 'wrong' }, ['macos', 'arm64'])
    assert.equal(badCli.status, 1, badCli.stderr)
    assert.match(badCli.stderr, /^ERROR: --version mismatch$/m)

    const badNode = build({ FIXTURE_NODE_VERSION: 'wrong' }, ['macos', 'arm64'])
    assert.equal(badNode.status, 1, badNode.stderr)
    assert.match(badNode.stderr, /^ERROR: bundled Node version mismatch$/m)
  })

  await t.test('macOS skips executing binaries when either OS or architecture differs', () => {
    for (const target of [['linux', 'arm64'], ['macos', 'amd64']]) {
      const result = build({ FIXTURE_CLI_VERSION: 'wrong', FIXTURE_NODE_VERSION: 'wrong', FIXTURE_NODE_LICENSE: runtime }, target)
      assert.equal(result.status, 1, result.stderr)
      assert.match(result.stderr, /^ERROR: Node license SHA256 mismatch$/m)
    }
  })
  const daemon = path.join(fixture, 'environment')
  assert.equal(existsSync(path.join(daemon, 'release')), false)
  assert.ok(readdirSync(daemon).every((entry) => !entry.startsWith('.kk-cli-stage.')))

  const stage = (env) => {
    const result = build(env)
    assert.equal(result.status, 0, result.stderr)
    const name = `kk-cli-v${version}-windows-amd64.tar.gz`
    const output = path.join(daemon, 'release/windows-amd64', name)
    const members = tarNames(output)
    assert.ok(members.includes('kk-cli.exe'), 'archive is missing the kk-cli Windows executable')
    for (const file of runtimeFiles) {
      assert.ok(members.includes(`runtime/code-server/${file}`), `archive is missing ${file}`)
    }
    assert.ok(members.includes('runtime/code-server/lib/vscode/extensions/theme-defaults/themes/kk-studio-dark.json'))
    assert.ok(members.includes('runtime/localagent/bridge.mjs'))
    assert.ok(members.includes('runtime/localagent/bottega.cjs'))
    assert.ok(members.includes('runtime/localagent/LICENSE.node'))
    const bytes = readFileSync(output)
    assert.equal(bytes.readUInt32LE(4), 0, 'gzip must omit the timestamp')
    const sha = digest(bytes)
    assert.equal(readFileSync(`${output}.sha256`, 'utf8'), `${sha}  ${name}\n`)
    const metadata = JSON.parse(readFileSync(output.replace(/\.tar\.gz$/, '.json'), 'utf8'))
    assert.deepEqual(metadata.runtimeOverlay, {
      codeServerVersion: 'fixture', vscodeVersion: 'fixture', stagedFiles: {
        'lib/vscode/extensions/theme-defaults/package.json': 'fixture',
        'lib/vscode/extensions/theme-defaults/themes/kk-studio-dark.json': 'fixture',
      },
    })
    assert.equal(metadata.codeServerUpstreamSha256, asset.sha256)
    assert.deepEqual(metadata.localAgentNode, localAgentNode)
    assert.equal(metadata.artifactSha256, sha)
    return sha
  }
  const first = stage()
  // Ensure a timestamp from the second run cannot match due to gzip's one-second resolution.
  await new Promise((resolve) => setTimeout(resolve, 1000))
  assert.equal(stage({ GO_BIN: path.join(fixture, 'bin/go') }), first)
  // The pinned local input must produce exactly the same archive without a network fallback.
  assert.equal(stage({ IDE_ARCHIVE_DIR: fixture, FIXTURE_RUNTIME: 'unavailable' }), first)
})
