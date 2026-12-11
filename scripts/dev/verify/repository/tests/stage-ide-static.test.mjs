import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { writeTarGz } from '../../../../daemon/tests/support/tar.mjs'
import { stageIdeStatic } from '../../../lib/stage-ide-static.mjs'

const version = '0.0.0-fixture'
const platforms = ['linux-amd64', 'linux-arm64', 'macos-amd64', 'macos-arm64', 'windows-amd64']
const workbench = 'out/vs/code/browser/workbench/workbench.js'
const shared = {
  'out/nls.messages.js': 'nls',
  [workbench]: 'workbench',
  'out/vs/code/browser/workbench/workbench.css': 'css',
  'out/vs/editor/common/services/editorWebWorkerMain.js': 'worker',
  'out/media/codicon.ttf': 'font',
  'node_modules/vscode-oniguruma/release/onig.wasm': 'wasm',
  'node_modules/@vscode/vscode-languagedetection/model/group1-shard1of1.bin': 'model',
  'resources/server/favicon.ico': 'icon',
}

function fixture(t, customize = (_, entries) => entries) {
  const root = mkdtempSync(join(tmpdir(), 'kk-ide-static-test-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const codeServer = {}
  for (const platform of platforms) {
    const name = `code-server-${version}-${platform}`
    const archive = join(root, `${name}.tar.gz`)
    const entries = Object.entries({
      ...shared,
      'out/server-main.js': platform,
      'out/vs/workbench/api/node/extensionHostProcess.js': platform,
      'out/vs/workbench/contrib/webview/browser/pre/service-worker.js': platform,
      'resources/server/manifest.json': platform,
      'extensions/platform/native.node': platform,
      'node_modules/node-pty/prebuilds/pty.node': platform,
    }).map(([name, content]) => ({ name, content }))
    writeTarGz(archive, customize(platform, entries).map(member => ({
      ...member, name: `${name}/lib/vscode/${member.name}`,
    })))
    codeServer[platform] = {
      url: `https://github.com/fengwk/code-server/releases/download/v${version}/${name}.tar.gz`,
      sha256: createHash('sha256').update(readFileSync(archive)).digest('hex'),
    }
  }
  return { root, manifest: { codeServerVersion: version, codeServer }, output: join(root, 'ide-static') }
}

test('stages one versioned tree of exact core bytes regardless of archive order and host bytes', async t => {
  const { root, manifest, output } = fixture(t, (platform, entries) => platform.startsWith('macos') ? entries.reverse() : entries)
  const files = dir => readdirSync(dir, { withFileTypes: true }).flatMap(entry => entry.isDirectory()
    ? files(join(dir, entry.name)) : [join(dir, entry.name).slice(output.length + 1)])
  const prefix = `${version}/lib/vscode/`
  for (let run = 0; run < 2; run++) {
    if (run) {
      mkdirSync(join(output, '0.0.0-old'))
      writeFileSync(join(output, '0.0.0-old/stale.js'), 'old')
    }
    await stageIdeStatic(manifest, output, root)
    assert.deepEqual(files(output).sort(), Object.keys(shared).sort().map(name => prefix + name))
    for (const [name, bytes] of Object.entries(shared)) assert.equal(readFileSync(join(output, prefix, name), 'utf8'), bytes)
  }
  assert.equal(readdirSync(root).some(name => name.startsWith('.ide-static-')), false)
})

test('checks all five official digests before inspecting even an invalid core', async t => {
  const { root, manifest, output } = fixture(t, (_, entries) => entries.filter(entry => entry.name !== workbench))
  for (const platform of platforms) {
    const release = manifest.codeServer[platform]
    const digest = release.sha256
    release.sha256 = '0'.repeat(64)
    await assert.rejects(stageIdeStatic(manifest, output, root), new RegExp(`SHA-256 mismatch: ${platform}`))
    release.sha256 = digest
  }
  await assert.rejects(stageIdeStatic(manifest, output, root), /Missing required core asset: .*workbench\.js/)
  delete manifest.codeServer['windows-amd64']
  await assert.rejects(stageIdeStatic(manifest, output, root), /exactly five/)
  assert.equal(readdirSync(root).includes('ide-static'), false)
})

test('rejects differing core bytes even when all archives match the pinned hashes', async t => {
  const { root, manifest, output } = fixture(t, (platform, entries) => {
    if (platform === 'windows-amd64') entries.find(entry => entry.name === workbench).content += '!'
    return entries
  })
  await assert.rejects(stageIdeStatic(manifest, output, root), /Core asset differs: windows-amd64: .*workbench\.js/)
  assert.equal(readdirSync(root).includes('ide-static'), false)
})

test('refuses native binaries and symlinks inside the core selection', async t => {
  for (const entry of [
    { name: 'node_modules/vscode-oniguruma/release/addon.node', content: 'native' },
    { name: 'out/vs/core-alias.js', type: 'symlink', linkname: '../server-main.js' },
  ]) {
    const { root, manifest, output } = fixture(t, (_, entries) => [...entries, entry])
    await assert.rejects(stageIdeStatic(manifest, output, root), /Forbidden core asset/)
    assert.equal(readdirSync(root).includes('ide-static'), false)
  }
})
