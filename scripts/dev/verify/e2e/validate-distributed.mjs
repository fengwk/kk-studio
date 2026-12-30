#!/usr/bin/env node
/**
 * Static validator for the distributed Compose topology invariants.
 *
 * Validates deploy/distributed/compose.yaml via `docker compose config` without
 * starting containers:
 *
 * - postgres / minio / http-mock join both isolated node-a-db and node-b-db
 *   networks;
 * - app-a and app-b join separate node DB / daemon / app-ingress networks;
 *   daemon-ingress is the only bridge between the TLS ingress and daemon networks;
 * - no network contains both apps, so they have no direct DNS or IP path to each other;
 * - the host publishes only test dependencies, app ports, and loopback TLS ingress ports;
 * - both apps share PostgreSQL, MinIO, and the cluster TLS configuration;
 * - daemon workspaces and CA trust are private; no card-root bypass is mounted.
 *
 * Usage:
 *     scripts/dev/verify/e2e/validate-distributed.mjs --compose-file deploy/distributed/compose.yaml
 */

import { spawnSync } from 'node:child_process'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { parseArgs } from 'node:util'

const EXPECTED_SERVICE_NETWORKS = {
  postgres: ['node-a-db', 'node-b-db'],
  minio: ['node-a-db', 'node-b-db', 'minio-ingress'],
  'http-mock': ['node-a-db', 'node-b-db'],
  'minio-init': ['node-a-db'],
  'workspace-init': ['daemon-a'],
  'app-a': ['node-a-db', 'daemon-a', 'app-ingress-a'],
  'app-b': ['node-b-db', 'daemon-b', 'app-ingress-b'],
  'daemon-a': ['daemon-a'],
  'daemon-b': ['daemon-b'],
  // daemon-ingress 是连接两侧 TLS ingress 与 daemon 网络的唯一受控转发服务；
  // app-a / app-b 仍不共享任何网络。
  'daemon-ingress': ['app-ingress-a', 'app-ingress-b', 'daemon-a', 'daemon-b', 'daemon-c'],
  'daemon-c': ['daemon-c'],
}
const EXPECTED_NETWORKS = [
  'node-a-db',
  'node-b-db',
  'daemon-a',
  'daemon-b',
  'daemon-c',
  'app-ingress-a',
  'app-ingress-b',
  'minio-ingress',
]
function expectedHostPorts(env) {
  return {
    postgres: [`${env.DISTRIBUTED_PG_PORT || 15433}:5432`],
    minio: [`${env.DISTRIBUTED_MINIO_PORT || 19001}:9000`],
    'http-mock': [`${env.DISTRIBUTED_MOCK_PORT || 18090}:8080`],
    'app-a': [`${env.DISTRIBUTED_APP_A_PORT || 18082}:8080`],
    'app-b': [`${env.DISTRIBUTED_APP_B_PORT || 18083}:8080`],
    'daemon-ingress': [`${env.DISTRIBUTED_HTTPS_A_PORT || 18482}:8446`, `${env.DISTRIBUTED_HTTPS_B_PORT || 18483}:8447`],
  }
}
const APPROVED_DAEMON_A_CLI_SCRIPT = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)),
  '../../../../deploy/distributed/z0-cli-env-exec.sh',
)
const SHARED_APP_ENVIRONMENT = {
  KK_STUDIO_DB_URL: 'jdbc:postgresql://postgres:5432/kk_studio_distributed',
  KK_STUDIO_STORAGE_S3_BUCKET: 'kk-studio-distributed',
  JAVA_TOOL_OPTIONS: '-Djavax.net.ssl.trustStore=/tls/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit',
}

/** A topology invariant does not hold. */
export class TopologyError extends Error {
  constructor(message) {
    super(`topology invariant violated: ${message}`)
    this.name = 'TopologyError'
  }
}

/** Python-list style rendering (`['a', 'b']`), the format these messages have always used. */
const sortedList = (values) => `[${[...values].sort().map((value) => `'${value}'`).join(', ')}]`
const sameSet = (left, right) => sortedList(left) === sortedList(right)

export function expandConfig(composeFile) {
  const result = spawnSync('docker', ['compose', '-f', composeFile, 'config', '--format', 'json'], {
    encoding: 'utf8',
    maxBuffer: 1 << 26,
  })
  if (result.error || result.status !== 0) {
    throw new TopologyError(
      `compose config failed for ${composeFile}: ${(result.error?.message ?? result.stderr).trim()}`,
    )
  }
  if (!result.stdout.trim()) {
    throw new TopologyError('compose config produced no output')
  }
  return JSON.parse(result.stdout)
}

function serviceNetworks(config, service) {
  return Object.keys(config.services[service].networks || {})
}

function publishedPorts(config, service) {
  return (config.services[service].ports || []).map((port) => `${port.published}:${port.target}`)
}

/** Throw a TopologyError for the first violated invariant. */
export function validate(config, env = {}) {
  const ports = expectedHostPorts(env)
  const services = config.services
  for (const [service, expected] of Object.entries(EXPECTED_SERVICE_NETWORKS)) {
    if (!(service in services)) {
      throw new TopologyError(`missing service ${service}`)
    }
    const actual = serviceNetworks(config, service)
    if (!sameSet(actual, expected)) {
      throw new TopologyError(`${service} networks ${sortedList(actual)} != ${sortedList(expected)}`)
    }
  }

  if (!sameSet(Object.keys(config.networks), EXPECTED_NETWORKS)) {
    throw new TopologyError(`unexpected network set: ${sortedList(Object.keys(config.networks))}`)
  }

  for (const network of [...EXPECTED_NETWORKS].sort()) {
    const members = Object.keys(services).filter((service) => serviceNetworks(config, service).includes(network))
    if (members.includes('app-a') && members.includes('app-b')) {
      throw new TopologyError(`network ${network} contains both app-a and app-b`)
    }
  }

  for (const service of Object.keys(services).sort()) {
    const actual = publishedPorts(config, service)
    const expected = ports[service] ?? []
    if (!sameSet(actual, expected)) {
      throw new TopologyError(`${service} host ports ${sortedList(actual)} != ${sortedList(expected)}`)
    }
  }

  if (config.networks['minio-ingress'].internal || services.minio.ports[0]?.host_ip !== '127.0.0.1') {
    throw new TopologyError('MinIO requires non-internal ingress with a loopback-only host port')
  }

  for (const service of ['app-a', 'app-b']) {
    const environment = services[service].environment || {}
    for (const [variable, expected] of Object.entries(SHARED_APP_ENVIRONMENT)) {
      if (environment[variable] !== expected) {
        throw new TopologyError(`${service} ${variable} must be the shared ${expected}`)
      }
    }
  }

  const ingress = services['daemon-ingress']
  const ingressMounts = ingress.volumes || []
  for (const target of ['/tls/server.crt', '/tls/server.key']) {
    if (!ingressMounts.some((mount) => mount.type === 'bind' && mount.target === target && mount.read_only)) {
      throw new TopologyError(`daemon-ingress must mount read-only TLS material at ${target}`)
    }
  }
  const ingressPorts = ingress.ports || []
  if (ingressPorts.some((port) => port.host_ip !== '127.0.0.1')) {
    throw new TopologyError('daemon-ingress host ports must bind to loopback')
  }
  for (const [service, port] of [['app-a', '8444'], ['app-b', '8445']]) {
    const environment = services[service].environment || {}
    const spring = environment.SPRING_APPLICATION_JSON || ''
    if (!spring.includes(`https://daemon-ingress:${port}`)) {
      throw new TopologyError(`${service} must use its dedicated TLS daemon-ingress listener ${port}`)
    }
  }

  for (const [service, suffix] of [['daemon-a', 'a'], ['daemon-b', 'b'], ['daemon-c', 'c']]) {
    const daemon = services[service]
    const mounts = daemon.volumes || []
    const expectedMountCount = service === 'daemon-a' ? 3 : 2
    const workspaceMount = mounts.some(
      (mount) => mount.type === 'volume' && mount.source === `daemon-workspace-${suffix}` && mount.target === '/workspace',
    )
    const caMount = mounts.some(
      (mount) => mount.type === 'bind' && mount.target === '/tls/ca.crt' && mount.read_only,
    )
    const approvedCliMount = mounts.some(
      (mount) => mount.type === 'bind'
        && mount.source === APPROVED_DAEMON_A_CLI_SCRIPT
        && mount.target === '/test/z0-cli-env-exec.sh'
        && mount.read_only,
    )
    const correctMounts = mounts.length === expectedMountCount
      && workspaceMount
      && caMount
      && (service !== 'daemon-a' || approvedCliMount)
    if (!correctMounts) {
      throw new TopologyError(`${service} has an invalid private workspace, CA trust, or approved CLI test mount`)
    }
    if (Object.keys(daemon.environment || {}).some((key) => key.includes('CARD_ROOT'))) {
      throw new TopologyError(`${service} must not use a card-root bypass`)
    }
  }
}

function main() {
  const { values } = parseArgs({ options: { 'compose-file': { type: 'string' } } })
  if (!values['compose-file']) {
    process.stderr.write('error: the following arguments are required: --compose-file\n')
    return 2
  }
  try {
    const config = expandConfig(values['compose-file'])
    validate(config, process.env)
    console.log(
      `PASS distributed topology: ${Object.keys(config.services).length} services, networks ${sortedList(Object.keys(config.networks))}`,
    )
    return 0
  } catch (error) {
    if (error instanceof TopologyError) {
      process.stderr.write(`${error.message}\n`)
      return 1
    }
    throw error
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  process.exitCode = main()
}
