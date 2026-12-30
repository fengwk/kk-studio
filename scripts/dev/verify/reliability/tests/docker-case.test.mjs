import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { CASE_NODE_SCRIPT, DockerCaseHarness, runCommand } from '../docker-case.mjs'

test('case inspector accepts absolute paths only when they stay inside the disposable case', async () => {
  const base = mkdtempSync(path.join(tmpdir(), 'kk-studio-reliability-case-'))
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
  const bin = mkdtempSync(path.join(tmpdir(), 'reliability-docker-argv-'))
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
