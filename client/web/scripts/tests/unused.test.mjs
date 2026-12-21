import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

test('Knip rejects a seeded unused production file', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'knip-guard-'))
  const cli = fileURLToPath(new URL('../../node_modules/knip/bin/knip.js', import.meta.url))
  const run = () => spawnSync(process.execPath, [cli, '--no-progress'], { cwd: root, encoding: 'utf8' })
  try {
    writeFileSync(path.join(root, 'package.json'), '{"private":true,"type":"module"}')
    writeFileSync(path.join(root, 'knip.json'), '{"entry":["index.ts"],"project":["*.ts"]}')
    writeFileSync(path.join(root, 'index.ts'), 'console.log("entry")')
    assert.equal(run().status, 0)
    writeFileSync(path.join(root, 'unused.ts'), 'export const unused = 1')
    const result = run()
    assert.equal(result.status, 1)
    assert.match(result.stdout + result.stderr, /unused.ts/u)
  } finally { rmSync(root, { recursive: true, force: true }) }
})
