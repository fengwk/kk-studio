/** Permanent guards for the distributed two-node E2E test base. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'
import { TopologyError, validate } from '../validate-distributed.mjs'

const REPOSITORY_ROOT = repositoryRoot()
const E2E_ROOT = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e')
const PACKAGE_TESTS = path.join(E2E_ROOT, 'tests')
const read = (...parts) => readFileSync(path.join(...parts), 'utf8')
const COMPOSE = read(REPOSITORY_ROOT, 'deploy/distributed/compose.yaml')
const RUN_SCRIPT = read(E2E_ROOT, 'distributed.sh')
const E2E_ENTRY = read(E2E_ROOT, 'run.sh')
const MATRIX_RUNNER = read(E2E_ROOT, 'run-matrix.mjs')

test('test intent: daemon-c waits for its isolated card and ingress prerequisites', () => {
  const daemon = COMPOSE.match(/^  daemon-c:\n([\s\S]*?)(?=^\S)/m)?.[1]
  assert.ok(daemon, 'daemon-c service must exist')
  assert.match(daemon, /depends_on:\n(?:[^\n]*\n)*?      app-a:\n        condition: service_healthy/)
  assert.match(daemon, /      daemon-ingress:\n        condition: service_started/)
})

// --distributed must be an explicit orthogonal capability, off by default.

test('test intent: the e2e entry keeps the single-instance path by default', () => {
  assert.ok(E2E_ENTRY.includes('DISTRIBUTED=false'))
  // The matrix invocation only carries distributed args behind the flag.
  assert.ok(
    E2E_ENTRY.includes(
      'if [ "$DISTRIBUTED" = "true" ]; then\n' +
        '  MATRIX_ARGS+=(--distributed --base-url-b "http://127.0.0.1:$APP_B_PORT")\n' +
        'fi',
    ),
  )
  // Both host startup paths stay behind the single-instance guard.
  const singleStack = E2E_ENTRY.match(/^if \[ "\$DISTRIBUTED" != "true" \]; then\n([\s\S]*?)^fi$/m)?.[1]
  assert.ok(singleStack)
  assert.match(singleStack, /^  trap cleanup_owned_stack EXIT$/m)
  assert.match(singleStack, /START_DAEMON="\$WITH_TOOLS"/)
  assert.match(singleStack, /if \[ "\$REAL" = "true" \] \|\| \[ "\$WITH_UI" = "true" \]; then\n    START_DAEMON=true/)
  const startups = (script) => script.match(/^\s*ensure_stack "\$REBUILD" "\$START_DAEMON".*$/gm) ?? []
  assert.equal(startups(singleStack).length, 2)
  assert.deepEqual(startups(E2E_ENTRY), startups(singleStack))
})

test('test intent: the matrix runner keeps single-node defaults without --distributed', () => {
  assert.ok(MATRIX_RUNNER.includes("baseUrlB: ''"))
  assert.ok(MATRIX_RUNNER.includes('distributed: false'))
  assert.ok(MATRIX_RUNNER.includes("if (c.requires.has('distributed') && !args.distributed) return false"))
})

test('test intent: partial distributed arguments fail closed', () => {
  for (const argv of ['--distributed', '--base-url-b http://127.0.0.1:18083']) {
    const result = spawnSync(process.execPath, [path.join(E2E_ROOT, 'run-matrix.mjs'), ...argv.split(' ')], {
      cwd: REPOSITORY_ROOT,
      encoding: 'utf8',
    })
    assert.notEqual(result.status, 0, argv)
    assert.ok(result.stderr.includes('requires'), argv)
  }
})

test('distributed startup reuses only images for a clean HEAD and stamps both rebuilt images', (t) => {
  // Run both shell entry points against real Git state and a Docker recorder, stopping before startup.
  const root = mkdtempSync(path.join(tmpdir(), 'e2e-distributed-images-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const source = path.join(root, 'source')
  const dev = path.join(root, 'dev')
  const e2e = path.join(dev, 'verify/e2e')
  for (const dir of [source, path.join(e2e, 'lib'), path.join(dev, 'lib')]) {
    mkdirSync(dir, { recursive: true })
  }
  const git = (...args) => {
    const result = spawnSync('git', ['-C', source, ...args], { encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr)
    return result.stdout.trim()
  }
  git('init', '-q')
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', '-c', 'commit.gpgsign=false',
    'commit', '--allow-empty', '-qm', 'Fixture')
  const revision = git('rev-parse', 'HEAD')
  writeFileSync(path.join(e2e, 'run.sh'), E2E_ENTRY)
  writeFileSync(path.join(e2e, 'distributed.sh'), RUN_SCRIPT, { mode: 0o755 })
  writeFileSync(path.join(e2e, 'lib.sh'), `
REPO_ROOT="$FAKE_SOURCE"
step() { echo "$*"; }
`)
  writeFileSync(path.join(dev, 'lib/repo-root.sh'), 'resolve_repo_root() { REPO_ROOT="$FAKE_SOURCE"; }\n')
  writeFileSync(path.join(dev, 'lib/compose-stack.sh'), `
source "$COMPOSE_STACK_LIB"
stack_require_docker() { echo 'stack invoked'; }
stack_check_local_docker() { :; }
stack_config_quiet() { [[ "\${COMPOSE[2]} \${COMPOSE[3]}" == '-p fixture-distributed' ]]; }
stack_create_tls() { echo 'simulated startup failure' >&2; exit 41; }
`)
  writeFileSync(path.join(e2e, 'lib/studio-auth.sh'), '')
  writeFileSync(path.join(e2e, 'lib/stack-bind.sh'), 'stack_tls_path() { export STACK_TLS_DIR="$FAKE_SOURCE/tls"; }\n')
  writeFileSync(path.join(root, 'docker'), `#!/usr/bin/env bash
set -eu
case "$1 $2" in
  'image inspect')
    case "\${*: -1}" in
      fixture-app|fixture-daemon)
        [[ "$3 $4" == '--format {{with index .Config "Labels"}}{{index . "org.opencontainers.image.revision"}}{{end}}' ]]
        if [[ "\${*: -1}" == fixture-app ]]; then echo "$FAKE_APP_REVISION";
        elif [[ "$FAKE_DAEMON_REVISION" == missing ]]; then exit 1;
        else echo "$FAKE_DAEMON_REVISION"; fi
        ;;
      *) exit 99 ;;
    esac
    ;;
  'build --file')
    shift 3
    [[ "$1" == --label && "$3" == --tag ]]
    echo "build $2 $4"
    exit "$FAKE_BUILD_EXIT"
    ;;
  'ps -aq'|'network ls'|'volume ls') : ;;
  *) exit 99 ;;
esac
`, { mode: 0o755 })

  const run = (daemonRevision = revision, buildExit = 0, prebuilt = false) => spawnSync('bash', [path.join(e2e, 'run.sh'), '--distributed'], {
    encoding: 'utf8',
    env: {
      PATH: `${root}${path.delimiter}${process.env.PATH}`,
      FAKE_SOURCE: source,
      COMPOSE_STACK_LIB: path.join(REPOSITORY_ROOT, 'scripts/dev/lib/compose-stack.sh'),
      FAKE_APP_REVISION: revision,
      FAKE_DAEMON_REVISION: daemonRevision,
      FAKE_BUILD_EXIT: String(buildExit),
      ...(prebuilt ? { DISTRIBUTED_REQUIRE_PREBUILT: '1' } : {}),
      DISTRIBUTED_PROJECT_NAME: 'fixture-distributed',
      DISTRIBUTED_APP_IMAGE: 'fixture-app',
      DISTRIBUTED_DAEMON_IMAGE: 'fixture-daemon',
    },
  })
  const builds = (result) => result.stdout.split('\n').filter((line) => line.startsWith('build '))
  const expectedBuilds = (label) => ['fixture-app', 'fixture-daemon']
    .map((image) => `build org.opencontainers.image.revision=${label} ${image}`)

  const cached = run()
  assert.match(cached.stdout, /Reusing distributed images/)
  assert.match(cached.stderr, /simulated startup failure/)
  assert.equal(cached.status, 41)
  assert.deepEqual(builds(cached), [])

  const prebuilt = run(revision, 0, true)
  assert.equal(prebuilt.status, 41)
  assert.match(prebuilt.stdout, /Reusing distributed images/)
  assert.deepEqual(builds(prebuilt), [])
  function refuse(label, reason) {
    const result = run(label, 0, true)
    assert.equal(result.status, 3)
    assert.match(result.stderr, reason)
    assert.doesNotMatch(result.stdout, /stack invoked/)
    assert.deepEqual(builds(result), [])
  }
  refuse('missing', /fixture-daemon could not be inspected/)
  assert.deepEqual(builds(run('missing')), expectedBuilds(revision))
  for (const staleLabel of ['', 'old-revision']) {
    refuse(staleLabel, /fixture-daemon is not labeled for HEAD/)
    const stale = run(staleLabel)
    assert.match(stale.stdout, /fixture-daemon is not labeled for HEAD/)
    assert.equal(stale.status, 41)
    assert.deepEqual(builds(stale), expectedBuilds(revision))
  }
  const buildFailed = run('old-revision', 37)
  assert.equal(buildFailed.status, 37)
  assert.deepEqual(builds(buildFailed), expectedBuilds(revision).slice(0, 1))

  writeFileSync(path.join(source, 'untracked'), '')
  refuse(revision, /worktree has uncommitted changes/)
  const dirty = run()
  assert.match(dirty.stdout, /worktree has uncommitted changes/)
  assert.equal(dirty.status, 41)
  assert.deepEqual(builds(dirty), expectedBuilds(''))
})

test('test intent: distributed stays a free mock topology and rejects paid or host-stack capabilities', () => {
  assert.ok(
    E2E_ENTRY.includes(
      'for flag in REAL WITH_TOOLS WITH_BRANCH WITH_STORAGE WITH_UI; do',
    ),
  )
  assert.ok(E2E_ENTRY.includes('cannot be combined with'))
})

// The distributed stack must never touch host TEST_MINIMAX_* credentials.

test('test intent: neither the compose file nor the runner references TEST_MINIMAX', () => {
  assert.ok(!COMPOSE.includes('TEST_MINIMAX'))
  assert.ok(!RUN_SCRIPT.includes('TEST_MINIMAX'))
})

test('test intent: container logs entering reports pass the redaction helper', () => {
  assert.ok(MATRIX_RUNNER.includes('maybeCopyDistributedContainerLogs(runDir)'))
  assert.ok(MATRIX_RUNNER.includes('writeReportArtifact(path.join(dest, `distributed-${service}.log`), logs)'))
})

// The static validator plus compose must encode the A/B isolation.

test('test intent: the topology validator is E2E implementation code invoked by verify', () => {
  assert.ok(existsSync(path.join(E2E_ROOT, 'validate-distributed.mjs')))
  assert.ok(RUN_SCRIPT.includes('validate-distributed.mjs'))
})

test('test intent: distributed lifecycle uses shared TLS and binding helpers in the required order', () => {
  assert.ok(RUN_SCRIPT.includes('stack_check_local_docker'))
  assert.ok(RUN_SCRIPT.includes('stack_create_tls'))
  assert.ok(RUN_SCRIPT.includes('cleanup_failed_up'))
  assert.ok(RUN_SCRIPT.includes('stack_bind_environment'))
  assert.ok(RUN_SCRIPT.includes('compose up --detach --no-build app-a app-b daemon-ingress'))
  assert.ok(RUN_SCRIPT.includes('compose up --no-build workspace-init'))
  assert.ok(RUN_SCRIPT.includes('daemon-a https://daemon-ingress:8441'))
  assert.ok(RUN_SCRIPT.includes('daemon-b https://daemon-ingress:8442'))
  assert.ok(RUN_SCRIPT.includes('daemon-c https://daemon-ingress:8443'))
  assert.ok(RUN_SCRIPT.includes('compose up --detach --no-build daemon-a daemon-b daemon-c'))
  assert.ok(RUN_SCRIPT.includes('tls-ca'))
  assert.ok(RUN_SCRIPT.includes('stack_down true'))
})

test('test intent: the project identity and dynamic fault-injection targets are stable', () => {
  assert.ok(COMPOSE.startsWith('name: z0-distributed-stack\n'))
  assert.ok(RUN_SCRIPT.includes('compose ps -q app-a'))
  assert.ok(RUN_SCRIPT.includes('label=com.docker.compose.network=node-a-db'))
  assert.ok(!RUN_SCRIPT.includes('kk-studio-distributed_node-a-db'))
  assert.ok(!RUN_SCRIPT.includes('kk-studio-distributed-app-a-1'))
  assert.ok(RUN_SCRIPT.includes('already disconnected'))
  assert.ok(RUN_SCRIPT.includes('already connected'))
})

test('test intent: apps share the database and storage and use separate internal TLS listeners', () => {
  assert.ok(COMPOSE.includes('KK_STUDIO_DB_URL: jdbc:postgresql://postgres:5432/kk_studio_distributed'))
  assert.ok(COMPOSE.includes('KK_STUDIO_STORAGE_S3_BUCKET: kk-studio-distributed'))
  assert.ok(COMPOSE.includes('"https://daemon-ingress:8444"'))
  assert.ok(COMPOSE.includes('"https://daemon-ingress:8445"'))
  assert.ok(COMPOSE.includes('127.0.0.1:${DISTRIBUTED_HTTPS_A_PORT:-18482}:8446'))
  assert.ok(COMPOSE.includes('127.0.0.1:${DISTRIBUTED_HTTPS_B_PORT:-18483}:8447'))
  assert.ok(COMPOSE.includes('JAVA_TOOL_OPTIONS: -Djavax.net.ssl.trustStore=/tls/truststore.p12'))
  assert.ok(!COMPOSE.includes('app-b-db'))
})

test('distributed TLS binds require an explicit directory and never create missing sources', (t) => {
  const root = mkdtempSync(path.join(tmpdir(), 'distributed-tls-config-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const env = {
    PATH: process.env.PATH,
    HOME: root,
    DOCKER_CONFIG: root,
    DOCKER_HOST: `unix://${root}/unused.sock`,
  }
  if (spawnSync('docker', ['compose', 'version'], { env }).status !== 0) {
    return t.skip('docker compose is not available')
  }
  const args = ['compose', '--env-file', '/dev/null', '-f',
    path.join(REPOSITORY_ROOT, 'deploy/distributed/compose.yaml'), 'config', '--format', 'json']
  const config = (vars) => spawnSync('docker', args, { env: { ...env, ...vars }, encoding: 'utf8' })
  for (const vars of [{}, { STACK_TLS_DIR: '' }]) {
    const missing = config(vars)
    assert.notEqual(missing.status, 0)
    assert.match(missing.stderr, /required variable STACK_TLS_DIR/)
  }
  const tlsDir = path.join(root, 'tls')
  const configured = config({ STACK_TLS_DIR: tlsDir })
  assert.equal(configured.status, 0, configured.stderr)
  const { services } = JSON.parse(configured.stdout)
  for (const [service, files] of Object.entries({
    'app-a': ['truststore.p12'], 'app-b': ['truststore.p12'],
    'daemon-a': ['ca.crt'], 'daemon-b': ['ca.crt'], 'daemon-c': ['ca.crt'],
    'daemon-ingress': ['server.crt', 'server.key'],
  })) {
    const mounts = services[service].volumes.filter(({ target }) => target.startsWith('/tls/'))
    assert.deepEqual(mounts, files.map((file) => ({
      type: 'bind', source: path.join(tlsDir, file), target: `/tls/${file}`, read_only: true,
      bind: { create_host_path: false },
    })), service)
  }
})

test('test intent: each daemon has only its private workspace and configured CA trust', () => {
  for (const suffix of ['a', 'b', 'c']) {
    assert.ok(COMPOSE.includes(`daemon-workspace-${suffix}:/workspace`))
  }
  assert.ok(COMPOSE.includes('chmod 700 /workspace-a/.kk-studio /workspace-b/.kk-studio /workspace-c/.kk-studio'))
  assert.ok(COMPOSE.includes('${DISTRIBUTED_DAEMON_UID:-10001}:${DISTRIBUTED_DAEMON_GID:-10001}'))
  assert.equal(COMPOSE.match(/SSL_CERT_DIR: \/tls\n/g)?.length, 3)
  assert.ok(!COMPOSE.includes('/workspace/.kk-studio/environments'))
})

test('test intent: distributed L5 cases are registered in the matrix', () => {
  const casesFile = path.join(E2E_ROOT, 'cases/distributed.mjs')
  assert.ok(existsSync(casesFile))
  const content = readFileSync(casesFile, 'utf8')
  for (const id of [
    'distributed.shared_state',
    'distributed.lease_routing',
    'distributed.db_loss_fail_closed',
    'distributed.graceful_drain_handover',
    'distributed.crash_failover',
    'distributed.daemon_restart_unknown',
  ]) {
    const idOffset = content.indexOf(id)
    assert.ok(idOffset >= 0, id)
    const start = content.lastIndexOf('registerCase({', idOffset)
    const end = content.indexOf('\n})', start)
    assert.ok(start >= 0 && end > idOffset, `${id} must be a registered matrix case`)
    const registration = content.slice(start, end)
    assert.ok(registration.includes("level: 'L5'"), `${id} must require L5`)
    assert.ok(registration.includes("requires: ['distributed']"), `${id} must require distributed`)
  }
})

test('test intent: restart UNKNOWN case crashes only after the exact remote fact is unconfirmed', () => {
  const casesFile = path.join(E2E_ROOT, 'cases/distributed.mjs')
  const content = readFileSync(casesFile, 'utf8')
  const start = content.indexOf("id: 'distributed.daemon_restart_unknown'")
  const end = content.indexOf('\n})', start)
  const registration = content.slice(start, end)
  const fault = registration.indexOf("ctx.runDistributedCommand('crash-restart-daemon-c')")
  assert.ok(fault > 0)
  const precondition = registration.slice(0, fault)
  assert.match(precondition, /readDistributedRemoteAttempts\(threadId, tool.id\)/)
  assert.match(precondition, /remote\?\.status === 'UNCONFIRMED'/)
  assert.match(precondition, /exit.kind === 'REMOTE' && exit.executionId === remote.executionId/)
  assert.match(precondition, /assert\(remoteExecutionId,/)
  assert.ok(registration.includes("e.kind === 'REMOTE' && e.executionId === remoteExecutionId"))
  assert.match(RUN_SCRIPT, /compose kill -s SIGKILL daemon-c\s+compose start daemon-c/)
})

test('test intent: every distributed daemon has a named environment and the image user', () => {
  for (const suffix of ['A', 'B', 'C']) {
    assert.ok(COMPOSE.includes(`DISTRIBUTED_ENV_${suffix}_NAME:-distributed-${suffix.toLowerCase()}`))
  }
  assert.ok(COMPOSE.includes('${DISTRIBUTED_DAEMON_UID:-10001}:${DISTRIBUTED_DAEMON_GID:-10001}'))
})

test('test intent: the distributed node:test file lives where CI Node discovery looks for it', () => {
  // CI runs `node --test <capability>/tests/*.test.mjs`; the distributed contract must match.
  assert.ok(existsSync(path.join(PACKAGE_TESTS, 'distributed.test.mjs')))
  assert.deepEqual(
    readdirSync(PACKAGE_TESTS)
      .filter((name) => /^distributed.*\.test\.mjs$/.test(name))
      .sort(),
    ['distributed-artifacts.test.mjs', 'distributed.test.mjs'],
  )
})

// validate() has no container dependency, so its negative paths run here without Docker.

function topology(overrides = {}) {
  const service = (networks, extra = {}) => ({
    networks: Object.fromEntries(networks.map((network) => [network, {}])),
    ...extra,
  })
  const appEnvironment = (port) => ({
    KK_STUDIO_DB_URL: 'jdbc:postgresql://postgres:5432/kk_studio_distributed',
    KK_STUDIO_STORAGE_S3_BUCKET: 'kk-studio-distributed',
    JAVA_TOOL_OPTIONS: '-Djavax.net.ssl.trustStore=/tls/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit',
    SPRING_APPLICATION_JSON: JSON.stringify({ 'kk-studio': { cluster: { 'internal-url': `https://daemon-ingress:${port}`, secret: 'distributed-cluster-test-only' } } }),
  })
  const port = (published, target) => ({ ports: [{ published, target, host_ip: '127.0.0.1' }] })
  return {
    networks: Object.fromEntries(
      ['node-a-db', 'node-b-db', 'daemon-a', 'daemon-b', 'daemon-c', 'app-ingress-a', 'app-ingress-b', 'minio-ingress'].map((name) => [name, {}]),
    ),
    services: {
      postgres: service(['node-a-db', 'node-b-db'], port(15433, 5432)),
      minio: service(['node-a-db', 'node-b-db', 'minio-ingress'], port(19001, 9000)),
      'http-mock': service(['node-a-db', 'node-b-db'], port(18090, 8080)),
      'minio-init': service(['node-a-db']),
      'workspace-init': service(['daemon-a']),
      'app-a': service(['node-a-db', 'daemon-a', 'app-ingress-a'], { ...port(18082, 8080), environment: appEnvironment(8444) }),
      'app-b': service(['node-b-db', 'daemon-b', 'app-ingress-b'], { ...port(18083, 8080), environment: appEnvironment(8445) }),
      'daemon-a': service(['daemon-a'], { volumes: [{ type: 'bind', target: '/tls/ca.crt', read_only: true }, { type: 'volume', source: 'daemon-workspace-a', target: '/workspace' }, { type: 'bind', source: path.join(REPOSITORY_ROOT, 'deploy/distributed/z0-cli-env-exec.sh'), target: '/test/z0-cli-env-exec.sh', read_only: true }] }),
      'daemon-b': service(['daemon-b'], { volumes: [{ type: 'bind', target: '/tls/ca.crt', read_only: true }, { type: 'volume', source: 'daemon-workspace-b', target: '/workspace' }] }),
      'daemon-ingress': service(['app-ingress-a', 'app-ingress-b', 'daemon-a', 'daemon-b', 'daemon-c'], { ports: [{ published: 18482, target: 8446, host_ip: '127.0.0.1' }, { published: 18483, target: 8447, host_ip: '127.0.0.1' }], volumes: [{ type: 'bind', target: '/tls/server.crt', read_only: true }, { type: 'bind', target: '/tls/server.key', read_only: true }] }),
      'daemon-c': service(['daemon-c'], { volumes: [{ type: 'bind', target: '/tls/ca.crt', read_only: true }, { type: 'volume', source: 'daemon-workspace-c', target: '/workspace' }] }),
      ...overrides,
    },
  }
}

test('test intent: a compliant topology passes validation', () => {
  validate(topology())
})

test('topology checks custom Compose publications against their exact targets', () => {
  const env = { DISTRIBUTED_APP_A_PORT: '28082', DISTRIBUTED_APP_B_PORT: '28083',
    DISTRIBUTED_HTTPS_A_PORT: '28482', DISTRIBUTED_HTTPS_B_PORT: '28483' }
  const config = topology()
  config.services['app-a'].ports[0].published = '28082'
  config.services['app-b'].ports[0].published = '28083'
  const ingress = config.services['daemon-ingress'].ports
  ingress[0].published = '28482'
  ingress[1].published = '28483'
  validate(config, env)
  assert.throws(() => validate(config, { ...env, DISTRIBUTED_APP_A_PORT: '28084' }), /app-a host ports/)
  ingress.push({ ...ingress[0] })
  assert.throws(() => validate(config, env), /daemon-ingress host ports/)
  ingress.pop()
  ingress[0].target = 8447
  assert.throws(() => validate(config, env), /daemon-ingress host ports/)
})

test('topology rejects an incorrect container port with default host ports', () => {
  const config = topology()
  config.services['app-a'].ports[0].target = 8081
  assert.throws(() => validate(config), /app-a host ports/)
})

test('test intent: an app joining the other node network is rejected', () => {
  const config = topology()
  config.services['app-b'].networks['node-a-db'] = {}
  assert.throws(() => validate(config), TopologyError)
})

test('test intent: daemon-a accepts only the exact read-only CLI test bind mount', () => {
  const config = topology()
  const cliMount = config.services['daemon-a'].volumes[2]
  validate(config)

  for (const override of [
    { source: '/tmp/other.sh' },
    { target: '/test/other.sh' },
    { read_only: false },
  ]) {
    const invalid = topology()
    Object.assign(invalid.services['daemon-a'].volumes[2], override)
    assert.throws(() => validate(invalid), /daemon-a has an invalid/)
  }

  const extraMount = topology()
  extraMount.services['daemon-a'].volumes.push({ type: 'bind', source: cliMount.source, target: '/unexpected', read_only: true })
  assert.throws(() => validate(extraMount), /daemon-a has an invalid/)
})

test('MinIO ingress must publish only to loopback and cannot be internal', () => {
  const internal = topology()
  internal.networks['minio-ingress'].internal = true
  assert.throws(() => validate(internal), /MinIO requires non-internal ingress/)
  const exposed = topology()
  exposed.services.minio.ports[0].host_ip = '0.0.0.0'
  assert.throws(() => validate(exposed), /loopback-only/)
})

test('test intent: an unexpected host port is rejected', () => {
  const config = topology()
  config.services['daemon-a'].ports = [{ published: 9999 }]
  assert.throws(() => validate(config), /daemon-a host ports/)
})
