import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { execFileSync, spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const SCRIPT = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/generated-contracts/capability-versions.mjs')
const MANIFEST = 'server/platform/daemon-server/src/main/protocol/capability-versions.json'
const GO_COPY = 'environment/internal/capability/capability-versions.json'
const PROTOCOL_DIR = 'server/platform/daemon-server/src/main/protocol'
const SOURCE = `${PROTOCOL_DIR}/file.proto`
const PROTOCOL_CODEC = 'server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodec.java'
const REQUIRED_PROTOS = ['host.proto', 'host_configuration.proto', 'exec.proto', 'file.proto', 'ide.proto', 'local_agent.proto', 'mcp.proto']
const SCHEMA_IDS = [
  'agent.context', 'fs.edit', 'fs.edit.preview', 'fs.find-files', 'fs.grep', 'fs.read',
  'fs.write', 'fs.write.preview', 'host.directories', 'host.workspace', 'process.exec',
]

function writeProtocolVersion(root, version) {
  mkdirSync(path.dirname(path.join(root, PROTOCOL_CODEC)), { recursive: true })
  writeFileSync(path.join(root, PROTOCOL_CODEC), `public final class ControlProtocolCodec {\n  public static final int PROTOCOL_VERSION = ${version};\n}\n`)
}

function fixture(body) {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-capability-versions-'))
  for (const proto of REQUIRED_PROTOS) {
    const source = `${PROTOCOL_DIR}/${proto}`
    mkdirSync(path.dirname(path.join(root, source)), { recursive: true })
    writeFileSync(path.join(root, source), `syntax = "proto3"; // ${proto}\n`)
  }
  for (const id of SCHEMA_IDS) {
    const schema = `server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas/${id}.schema.json`
    mkdirSync(path.dirname(path.join(root, schema)), { recursive: true })
    writeFileSync(path.join(root, schema), `{"title":"${id}"}\n`)
  }
  const outputSchema = 'server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas/agent.context.output.json'
  writeFileSync(path.join(root, outputSchema), '{"title":"agent.context output"}\n')
  writeProtocolVersion(root, 10)
  try {
    body(root)
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

function run(root, mode, baselineRef, useEnvironment = false) {
  const args = [SCRIPT, '--root', root, mode]
  const environment = { ...process.env }
  delete environment.CAPABILITY_VERSION_BASE_REF
  if (baselineRef && useEnvironment) {
    environment.CAPABILITY_VERSION_BASE_REF = baselineRef
  } else if (baselineRef) {
    args.push('--baseline-ref', baselineRef)
  }
  return spawnSync(process.execPath, args, { encoding: 'utf8', env: environment })
}

function refresh(root, baselineRef) {
  const result = run(root, '--write', baselineRef)
  assert.equal(result.status, 0, result.stderr)
}

function commitSnapshot(root, message = 'snapshot') {
  execFileSync('git', ['init', '--quiet'], { cwd: root })
  execFileSync('git', ['config', 'user.email', 'test@example.invalid'], { cwd: root })
  execFileSync('git', ['config', 'user.name', 'Capability Test'], { cwd: root })
  execFileSync('git', ['add', '-A'], { cwd: root })
  execFileSync('git', ['commit', '--quiet', '-m', message], { cwd: root })
  return execFileSync('git', ['rev-parse', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim()
}

test('test intent: official CI supplies a fetched event baseline to the checker', () => {
  const workflow = readFileSync(path.join(REPOSITORY_ROOT, '.github/workflows/docker-publish.yml'), 'utf8')
  assert.ok(workflow.includes('fetch-depth: 0'))
  assert.ok(workflow.includes('git merge-base HEAD "$PR_BASE_SHA"'))
  assert.ok(workflow.includes('baseline=$PUSH_BEFORE'))
  assert.ok(workflow.includes('CAPABILITY_VERSION_BASE_REF: ${{ steps.capability-baseline.outputs.ref }}'))
  assert.ok(workflow.includes('capability-versions.mjs --check'))
})

test('test intent: unchanged refresh passes and check requires an explicit baseline ref', () => {
  fixture((root) => {
    refresh(root)
    const first = readFileSync(path.join(root, MANIFEST), 'utf8')
    refresh(root)
    assert.equal(readFileSync(path.join(root, MANIFEST), 'utf8'), first)
    assert.equal(readFileSync(path.join(root, GO_COPY), 'utf8'), first)
    assert.match(run(root, '--check').stderr, /requires --baseline-ref/)
    assert.match(run(root, '--check', 'missing-ref').stderr, /invalid explicit capability baseline ref missing-ref/)
    const baseline = commitSnapshot(root)
    const check = run(root, '--check', baseline)
    assert.equal(check.status, 0, check.stderr)
    const envCheck = run(root, '--check', baseline, true)
    assert.equal(envCheck.status, 0, envCheck.stderr)
  })
})

test('test intent: a valid base without the new manifest initializes version one', () => {
  fixture((root) => {
    const baseRef = commitSnapshot(root, 'base without manifest')
    refresh(root, baseRef)
    const manifest = JSON.parse(readFileSync(path.join(root, MANIFEST), 'utf8'))
    assert.ok(Object.values(manifest).every((entry) => entry.version === 1))
    execFileSync('git', ['add', '-A'], { cwd: root })
    execFileSync('git', ['commit', '--quiet', '-m', 'candidate with initial manifest'], { cwd: root })
    const check = run(root, '--check', baseRef)
    assert.equal(check.status, 0, check.stderr)
  })
})

test('test intent: capability digests contain owned protocol and schema sources only', () => {
  fixture((root) => {
    refresh(root)
    const manifest = JSON.parse(readFileSync(path.join(root, MANIFEST), 'utf8'))
    const fileSources = Object.keys(manifest.file.files)
    assert.ok(fileSources.includes(`${PROTOCOL_DIR}/host.proto`))
    assert.ok(fileSources.includes(`${PROTOCOL_DIR}/file.proto`))
    assert.ok(fileSources.every((source) => !source.endsWith('/control.proto')))
    assert.ok(fileSources.every((source) => !source.includes('/lsp.')))
    assert.ok(fileSources.every((source) => !source.endsWith('.schema.json')))
    assert.deepEqual(Object.keys(manifest['local-agent'].files), [
      `${PROTOCOL_DIR}/host.proto`, `${PROTOCOL_DIR}/host_configuration.proto`, `${PROTOCOL_DIR}/local_agent.proto`,
    ])
    assert.deepEqual(Object.keys(manifest.lsp.files), [`${PROTOCOL_DIR}/host.proto`])
    for (const capability of ['local-agent', 'mcp', 'process.exec']) {
      assert.ok(Object.hasOwn(manifest[capability].files, `${PROTOCOL_DIR}/host_configuration.proto`))
    }
    for (const capability of Object.keys(manifest).filter((name) => !['local-agent', 'mcp', 'process.exec'].includes(name))) {
      assert.ok(!Object.hasOwn(manifest[capability].files, `${PROTOCOL_DIR}/host_configuration.proto`))
    }
  })
})

test('test intent: edited proto fails refresh until its capability version is bumped', () => {
  fixture((root) => {
    refresh(root)
    writeFileSync(path.join(root, SOURCE), 'syntax = "proto3"; // changed\n')
    const result = run(root, '--write')
    assert.notEqual(result.status, 0)
    assert.match(result.stderr, /digest changed without a version bump/)
    assert.match(result.stderr, /capability file/)
  })
})

test('test intent: committed candidate with edited digest fails against the actual base ref', () => {
  fixture((root) => {
    refresh(root)
    const baseRef = commitSnapshot(root, 'base')
    const changed = 'syntax = "proto3"; // changed\n'
    writeFileSync(path.join(root, SOURCE), changed)
    const manifestPath = path.join(root, MANIFEST)
    const copyPath = path.join(root, GO_COPY)
    const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
    const hash = createHash('sha256').update(changed).digest('hex')
    for (const entry of Object.values(manifest)) {
      if (entry.files[SOURCE]) entry.files[SOURCE] = hash
    }
    const serialized = `${JSON.stringify(manifest, null, 2)}\n`
    writeFileSync(manifestPath, serialized)
    writeFileSync(copyPath, serialized)
    execFileSync('git', ['add', '-A'], { cwd: root })
    execFileSync('git', ['commit', '--quiet', '-m', 'candidate with unbumped digest'], { cwd: root })

    const check = run(root, '--check', baseRef)
    assert.notEqual(check.status, 0)
    assert.match(check.stderr, /digest changed without a version bump/)
    assert.match(check.stderr, /capability file/)
  })
})

test('test intent: bumping affected version allows refresh and check to pass', () => {
  fixture((root) => {
    refresh(root)
    const baseline = commitSnapshot(root)
    writeFileSync(path.join(root, SOURCE), 'syntax = "proto3"; // changed\n')
    const manifestPath = path.join(root, MANIFEST)
    const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
    for (const entry of Object.values(manifest)) {
      if (entry.files[SOURCE]) entry.version += 1
    }
    writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`)
    refresh(root, baseline)
    const check = run(root, '--check', baseline)
    assert.equal(check.status, 0, check.stderr)
    assert.equal(readFileSync(path.join(root, GO_COPY), 'utf8'), readFileSync(manifestPath, 'utf8'))
  })
})

test('test intent: lowering the control protocol keeps capability versions and digests enforced', () => {
  fixture((root) => {
    refresh(root)
    const manifestPath = path.join(root, MANIFEST)
    const copyPath = path.join(root, GO_COPY)
    const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
    for (const entry of Object.values(manifest)) {
      entry.version = 3
    }
    const serialized = `${JSON.stringify(manifest, null, 2)}\n`
    writeFileSync(manifestPath, serialized)
    writeFileSync(copyPath, serialized)
    const baseRef = commitSnapshot(root, 'base with protocol 10')
    writeProtocolVersion(root, 1)
    function expectRejected(reason) {
      for (const mode of ['--write', '--check']) {
        const result = run(root, mode, baseRef)
        assert.notEqual(result.status, 0, mode)
        assert.match(result.stderr, reason, mode)
      }
    }
    manifest.file.version = 1
    writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`)
    expectRejected(/capability file version must not decrease/)

    writeFileSync(manifestPath, serialized)
    writeFileSync(path.join(root, SOURCE), 'syntax = "proto3"; // changed\n')
    expectRejected(/capability file digest changed without a version bump/)

    manifest.file.version = 4
    writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`)
    refresh(root, baseRef)
    const check = run(root, '--check', baseRef)
    assert.equal(check.status, 0, check.stderr)
  })
})

test('test intent: unchanged protocol still rejects version decrease and unbumped digests', () => {
  fixture((root) => {
    refresh(root)
    const manifestPath = path.join(root, MANIFEST)
    const copyPath = path.join(root, GO_COPY)
    const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
    for (const entry of Object.values(manifest)) {
      entry.version = 2
    }
    const serialized = `${JSON.stringify(manifest, null, 2)}\n`
    writeFileSync(manifestPath, serialized)
    writeFileSync(copyPath, serialized)
    const baseRef = commitSnapshot(root, 'base with protocol 10')
    const lowered = JSON.parse(readFileSync(manifestPath, 'utf8'))
    for (const entry of Object.values(lowered)) {
      entry.version = 1
    }
    writeFileSync(manifestPath, `${JSON.stringify(lowered, null, 2)}\n`)
    const decrease = run(root, '--write', baseRef)
    assert.notEqual(decrease.status, 0)
    assert.match(decrease.stderr, /version must not decrease/)
    for (const entry of Object.values(lowered)) {
      entry.version = 2
    }
    writeFileSync(manifestPath, `${JSON.stringify(lowered, null, 2)}\n`)
    writeFileSync(path.join(root, SOURCE), 'syntax = "proto3"; // changed\n')
    const unbumped = run(root, '--check', baseRef)
    assert.notEqual(unbumped.status, 0)
    assert.match(unbumped.stderr, /digest changed without a version bump/)
  })
})

test('test intent: missing known protocol source fails instead of being omitted', () => {
  fixture((root) => {
    refresh(root)
    rmSync(path.join(root, PROTOCOL_DIR, 'ide.proto'))
    const result = run(root, '--write')
    assert.notEqual(result.status, 0)
    assert.match(result.stderr, /requires protocol source .*ide\.proto/)
  })
})
