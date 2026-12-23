/** Every Compose stack runs one pinned MinIO image and shares one bucket bootstrap script. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'deploy/dependencies/minio/init-bucket.sh')
const IMAGE = 'fengwk/minio@sha256:ea0a48a13c701cf2c4397b3a9c0fe9e10ed65b2f58f056bf07e2ce7308123535'
const STACKS = [
  'deploy/local/compose.yaml',
  'deploy/test/compose.yaml',
  'deploy/distributed/compose.yaml',
  'scripts/dev/verify/e2e/stack.compose.yaml',
]
const PASSWORD = 'init-password-value'

test('all stacks share the pinned MinIO image and mount the shared bootstrap script', () => {
  for (const stack of STACKS) {
    const compose = readFileSync(path.join(ROOT, stack), 'utf8')
    // The key line may carry a YAML anchor.
    const service = (name) => compose.match(new RegExp(`^  ${name}:(?: &\\S+)?\\n([\\s\\S]*?)(?=^  \\S|^\\S|(?![\\s\\S]))`, 'm'))?.[1]
    for (const name of ['minio', 'minio-init']) {
      assert.deepEqual([...service(name).matchAll(/^\s+image: (.+)$/gm)].map((m) => m[1]), [IMAGE], `${stack} ${name}`)
      assert.match(service(name), /^    platform: linux\/amd64$/m, `${stack} ${name}`)
    }
    const mount = service('minio-init').match(/^      - (\S+):\/init-bucket\.sh:ro$/m)
    assert.equal(path.resolve(ROOT, path.dirname(stack), mount[1]), SCRIPT, stack)
  }
  assert.ok(readFileSync(path.join(ROOT, 'deploy/dependencies/minio/README.md'), 'utf8').includes(IMAGE))
})

/** Run the script with a fake curl that records its arguments and answers with the given status. */
function runScript({ httpStatus = '200', exit = 0, unset } = {}) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-studio-minio-init-'))
  try {
    const log = path.join(directory, 'argv')
    writeFileSync(
      path.join(directory, 'curl'),
      `#!/bin/sh\nprintf '%s\\n' "$@" > '${log}'\ncat > '${log}.stdin'\nprintf '%s' '${httpStatus}'\nexit ${exit}\n`,
      { mode: 0o755 },
    )
    const env = {
      ...process.env,
      PATH: `${directory}:${process.env.PATH}`,
      MINIO_ROOT_USER: 'init-user',
      MINIO_ROOT_PASSWORD: PASSWORD,
      MINIO_BUCKET: 'init-bucket',
    }
    delete env[unset]
    const result = spawnSync('/bin/sh', [SCRIPT], { env, encoding: 'utf8' })
    const read = (file) => (existsSync(file) ? readFileSync(file, 'utf8') : null)
    return { status: result.status, output: result.stdout + result.stderr, argv: read(log), stdin: read(`${log}.stdin`) }
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}

test('a created or already existing bucket succeeds and any other outcome fails', () => {
  for (const [options, ok] of [
    [{ httpStatus: '200' }, true],
    [{ httpStatus: '409' }, true],
    [{ httpStatus: '403' }, false],
    [{ httpStatus: '503' }, false],
    [{ httpStatus: '000', exit: 7 }, false],
  ]) {
    assert.equal(runScript(options).status === 0, ok, JSON.stringify(options))
  }
})

test('credentials reach curl through stdin only', () => {
  const run = runScript()
  assert.ok(run.argv.split('\n').includes('http://minio:9000/init-bucket'))
  assert.equal(run.stdin, `user = "init-user:${PASSWORD}"\n`)
  assert.ok(!run.argv.includes(PASSWORD) && !run.output.includes(PASSWORD))
})

test('a missing variable aborts before curl runs', () => {
  for (const name of ['MINIO_ROOT_USER', 'MINIO_ROOT_PASSWORD', 'MINIO_BUCKET']) {
    const run = runScript({ unset: name })
    assert.notEqual(run.status, 0, name)
    assert.ok(run.output.includes(name), name)
    assert.equal(run.argv, null, name)
  }
})
