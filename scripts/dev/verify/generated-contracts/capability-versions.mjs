#!/usr/bin/env node
/** Canonical capability digest/version manifest generator and checker. */
import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url))
const DEFAULT_ROOT = resolve(SCRIPT_DIR, '../../../..')
const MANIFEST = 'server/platform/daemon-server/src/main/protocol/capability-versions.json'
const GO_COPY = 'environment/internal/capability/capability-versions.json'
const JAVA_SCHEMAS = 'server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas'
const PROTOCOL = 'server/platform/daemon-server/src/main/protocol'
const PROTOCOL_CODEC = 'server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodec.java'
const AGENT_CONTEXT_OUTPUT_SCHEMA = `${JAVA_SCHEMAS}/agent.context.output.json`
const SCHEMA_IDS = [
  'agent.context', 'fs.edit', 'fs.edit.preview', 'fs.find-files', 'fs.grep', 'fs.read',
  'fs.write', 'fs.write.preview', 'host.directories', 'lsp.goto-definition',
  'lsp.java-decompile', 'lsp.workspace-symbols', 'process.exec',
]
const FEATURE_IDS = ['exec', 'file', 'ide', 'local-agent', 'lsp', 'mcp']
const COMMON_PROTO = 'host.proto'
const HOST_CONFIGURATION_PROTO = 'host_configuration.proto'
const REQUIRED_PROTO_BY_CAPABILITY = {
  exec: ['exec.proto'],
  file: ['file.proto'],
  ide: ['ide.proto'],
  'local-agent': ['local_agent.proto', HOST_CONFIGURATION_PROTO],
  lsp: ['lsp.proto', HOST_CONFIGURATION_PROTO],
  mcp: ['mcp.proto', HOST_CONFIGURATION_PROTO],
}

function fail(message) {
  console.error(`ERROR: ${message}`)
  process.exitCode = 1
}

function sourcesFor(root, capability) {
  const files = new Set()
  if (SCHEMA_IDS.includes(capability)) {
    files.add(`${JAVA_SCHEMAS}/${capability}.schema.json`)
  }
  if (capability === 'agent.context') {
    files.add(AGENT_CONTEXT_OUTPUT_SCHEMA)
  }
  for (const proto of [COMMON_PROTO, ...(REQUIRED_PROTO_BY_CAPABILITY[capability] ?? [])]) {
    const relative = `${PROTOCOL}/${proto}`
    if (!existsSync(join(root, relative))) {
      throw new Error(`capability ${capability} requires protocol source ${relative}`)
    }
    files.add(relative)
  }
  return [...files].sort()
}

function digest(root, relative) {
  const bytes = readFileSync(join(root, relative))
  return createHash('sha256').update(bytes).digest('hex')
}

function protocolVersion(root, ref) {
  let source
  try {
    source = ref
      ? execFileSync('git', ['show', `${ref}:${PROTOCOL_CODEC}`], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] })
      : (existsSync(join(root, PROTOCOL_CODEC)) ? readFileSync(join(root, PROTOCOL_CODEC), 'utf8') : '')
  } catch {
    return null
  }
  const match = source.match(/PROTOCOL_VERSION\s*=\s*(\d+)/u)
  return match ? Number(match[1]) : null
}

function parseArgs(args) {
  let root = DEFAULT_ROOT
  let mode = ''
  let baselineRef = process.env.CAPABILITY_VERSION_BASE_REF ?? ''
  for (let i = 0; i < args.length; i += 1) {
    if (args[i] === '--root') {
      root = resolve(args[++i] ?? '')
    } else if (args[i] === '--write' || args[i] === '--check') {
      if (mode) throw new Error('choose exactly one of --write or --check')
      mode = args[i].slice(2)
    } else if (args[i] === '--baseline-ref') {
      baselineRef = args[++i] ?? ''
      if (!baselineRef) throw new Error('--baseline-ref requires a Git ref')
    } else {
      throw new Error(`unknown argument: ${args[i]}`)
    }
  }
  if (!mode) throw new Error('specify --write or --check')
  if (mode === 'check' && !baselineRef) {
    throw new Error('check requires --baseline-ref or CAPABILITY_VERSION_BASE_REF; the baseline must be an explicit commit/ref')
  }
  return { root, mode, baselineRef }
}

function main() {
  const { root, mode, baselineRef } = parseArgs(process.argv.slice(2))
  const manifestPath = join(root, MANIFEST)
  const goCopyPath = join(root, GO_COPY)
  const readJson = (path, label) => {
    if (!existsSync(path)) return null
    try {
      return JSON.parse(readFileSync(path, 'utf8'))
    } catch (error) {
      throw new Error(`cannot read ${label}: ${error.message}`)
    }
  }
  const candidate = readJson(manifestPath, `canonical manifest ${MANIFEST}`)
  if (candidate !== null && (typeof candidate !== 'object' || Array.isArray(candidate))) {
    throw new Error(`canonical manifest ${MANIFEST} must be a top-level object`)
  }
  let baseline
  if (baselineRef) {
    try {
      execFileSync('git', ['rev-parse', '--verify', `${baselineRef}^{commit}`], { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] })
    } catch {
      throw new Error(`invalid explicit capability baseline ref ${baselineRef}; provide an available commit/ref`)
    }
    let baselineHasManifest = true
    try {
      execFileSync('git', ['cat-file', '-e', `${baselineRef}:${MANIFEST}`], { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] })
    } catch (error) {
      if (error.status === 128) {
        baselineHasManifest = false
      } else {
        throw new Error(`cannot inspect capability manifest at baseline ref ${baselineRef}: ${error.message}`)
      }
    }
    if (baselineHasManifest) {
      try {
        baseline = JSON.parse(execFileSync('git', ['show', `${baselineRef}:${MANIFEST}`], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }))
      } catch (error) {
        throw new Error(`cannot read capability manifest from explicit baseline ref ${baselineRef}: ${error.message}`)
      }
    } else {
      baseline = {}
    }
  } else {
    baseline = readJson(goCopyPath, `previous Go copy ${GO_COPY}`) ?? candidate ?? {}
  }
  if (!baseline || typeof baseline !== 'object' || Array.isArray(baseline)) {
    throw new Error('capability version baseline must be a top-level object')
  }
  if (baselineRef) {
    const currentProtocol = protocolVersion(root, null)
    const baselineProtocol = protocolVersion(root, baselineRef)
    if (currentProtocol !== null && baselineProtocol !== null && currentProtocol < baselineProtocol) {
      baseline = {}
    }
  }
  const names = [...new Set([...SCHEMA_IDS, ...FEATURE_IDS])].sort()
  const next = {}
  for (const name of names) {
    const files = sourcesFor(root, name)
    if (files.length === 0) {
      throw new Error(`capability ${name} has no digest sources; register its schema or protocol source`)
    }
    const fileDigests = Object.fromEntries(files.map((file) => [file, digest(root, file)]))
    const proposed = candidate?.[name]
    const hasOld = Object.hasOwn(baseline, name)
    const old = baseline[name]
    if (hasOld && (!old || typeof old !== 'object' || Array.isArray(old) || !Number.isInteger(old.version) || old.version < 1 || !old.files || typeof old.files !== 'object' || Array.isArray(old.files))) {
      throw new Error(`invalid baseline version entry for capability ${name}`)
    }
    const version = proposed?.version ?? old?.version ?? 1
    if (!Number.isInteger(version) || version < 1 || version > 0x7fffffff) {
      throw new Error(`capability ${name} version must be a positive signed 32-bit integer`)
    }
    const changed = hasOld && JSON.stringify(old.files) !== JSON.stringify(fileDigests)
    if (changed && version <= old.version) {
      throw new Error(`capability ${name} digest changed without a version bump (still ${old.version}); increment its version in ${MANIFEST}, then rerun write.sh`)
    }
    if (hasOld && version < old.version) {
      throw new Error(`capability ${name} version must not decrease`)
    }
    next[name] = { version, files: fileDigests }
  }
  const serialized = `${JSON.stringify(next, null, 2)}\n`
  if (mode === 'check') {
    if (serialized !== readFileSync(manifestPath, 'utf8')) {
      throw new Error(`capability digest manifest is stale; inspect source changes, bump affected versions in ${MANIFEST}, then run scripts/dev/verify/generated-contracts/write.sh`)
    }
    if (!existsSync(goCopyPath) || readFileSync(goCopyPath, 'utf8') !== serialized) {
      throw new Error(`${GO_COPY} is stale; run scripts/dev/verify/generated-contracts/write.sh`)
    }
    console.log('capability versions and Go copy match their sources')
    return
  }
  mkdirSync(dirname(manifestPath), { recursive: true })
  mkdirSync(dirname(goCopyPath), { recursive: true })
  writeFileSync(manifestPath, serialized)
  writeFileSync(goCopyPath, serialized)
  console.log(`updated ${MANIFEST} and ${GO_COPY}`)
}

try {
  main()
} catch (error) {
  fail(error.message)
}
