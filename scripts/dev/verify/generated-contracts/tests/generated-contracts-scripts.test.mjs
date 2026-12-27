/**
 * 独立 write/check 入口的契约回归：不得真正调用 Maven 或 protoc，只用 PATH 上的 stub 记录实际命令。
 * Go 生成物的真实一致性由 environment/scripts/check-generated.sh 检查，golden round-trip 由 Go 测试覆盖。
 *
 * 这两个脚本是前端 HTTP 契约与 Go 协议生成的开发者入口；其失败路径与参数属于 CI 门禁本身。
 */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import {
  accessSync,
  chmodSync,
  constants,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const CAPABILITY_DIR = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/generated-contracts')
const CHECK_SCRIPT = path.join(CAPABILITY_DIR, 'check.sh')
const WRITE_SCRIPT = path.join(CAPABILITY_DIR, 'write.sh')
const CONTROL_PROTO_SCRIPT = path.join(CAPABILITY_DIR, 'control-proto.sh')
const ARTIFACT_TEST = '-Dtest=TsContractArtifactTest'
const UPDATE_PROPERTY = '-Dkkstudio.contract.generation.update=true'
const COMMITTED_PROTOCOL_DIR = path.join(REPOSITORY_ROOT, 'environment/internal/protocol')
const COMMITTED_TYPESCRIPT_DIR = path.join(REPOSITORY_ROOT, 'client/web/src/shared/api/generated')
const REGISTER_GOLDENS = path.join(
  REPOSITORY_ROOT,
  'server/platform/daemon-server/src/main/protocol/golden/register',
)

/** Write an executable stub script into `dir`. */
function writeStub(dir, name, body) {
  const stub = path.join(dir, name)
  writeFileSync(stub, body)
  chmodSync(stub, statSync(stub).mode | 0o111)
}

/**
 * Run `body({ log, environment })` with stub `mvn` and `protoc` executables that record their arguments.
 * HOME points at the stub directory so no Maven-resolved protoc is picked up.
 */
function withStubMaven(body) {
  const stubDir = mkdtempSync(path.join(tmpdir(), 'kk-studio-contracts-'))
  try {
    const isolatedRoot = path.join(stubDir, 'repository')
    mkdirSync(isolatedRoot)
    for (const entry of readdirSync(REPOSITORY_ROOT, { withFileTypes: true })) {
      if (['.git', '.workspace', 'client'].includes(entry.name)) {
        continue
      }
      symlinkSync(
        path.join(REPOSITORY_ROOT, entry.name),
        path.join(isolatedRoot, entry.name),
        entry.isDirectory() ? 'dir' : 'file',
      )
    }
    const isolatedFrontend = path.join(isolatedRoot, 'client/web')
    const pluginDir = path.join(isolatedFrontend, 'node_modules/.bin')
    mkdirSync(pluginDir, { recursive: true })
    mkdirSync(path.join(isolatedFrontend, 'src/shared/api'), { recursive: true })
    symlinkSync(
      COMMITTED_TYPESCRIPT_DIR,
      path.join(isolatedFrontend, 'src/shared/api/generated'),
      'dir',
    )
    const log = path.join(stubDir, 'mvn.log')
    writeStub(
      stubDir,
      'mvn',
      '#!/usr/bin/env bash\n{\n  printf "MAVEN JAVA_HOME=%s\\n" "${JAVA_HOME:-}"\n  printf "MAVEN ARGS=%s\\n" "$*"\n} >> "${KK_STUDIO_GENERATED_CONTRACTS_LOG:?}"\n',
    )
    // Model the required frontend tool explicitly in the isolated repository; never reuse local node_modules.
    writeStub(pluginDir, 'protoc-gen-es', '#!/usr/bin/env bash\nexit 0\n')
    writeStub(
      stubDir,
      'node',
      [
        '#!/usr/bin/env bash',
        'if [[ "${1:-}" == *capability-versions.mjs ]]; then',
        '  printf "CAPABILITY VERSIONS ARGS=%s\\n" "$*" >> "${KK_STUDIO_GENERATED_CONTRACTS_LOG:?}"',
        '  exit 0',
        'fi',
        `exec ${JSON.stringify(process.execPath)} "$@"`,
        '',
      ].join('\n'),
    )
    // The protoc stub copies committed Go and TypeScript protocol outputs for generated checks.
    writeStub(
      stubDir,
      'protoc',
      [
        '#!/usr/bin/env bash',
        'printf "PROTOC ARGS=%s\\n" "$*" >> "${KK_STUDIO_GENERATED_CONTRACTS_LOG:?}"',
        `goldens=${JSON.stringify(REGISTER_GOLDENS)}`,
        'for arg in "$@"; do case "$arg" in',
        '  --encode=kkstudio.environment.control.Register) cat "$goldens/register.bin"; exit ;;',
        '  --encode=kkstudio.environment.control.RegisterAck) cat "$goldens/register-ack.bin"; exit ;;',
        '  --encode=kkstudio.environment.control.*)',
        '    kind="${arg##*.}"',
        '    input="$(mktemp "$HOME/local-turn.XXXXXX")"',
        '    cat > "$input"',
        '    for fixture in "$goldens/../environment-config.textproto" "$goldens/../local-turn/$kind".*.textproto; do',
        '      if cmp -s "$input" "$fixture"; then cat "${fixture%.textproto}.bin"; exit; fi',
        '    done',
        '    exit 1 ;;',
        '  --go_out=*) out="${arg#--go_out=}" ;;',
        '  --es_out=*) es_out="${arg#--es_out=}" ;;',
        'esac; done',
        'if [ -n "${out:-}" ]; then',
        `  committed=${JSON.stringify(COMMITTED_PROTOCOL_DIR)}`,
        '  mkdir -p "$out/internal/protocol"',
        '  for source in "$committed"/*.pb.go; do',
        '    target="$out/internal/protocol/${source##*/}"',
        '    [ "$source" -ef "$target" ] || cp "$source" "$target"',
        '  done',
        'fi',
        'if [ -n "${es_out:-}" ]; then',
        `  committed=${JSON.stringify(COMMITTED_TYPESCRIPT_DIR)}`,
        '  mkdir -p "$es_out"',
        '  cp "$committed"/*_pb.ts "$es_out/"',
        'fi',
        '',
      ].join('\n'),
    )
    const environment = {
      ...process.env,
      PATH: `${stubDir}${path.delimiter}${process.env.PATH}`,
      HOME: stubDir,
      JAVA_HOME_21: '/stub/jdk21',
      KK_STUDIO_GENERATED_CONTRACTS_LOG: log,
      KK_STUDIO_REPO_ROOT: isolatedRoot,
    }
    delete environment.JAVA_HOME
    return body({ log, environment })
  } finally {
    rmSync(stubDir, { recursive: true, force: true })
  }
}

const run = (script, environment) => spawnSync(script, { env: environment, encoding: 'utf8' })

test('test intent: the entry scripts exist and are executable', () => {
  for (const script of [CHECK_SCRIPT, WRITE_SCRIPT]) {
    assert.ok(existsSync(script), `${script} must exist`)
    accessSync(script, constants.X_OK)
  }
})

test('test intent: control protocol generation still requires its frontend plugin', () => {
  withStubMaven(({ environment }) => {
    const plugin = path.join(
      environment.KK_STUDIO_REPO_ROOT,
      'client/web/node_modules/.bin/protoc-gen-es',
    )
    assert.notEqual(environment.KK_STUDIO_REPO_ROOT, REPOSITORY_ROOT)
    rmSync(plugin)

    const result = run(CONTROL_PROTO_SCRIPT, environment)
    assert.notEqual(result.status, 0)
    assert.ok(result.stderr.includes('install frontend dependencies'), result.stderr)
  })
})

test('test intent: check runs the targeted read-only reactor test', () => {
  withStubMaven(({ log, environment }) => {
    const result = run(CHECK_SCRIPT, environment)
    assert.equal(result.status, 0, result.stderr)
    const logged = readFileSync(log, 'utf8')
    assert.ok(logged.includes('MAVEN JAVA_HOME=/stub/jdk21'))
    assert.ok(logged.includes('PROTOC ARGS=') && logged.includes('--go_out='), 'check must compare the Go protocol')
    assert.ok(logged.includes('CAPABILITY VERSIONS ARGS=') && logged.includes('--check'))
    assert.ok(logged.includes('-pl web -am'))
    assert.ok(logged.includes(ARTIFACT_TEST))
    assert.ok(!logged.includes('control_pb.ts'))
    assert.ok(logged.trimEnd().endsWith('test'), logged)
    assert.ok(!logged.includes(UPDATE_PROPERTY), 'check must never rewrite the artifact')
  })
})

test('test intent: write enables the explicit update property', () => {
  withStubMaven(({ log, environment }) => {
    const result = run(WRITE_SCRIPT, environment)
    assert.equal(result.status, 0, result.stderr)
    const logged = readFileSync(log, 'utf8')
    assert.ok(logged.includes(ARTIFACT_TEST))
    assert.ok(logged.includes('CAPABILITY VERSIONS ARGS=') && logged.includes('--write'))
    assert.ok(logged.includes(UPDATE_PROPERTY))
    assert.ok(!logged.includes('control_pb.ts'))
  })
})

test('test intent: a missing JDK 21 fails before invoking Maven', () => {
  withStubMaven(({ log, environment }) => {
    const bare = { ...environment }
    delete bare.JAVA_HOME_21
    delete bare.JAVA_HOME
    for (const script of [CHECK_SCRIPT, WRITE_SCRIPT]) {
      const result = run(script, bare)
      assert.notEqual(result.status, 0, script)
      assert.ok(result.stderr.includes('JAVA_HOME_21'), script)
      assert.ok(!existsSync(log), 'maven must not run without a JDK 21')
    }
  })
})
