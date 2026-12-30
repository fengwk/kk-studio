import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import * as fs from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { runInNewContext } from 'node:vm'

const web = fileURLToPath(new URL('../../../server/web/src/test/resources/fun/fengwk/kkstudio/web/', import.meta.url))
const ide = 'environment/ide/'
function scratch(t) {
  const dir = fs.mkdtempSync(path.join(tmpdir(), 'browser-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  return dir
}

for (const trigger of ['change', 'poll']) {
  test(`configuration ${trigger}: failed rename keeps old snapshot and identical update can publish`, async t => {
    const dir = scratch(t)
    const target = path.join(dir, 'config-probe.json')
    let value = 'old'
    let change, poll, fail = false
    const errors = []
    const vscode = {
      workspace: {
        workspaceFolders: [{ uri: { fsPath: dir } }],
        getConfiguration: () => ({ inspect: () => ({ defaultValue: 'old' }), get: () => value }),
        onDidChangeConfiguration(callback) {
          change = callback
          return { dispose() { change = undefined } }
        },
      },
      extensions: { getExtension: () => undefined },
    }
    const modules = {
      vscode, 'node:path': path,
      'node:fs': {
        ...fs,
        renameSync(from, to) {
          if (fail) {
            fail = false
            throw new Error('private-path')
          }
          fs.renameSync(from, to)
        },
      },
    }
    const probe = {}
    runInNewContext(fs.readFileSync(path.join(web, ide, 'configuration-probe/extension.cjs'), 'utf8'), {
      exports: probe, require: name => modules[name], console: { error: (...args) => errors.push(args) },
      setTimeout: callback => { poll = callback },
    })
    await probe.activate()
    t.after(() => { probe.deactivate(); poll() })
    const old = fs.readFileSync(target, 'utf8')
    value = 'new'
    fail = true
    if (trigger === 'change') change()
    else poll()
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(fs.readFileSync(target, 'utf8'), old)
    assert.deepEqual(errors, [['Configuration probe publish failed']])
    poll()
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(JSON.parse(fs.readFileSync(target, 'utf8')).snapshots['workbench.colorTheme'].effective, 'new')
  })
}

function drive(t, script, stack) {
  const dir = scratch(t)
  const playwrightModule = path.join(dir, 'fake.cjs')
  fs.writeFileSync(playwrightModule, `
    exports.expect = { configure: () => ({}) }
    exports.chromium = { launch: async () => ({
      newContext() {
        const error = new Error('private-message')
        error.name = 'AssertionError'
        error.stack = ${JSON.stringify(stack)}
        throw error
      },
      close() { require('node:fs').appendFileSync('closed', 'x') },
    }) }
  `)
  const config = { playwrightModule, recordsDir: playwrightModule,
    baseUrl: 'http://127.0.0.1:1234', ideOrigin: 'http://127.0.0.1:1235' }
  const result = spawnSync(process.execPath, [path.join(web, script), playwrightModule], {
    cwd: dir, encoding: 'utf8', input: JSON.stringify(config) + '\n', timeout: 5000,
  })
  assert.equal(result.status, 1)
  assert.equal(fs.readFileSync(path.join(dir, 'closed'), 'utf8'), 'x')
  assert.equal(result.stderr, '')
  return result.stdout
}

test('trace write failure cannot replace Studio acceptance failure', t => {
  const output = drive(t, ide + 'ide-studio-ui-browser.mjs', 'private-stack')
  assert.deepEqual(output.trim().split('\n').map(line => JSON.parse(line)), [
    { event: 'stage', stage: 'launch-chromium' },
    { event: 'failure', stage: 'launch-chromium', detail: 'AssertionError' },
  ])
})

test('schedule conflict reports only the scenario location, not the following support frame', t => {
  const output = drive(t, 'events/chat-space-schedule-conflict.mjs',
    'private-stack\n at chat-space-schedule-conflict.mjs:22:3\n at chat-space-browser.mjs:68:7')
  assert.equal(output, 'stage config\nstage launch\nfailure AssertionError scenario 22:3\n')
})
