import { randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import path from 'node:path'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'

const PROJECT_LABEL = 'com.docker.compose.project=z0-distributed-stack'

export function connectDaemonsForDirectPhase(options = {}) {
  const exec = options.exec || execFileSync
  const repoRoot = options.repoRoot || REPO_ROOT
  const composeFile = path.join(repoRoot, 'deploy/distributed/compose.yaml')
  const network = `z0-cli-direct-${(options.id || randomUUID()).replaceAll('-', '')}`
  const commandOptions = { encoding: 'utf8', timeout: 30_000, stdio: ['ignore', 'pipe', 'pipe'] }
  const containers = {}
  let created = false

  try {
    for (const service of ['daemon-a', 'daemon-b']) {
      containers[service] = exec('docker', ['compose', '-f', composeFile, 'ps', '-q', service], commandOptions).trim()
      if (!containers[service]) {
        throw new Error(`distributed ${service} container is not running`)
      }
    }
    exec('docker', ['network', 'create', '--driver', 'bridge', '--internal', '--label', PROJECT_LABEL, network], commandOptions)
    created = true
    for (const service of ['daemon-a', 'daemon-b']) {
      exec('docker', ['network', 'connect', network, containers[service]], commandOptions)
    }
  } catch (error) {
    if (created) {
      for (const container of Object.values(containers)) {
        try {
          exec('docker', ['network', 'disconnect', network, container], commandOptions)
        } catch {
          // The container may not have connected before setup failed.
        }
      }
      try {
        exec('docker', ['network', 'rm', network], commandOptions)
      } catch {
        // Preserve the setup error; the distributed stack teardown also removes project networks.
      }
    }
    throw error
  }

  let closed = false
  return () => {
    if (closed) return
    closed = true
    let failure
    for (const service of ['daemon-a', 'daemon-b']) {
      try {
        exec('docker', ['network', 'disconnect', network, containers[service]], commandOptions)
      } catch (error) {
        failure ||= error
      }
    }
    try {
      exec('docker', ['network', 'rm', network], commandOptions)
    } catch (error) {
      failure ||= error
    }
    if (failure) throw failure
  }
}
