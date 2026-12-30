import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { test } from 'node:test'

// Run in a dedicated checkout: the distribution profile replaces target/classes/static.
test('distribution rejects incomplete IDE inputs and packages all required entries', t => {
  const server = resolve(import.meta.dirname, '../../..')
  const target = join(server, 'web/target')
  mkdirSync(target, { recursive: true })
  const fixture = mkdtempSync(join(target, 'distribution-'))
  t.after(() => rmSync(fixture, { recursive: true, force: true }))
  const manifest = readFileSync(join(server, '../environment/runtime-manifest.json'))
  const { codeServerVersion } = JSON.parse(manifest)
  const ide = join(fixture, 'ide')
  mkdirSync(ide)
  const frontend = join(fixture, 'spa')
  mkdirSync(frontend)
  writeFileSync(join(frontend, 'index.html'), 'spa')
  const build = () => spawnSync('mvn', [
    '-o', '-B', '-ntp', '-q', '-pl', 'web', '-am', '-Pdistribution', 'package',
    '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest=E2eToolPermissionProfileTest#productionDefaultKeepsReadUnrestricted',
    `-Dkk-studio.frontend.dist=${frontend}`, `-Dkk-studio.ide.static=${ide}`,
  ], { cwd: server, encoding: 'utf8' })
  function reject() {
    const result = build()
    assert.equal(result.status, 1, result.stderr)
    assert.match(result.stdout + result.stderr, /distribution profile requires -Dkk-studio.ide.static/)
  }
  reject()
  const stamp = createHash('sha256').update(manifest).update('\0')
    .update(readFileSync(join(server, '../scripts/dev/lib/stage-ide-static.mjs'))).digest('hex').slice(0, 16)
  writeFileSync(join(ide, '.staged-key'), `${stamp}\n`)
  reject()
  const workbench = 'vs/code/browser/workbench/workbench'
  const files = [`${workbench}.js`, `${workbench}.css`, 'nls.messages.js']
    .map(file => `${codeServerVersion}/lib/vscode/out/${file}`)
  for (const file of files) {
    mkdirSync(dirname(join(ide, file)), { recursive: true })
    writeFileSync(join(ide, file), 'asset')
  }
  const result = build()
  assert.equal(result.status, 0, result.stdout + result.stderr)
  const jars = readdirSync(target).filter(file => file.endsWith('.jar'))
  assert.equal(jars.length, 1)
  const list = spawnSync(join(process.env.JAVA_HOME, 'bin/jar'), ['tf', join(target, jars[0])], { encoding: 'utf8' })
  assert.equal(list.status, 0, list.stderr)
  const entries = new Set(list.stdout.split(/\r?\n/))
  for (const file of files) assert.ok(entries.has(`BOOT-INF/classes/ide-static/${file}`), file)
  for (const file of files) {
    rmSync(join(ide, file))
    reject()
    writeFileSync(join(ide, file), 'asset')
  }
})
