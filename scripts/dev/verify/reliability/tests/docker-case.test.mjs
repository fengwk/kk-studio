import assert from 'node:assert/strict'
import { once } from 'node:events'
import { watch, mkdirSync, mkdtempSync, realpathSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { CASE_NODE_SCRIPT, DockerCaseHarness, runCommand, summarizeCommand } from '../docker-case.mjs'
import { CASES } from '../matrix.mjs'

test('command timeout overrides a clean SIGTERM handler exit', { skip: process.platform === 'win32' }, async (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-command-'))
  const watcher = watch(root)
  t.after(() => {
    watcher.close()
    rmSync(root, { recursive: true, force: true })
  })
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const ready = once(watcher, 'change', { signal: AbortSignal.timeout(10000) })
  const pending = runCommand(process.execPath, ['-e', `
    process.on('SIGTERM', () => { console.log('handled'); process.exitCode = 0; clearTimeout(guard) })
    const guard = setTimeout(() => process.exit(2), 10000)
    require('node:fs').writeFileSync('ready', '')
  `], { cwd: root, timeoutMs: 100 })
  await ready
  t.mock.timers.tick(100)
  const summary = summarizeCommand(await pending)
  assert.equal(summary.output, 'handled')
  assert.equal(summary.signal, null)
  assert.equal(summary.timedOut, true)
  assert.equal(summary.exitCode, 124)
})

for (const anchor of ['pi', 'pi-base']) {
  test(`${anchor} repair seed changes the intended behavior and can be reversed`, async (t) => {
    const root = realpathSync(mkdtempSync(path.join(tmpdir(), 'reliability-seed-')))
    t.after(() => rmSync(root, { recursive: true, force: true }))
    const { correctSnippet, defectSnippet } = CASES.find((item) => item.anchor === anchor && item.taskClass === 'repair')
    const pi = anchor === 'pi'
    const fixture = pi ? `
      const path = ['4', '5', '6', '7', '8'], compactionIdx = 2
      const contextEntries = ['6', '4', '5']
      for (let i = compactionIdx + 1; i < path.length; i++) {
        contextEntries.push(path[i]);
      }
      console.log(contextEntries.join(','))
    ` : `
      import { matchesGlob } from 'node:path/posix'
      const escapedRoot = '/fixture/pkg', glob = 'src/*.ts'
      let fdPattern = glob
      fdPattern = \`\${escapedRoot}/\${glob}\`;
      console.log(matchesGlob('/fixture/pkg/src/alpha.ts', fdPattern))
    `
    writeFileSync(path.join(root, 'fixture.mjs'), fixture)
    async function replace(from, to) {
      const result = await runCommand(process.execPath, ['--input-type=module', '-e', CASE_NODE_SCRIPT], {
        cwd: root, input: JSON.stringify({ op: 'replace', path: 'fixture.mjs', from, to }),
      })
      assert.equal(result.code, 0, result.stderr)
      assert.deepEqual(JSON.parse(result.stdout).counts, { [from]: 0, [to]: 1 })
    }
    async function evaluate() {
      const result = await runCommand(process.execPath, ['fixture.mjs'], { cwd: root })
      assert.equal(result.code, 0, result.stderr)
      return result.stdout.trim()
    }
    const expected = pi ? '6,4,5,7,8' : 'true'
    assert.equal(await evaluate(), expected)
    await replace(correctSnippet, defectSnippet)
    assert.equal(await evaluate(), pi ? '6,4,5,6,7,8' : 'false')
    await replace(defectSnippet, correctSnippet)
    assert.equal(await evaluate(), expected)
  })
}

test('case inspector accepts absolute paths only inside the disposable case under an aliased temp root', async (t) => {
  const sandbox = realpathSync(mkdtempSync(path.join(tmpdir(), 'kk-studio-case-alias-')))
  t.after(() => rmSync(sandbox, { recursive: true, force: true }))
  const alias = path.join(sandbox, 'alias')
  mkdirSync(path.join(sandbox, 'real'))
  symlinkSync('real', alias, 'dir')
  const base = realpathSync(mkdtempSync(path.join(alias, 'kk-studio-reliability-case-')))
  const root = path.join(base, 'case')
  const outsideRoot = path.join(base, 'outside')
  try {
    mkdirSync(root)
    mkdirSync(outsideRoot)
    const file = path.join(root, 'proof.txt')
    writeFileSync(file, 'proof', 'utf8')

    const inside = await inspect(root, file)
    assert.equal(inside.code, 0)
    assert.deepEqual(JSON.parse(inside.stdout), {
      files: [
        {
          path: file,
          exists: true,
          byteLength: 5,
          sha256: 'c1cda26362828b69266512052b97cb3729e3b052e4ade47c0a1e3383defe73c7',
          counts: {},
        },
      ],
    })

    const dotDotNamedFile = path.join(root, '..proof.txt')
    writeFileSync(dotDotNamedFile, 'proof', 'utf8')
    assert.equal((await inspect(root, dotDotNamedFile)).code, 0)

    const outside = await inspect(root, path.join(root, '..', 'outside.txt'))
    assert.notEqual(outside.code, 0)
    assert.match(outside.stderr, /path escapes case root/)

    writeFileSync(path.join(outsideRoot, 'secret.txt'), 'secret', 'utf8')
    symlinkSync(outsideRoot, path.join(root, 'outside-link'), 'dir')
    const symlinkEscape = await inspect(root, path.join(root, 'outside-link', 'secret.txt'))
    assert.notEqual(symlinkEscape.code, 0)
    assert.match(symlinkEscape.stderr, /path escapes case root/)
  } finally {
    rmSync(base, { recursive: true, force: true })
  }
})

test('case commands use the stack project, container UID/GID and disposable directory', async (t) => {
  const bin = realpathSync(mkdtempSync(path.join(tmpdir(), 'reliability-docker-argv-')))
  const originalPath = process.env.PATH
  const originalProject = process.env.RELIABILITY_PROJECT_NAME
  t.after(() => {
    process.env.PATH = originalPath
    if (originalProject === undefined) delete process.env.RELIABILITY_PROJECT_NAME
    else process.env.RELIABILITY_PROJECT_NAME = originalProject
    rmSync(bin, { recursive: true, force: true })
  })
  writeFileSync(path.join(bin, 'docker'), '#!/bin/sh\nprintf "%s\\n" "$@"\n', { mode: 0o755 })
  process.env.PATH = bin
  process.env.RELIABILITY_PROJECT_NAME = 'reliability-synthetic'
  const docker = new DockerCaseHarness({ repoRoot: bin })
  const casePath = '/workspace/cases/fixture'
  const result = await docker.gitStatus({ casePath })
  assert.equal(result.code, 0)
  assert.deepEqual(result.stdout.trim().split('\n'), [
    'compose', '--project-name', 'reliability-synthetic', '--file', path.join(bin, 'deploy/test/compose.yaml'),
    'exec', '--no-TTY', '--user', '10001:10001', '--workdir', casePath, 'daemon', 'git', 'status', '--porcelain',
  ])
})

function inspect(root, requestedPath) {
  return runCommand(
    process.execPath,
    ['--input-type=module', '-e', CASE_NODE_SCRIPT],
    {
      cwd: root,
      input: JSON.stringify({
        op: 'inspect',
        files: [{ path: requestedPath, needles: [] }],
      }),
    },
  )
}
