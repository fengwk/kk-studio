import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { test } from 'node:test'

import { repositoryRoot } from '../../dev/lib/repo-root.mjs'
import { writeTarGz } from './support/tar.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'scripts/daemon/smoke-archive.sh')
const WINDOWS_SCRIPT = path.join(ROOT, 'scripts/daemon/smoke-archive.ps1')
const HOST = os.platform() === 'darwin' ? 'macos' : 'linux'
const ARCH = ['arm64', 'aarch64'].includes(os.arch()) ? 'arm64' : 'amd64'
const ARCHIVE_NAME = `kk-studio-daemon-v1.0.0-${HOST}-${ARCH}.tar.gz`
const UNIX_HOST = ['linux', 'darwin'].includes(os.platform())
const EXTENSION_FILES = ['extension.cjs', 'bridge.cjs', 'documents.cjs', 'framing.cjs', 'host-actions.cjs', 'package.json']
const RIPGREP_PACKAGE = 'runtime/code-server/lib/vscode/node_modules/@vscode/ripgrep-universal'
const RIPGREP_BINARY = `${RIPGREP_PACKAGE}/bin/${process.platform}-${process.arch}/rg`
const RIPGREP_EXECUTABLE = '#!/bin/sh\n[ "$1" = --version ] || exit 2\necho "ripgrep 99.0.0"\n'

function withArchive(body, { ripgrep = 'bundled', ripgrepPackage = true, testSuite = false, missingExtensionFile = null, binary = true } = {}) {
  const root = mkdtempSync(path.join(os.tmpdir(), 'kk-daemon-smoke-test-'))
  try {
    const members = [
      { name: 'runtime/code-server/out/node/entry.js', content: '// bundled runtime\n' },
      { name: 'runtime/code-server/lib/vscode/product.json', content: '{}\n' },
      { name: 'runtime/code-server/lib/node', content: `#!/bin/sh\nexec "${process.execPath}" "$@"\n`, mode: 0o755 },
      ...EXTENSION_FILES.map((name) => ({ name: `ide-extension/${name}`, content: `// ${name}\n` })),
      { name: 'runtime-manifest.json', content: '{"daemonVersion":"1.0.0"}\n' },
      { name: 'LICENSE', content: 'license\n' },
      { name: 'THIRD_PARTY_NOTICES', content: 'notices\n' },
    ]
    if (binary) {
      members.push({
        name: 'kk-studio-daemon',
        content: '#!/bin/sh\ncase "$1" in --version) echo "kk-studio-daemon 1.0.0";; --check-config) echo "ok";; *) exit 2;; esac\n',
        mode: 0o755,
      })
    }
    if (ripgrep === 'outside') {
      members.push({ name: 'rg', content: RIPGREP_EXECUTABLE, mode: 0o755 })
      members.push({ name: RIPGREP_BINARY, type: 'symlink', linkname: path.relative(path.dirname(RIPGREP_BINARY), 'rg') })
    } else if (ripgrep !== 'missing') {
      members.push({ name: RIPGREP_BINARY, content: RIPGREP_EXECUTABLE, mode: ripgrep === 'bundled' ? 0o755 : 0o644 })
    }
    if (missingExtensionFile) {
      members.splice(members.findIndex((entry) => entry.name === `ide-extension/${missingExtensionFile}`), 1)
    }
    if (testSuite) {
      members.push({ name: 'ide-extension/extension.test.cjs', content: '// tests\n' })
    }
    if (ripgrepPackage) {
      // Match the upstream ESM package contract, including the npm architecture override.
      const dir = ripgrepPackage === 'outside' ? 'node_modules/@vscode/ripgrep-universal' : RIPGREP_PACKAGE
      members.push({ name: `${dir}/package.json`, content: '{"type":"module","main":"index.js"}\n' })
      members.push({ name: `${dir}/index.js`, content: `import { fileURLToPath } from 'node:url'
export const rgPath = fileURLToPath(new URL('./bin/' + process.platform + '-' + (process.env.npm_config_arch || process.arch) + '/rg', import.meta.url))
` })
    }
    const archive = path.join(root, ARCHIVE_NAME)
    writeTarGz(archive, members.map((entry) => ({ type: 'file', mode: 0o644, ...entry })))
    return body({ archive, root })
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

const run = (archive, env = {}) => spawnSync('bash', [SCRIPT, archive], {
  cwd: ROOT,
  encoding: 'utf8',
  env: { ...process.env, ...env },
})

test('smoke archive rejects invalid arguments', () => {
  assert.equal(spawnSync('bash', [SCRIPT, '--help'], { encoding: 'utf8' }).status, 1)
  assert.equal(spawnSync('bash', [SCRIPT], { encoding: 'utf8' }).status, 1)
})

test('Windows smoke prefers native tar and selects one fallback executable', () => {
  const source = readFileSync(WINDOWS_SCRIPT, 'utf8')
  assert.match(source, /Join-Path \$env:SystemRoot 'System32\\tar\.exe'/)
  assert.match(source, /Get-Command tar\.exe -CommandType Application -ErrorAction Stop \| Select-Object -First 1/)
  assert.match(source, /& \$tarPath -xzf \$Archive -C \$temp/)
})

test('Windows smoke runs the shared ripgrep probe from lib/vscode using bundled Node', () => {
  const source = readFileSync(WINDOWS_SCRIPT, 'utf8')
  assert.match(source, /\$node = Join-Path \$codeServer 'lib\\node\.exe'/)
  assert.match(source, /\$probe = Join-Path \$codeServer 'lib\\vscode\\\.kk-studio-smoke-ripgrep\.mjs'/)
  assert.match(source, /Copy-Item -LiteralPath \(Join-Path \$PSScriptRoot 'smoke-ripgrep\.mjs'\) -Destination \$probe/)
  assert.match(source, /'NODE_OPTIONS', 'NODE_PATH', 'npm_config_arch'/)
  assert.match(source, /& \$node \$probe\s+if \(\$LASTEXITCODE -ne 0\) \{ throw 'bundled code-server ripgrep smoke failed' \}/)
})

test('Unix smoke imports staged ripgrep and executes its native binary without host overrides', { skip: !UNIX_HOST }, () => {
  withArchive(({ archive }) => {
    const result = run(archive, { NODE_OPTIONS: '--invalid-smoke-test-option', npm_config_arch: 'not-the-host-arch' })
    assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`)
    assert.match(result.stdout, /^ripgrep 99\.0\.0$/m)
    assert.match(result.stdout, /archive smoke ok/)
  })
})

test('Unix smoke rejects missing, unstaged or unusable ripgrep', { skip: !UNIX_HOST }, () => {
  for (const [options, diagnostic] of [
    [{ ripgrepPackage: false }, /ERR_MODULE_NOT_FOUND/],
    [{ ripgrepPackage: 'outside', ripgrep: 'missing' }, /@vscode\/ripgrep-universal is not a file inside/],
    [{ ripgrep: 'missing' }, /ENOENT/],
    [{ ripgrep: 'outside' }, /rgPath is not a file inside/],
    [{ ripgrep: 'non-executable' }, /EACCES/],
  ]) {
    withArchive(({ archive }) => {
      const result = run(archive)
      assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`)
      assert.match(result.stderr, /bundled code-server ripgrep smoke failed/)
      assert.match(result.stderr, diagnostic)
    }, options)
  }
})

test('Unix smoke still requires the Daemon executable and IDE extension runtime files', { skip: !UNIX_HOST }, () => {
  withArchive(({ archive }) => {
    const result = run(archive)
    assert.match(result.stderr, /archive is missing executable kk-studio-daemon/)
  }, { binary: false })
  withArchive(({ archive }) => {
    const result = run(archive)
    assert.match(result.stderr, /unexpectedly contains the IDE extension test suite/)
  }, { testSuite: true })
  withArchive(({ archive }) => {
    const result = run(archive)
    assert.match(result.stderr, /archive is missing IDE extension runtime file: package.json/)
  }, { missingExtensionFile: 'package.json' })
})
