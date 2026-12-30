import assert from 'node:assert/strict'
import {
  chmodSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import test from 'node:test'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'

const SCRIPT = path.join(REPO_ROOT, 'scripts/dev/verify/performance/run.sh')

const LOOPBACK_CASES = [
  {
    name: 'HTTP IPv4 loopback',
    proxy: 'http://127.0.0.1:45678',
    variable: 'OFFLINE_TEST_BUILD_HTTP_PROXY',
  },
  {
    name: 'HTTPS localhost',
    proxy: 'https://localhost:45679',
    variable: 'OFFLINE_TEST_BUILD_HTTPS_PROXY',
  },
  {
    name: 'HTTP IPv6 loopback',
    proxy: 'http://[::1]:45680',
    variable: 'OFFLINE_TEST_BUILD_HTTP_PROXY',
  },
]

for (const { name, proxy, variable } of LOOPBACK_CASES) {
  test(`loopback ${name} selects host build network`, () => {
    const run = runEntrypoint({ [variable]: proxy })
    assert.equal(run.result.status, 0, run.result.stderr)
    assert.equal(readBuildNetwork(run.dockerLog), 'host')
    assert.match(run.dockerLog, /compose .*down --volumes --remove-orphans/)
    assert.equal(`${run.result.stdout}\n${run.result.stderr}`.includes(proxy), false)
  })
}

test('an explicit build network overrides loopback proxy detection', () => {
  const proxy = 'http://127.0.0.1:45681'
  const run = runEntrypoint({
    OFFLINE_TEST_BUILD_HTTP_PROXY: proxy,
    OFFLINE_TEST_BUILD_NETWORK: 'default',
  })

  assert.equal(run.result.status, 0, run.result.stderr)
  assert.equal(readBuildNetwork(run.dockerLog), 'default')
  assert.doesNotMatch(`${run.result.stdout}\n${run.result.stderr}`, /45681/)
})

test('a non-loopback proxy keeps the default build network', () => {
  const proxy = 'http://proxy.example.test:45682'
  const run = runEntrypoint({ OFFLINE_TEST_BUILD_HTTP_PROXY: proxy })

  assert.equal(run.result.status, 0, run.result.stderr)
  assert.equal(readBuildNetwork(run.dockerLog), 'default')
  assert.doesNotMatch(`${run.result.stdout}\n${run.result.stderr}`, /45682/)
})

test('performance rejects existing or unverifiable projects before build, diagnostics and cleanup', () => {
  for (const [env, args, project, error] of [
    [{ OCCUPIED: 'ps' }, [], 'kk-studio-offline-test', /already has resources/],
    [{ OFFLINE_TEST_PROJECT_NAME: 'qa-perf', OCCUPIED: 'volume' }, ['--skip-build'], 'qa-perf', /already has resources/],
    [{ OFFLINE_TEST_PROJECT_NAME: 'qa-perf', FAIL_QUERY: 'network' }, [], 'qa-perf', /cannot check Compose project networks/],
  ]) {
    const { result, dockerLog } = runEntrypoint(env, args)
    assert.equal(result.status, 2)
    assert.match(result.stderr, error)
    assert.doesNotMatch(result.stdout + result.stderr, /private-|Cleaning|diagnostics/)
    assert.deepEqual(dockerLog.trim().split('\n'), [
      'compose version',
      ...['ps -aq', 'volume ls -q', 'network ls -q'].map((cmd) => `${cmd} --filter label=com.docker.compose.project=${project}`),
    ])
  }
})

test('performance rejects a project claimed during build without starting or cleaning it', () => {
  const { result, dockerLog } = runEntrypoint({ CLAIM_DURING_BUILD: '1' })
  assert.equal(result.status, 2)
  assert.match(result.stderr, /already has resources/)
  assert.match(dockerLog, /build-network=.*\nps -aq /)
  assert.doesNotMatch(dockerLog, /compose .* (up|logs|down) /)
})

test('performance --skip-build cleans only its selected project after success or runner failure', () => {
  for (const status of [0, 1]) {
    const { result, dockerLog } = runEntrypoint({
      OFFLINE_TEST_PROJECT_NAME: 'qa-perf', RUNNER_STATUS: String(status),
    }, ['--skip-build'])
    assert.equal(result.status, status)
    assert.doesNotMatch(dockerLog, /build-network=|kk-studio-offline-test/)
    assert.match(dockerLog, /image inspect kk-studio-app:performance-entrypoint-test/)
    const compose = dockerLog.trim().split('\n').filter((line) => line.startsWith('compose --project-name'))
    assert.ok(compose.every((line) => line.startsWith('compose --project-name qa-perf ')))
    assert.ok(compose.some((line) => line.endsWith('--profile app up -d --wait --no-build')))
    assert.equal(compose.some((line) => line.includes(' logs ')), status !== 0)
    assert.equal(compose.filter((line) => line.includes(' down ')).length, 1)
    assert.match(compose.at(-1), /--profile app down --volumes --remove-orphans$/)
  }
})

function runEntrypoint(extraEnvironment, args = []) {
  const root = mkdtempSync(path.join(tmpdir(), 'kk-studio-performance-entrypoint-'))
  const bin = path.join(root, 'bin')
  const dockerLog = path.join(root, 'docker.log')
  const reportRoot = path.join(root, 'report')
  mkdirSync(bin, { recursive: true })
  writeFakeTools(bin, dockerLog)

  const environment = {
    HOME: root,
    TMPDIR: root,
    PATH: `${bin}${path.delimiter}${process.env.PATH ?? ''}`,
    FAKE_DOCKER_LOG: dockerLog,
    OFFLINE_TEST_APP_IMAGE: 'kk-studio-app:performance-entrypoint-test',
    ...extraEnvironment,
  }

  try {
    const result = spawnSync(
      'bash',
      [SCRIPT, '--duration-seconds', '1', '--report-root', reportRoot, ...args],
      {
        cwd: REPO_ROOT,
        encoding: 'utf8',
        env: environment,
      },
    )
    return {
      result,
      dockerLog: readFileSync(dockerLog, 'utf8'),
    }
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
}

function writeFakeTools(bin, dockerLog) {
  writeFileSync(
    path.join(bin, 'node'),
    '#!/usr/bin/env bash\nif [[ "$1" == */runner.mjs ]]; then exit "${RUNNER_STATUS:-0}"; fi\n',
    { mode: 0o755 },
  )
  const docker = path.join(bin, 'docker')
  writeFileSync(
    docker,
    `#!/usr/bin/env bash
set -eu
if [[ "$1" == ps || "$1" == volume || "$1" == network ]]; then
  printf '%s\\n' "$*" >>"$FAKE_DOCKER_LOG"
  if [[ "$1" == "\${FAIL_QUERY:-}" ]]; then
    echo private-query-error >&2
    exit 71
  fi
  if [[ "$1" == "\${OCCUPIED:-}" || ( "$1" == volume && -e "$FAKE_DOCKER_LOG.claimed" ) ]]; then
    echo private-resource-name
  fi
elif [[ "$1" == compose || "$1" == image ]]; then
  printf '%s\\n' "$*" >>"$FAKE_DOCKER_LOG"
elif [[ "\${1:-}" == "build" ]]; then
  if [[ -n "\${CLAIM_DURING_BUILD:-}" ]]; then touch "$FAKE_DOCKER_LOG.claimed"; fi
  network=
  while (($#)); do
    if [[ "$1" == "--network" ]]; then
      shift
      network="\${1-}"
    fi
    shift
  done
  printf 'build-network=%s\\n' "$network" >>"\${FAKE_DOCKER_LOG}"
fi
`,
    { mode: 0o755 },
  )
  writeFileSync(dockerLog, '')
  chmodSync(dockerLog, 0o600)
}

function readBuildNetwork(dockerLog) {
  const match = dockerLog.match(/^build-network=(.*)$/m)
  assert.ok(match, `fake docker did not record a build: ${dockerLog}`)
  return match[1]
}
