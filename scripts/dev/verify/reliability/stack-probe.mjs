#!/usr/bin/env node
/**
 * JSON probes for the reliability stack shell helper: each command reads one API or Docker
 * response from stdin and either prints a value or fails with a one-line reason.
 *
 *   stack-probe.mjs environment-ready NAME     exit 0 only when the environment is READY and ready=true
 *   stack-probe.mjs environment-status NAME    print "environment=<n> status=<s> ready=<r>"
 *   stack-probe.mjs workspace-volume           print the named volume mounted at /workspace
 *   stack-probe.mjs daemon-mount               verify the daemon has exactly one writable /workspace volume
 *   stack-probe.mjs compose-status             print one "service= state= health=" line per container
 */

import { readFileSync } from 'node:fs'

import { render, runProbe } from '../../lib/json-probe.mjs'

class ProbeError extends Error {}

const input = readFileSync(0, 'utf8')
const environments = (name) => JSON.parse(input).find((row) => row?.name === name)
const container = () => JSON.parse(input)[0]

const commands = {
  'environment-ready'(name) {
    const match = environments(name)
    process.exitCode = match && match.status === 'READY' && match.ready === true ? 0 : 1
  },
  'environment-status'(name) {
    const match = environments(name)
    if (!match) {
      throw new ProbeError(`environment not found: ${name}`)
    }
    console.log(`environment=${name} status=${render(match.status)} ready=${render(match.ready)}`)
  },
  'workspace-volume'() {
    const matches = (container().Mounts ?? []).filter(
      (mount) => mount.Type === 'volume' && mount.Destination === '/workspace',
    )
    if (matches.length !== 1 || !matches[0].Name) {
      throw new ProbeError('daemon workspace named volume was not found')
    }
    console.log(matches[0].Name)
  },
  'daemon-mount'() {
    const mounts = container().Mounts ?? []
    if (process.env.RELIABILITY_CARD_ROOT_VALIDATED !== 'true' || !process.env.RELIABILITY_CARD_ROOT) {
      throw new ProbeError('reliability native card root was not validated before inspecting mounts')
    }
    if (mounts.length !== 2) {
      throw new ProbeError(`daemon expected one workspace volume and one validated card bind, found ${mounts.length} mounts`)
    }
    const workspace = mounts.find((mount) => mount.Destination === '/workspace')
    if (!workspace || workspace.Type !== 'volume' || !workspace.Name) {
      throw new ProbeError('daemon workspace must be a named volume mounted at /workspace')
    }
    if (workspace.RW !== true) {
      throw new ProbeError('daemon workspace volume is not writable')
    }
    const card = mounts.find((mount) => mount.Type === 'bind')
    if (
      !card
      || card.Source !== process.env.RELIABILITY_CARD_ROOT
      || card.Destination !== '/workspace/.kk-studio/environments'
    ) {
      throw new ProbeError('daemon card bind does not match the validated native card root and target')
    }
    if (card.RW !== true) {
      throw new ProbeError('daemon native card bind must be writable for its per-card lock')
    }
    console.log('daemon_mount=volume:/workspace bind:/workspace/.kk-studio/environments writable=true')
  },
  'compose-status'() {
    const raw = input.trim()
    if (!raw) {
      console.log('no reliability containers')
      return
    }
    let rows
    try {
      const decoded = JSON.parse(raw)
      rows = Array.isArray(decoded) ? decoded : [decoded]
    } catch {
      rows = raw
        .split('\n')
        .filter((line) => line.trim())
        .map((line) => JSON.parse(line))
    }
    const service = (row) => row.Service ?? ''
    for (const row of rows.sort((a, b) => (service(a) < service(b) ? -1 : service(a) > service(b) ? 1 : 0))) {
      console.log(`service=${render(row.Service)} state=${render(row.State)} health=${row.Health || '-'}`)
    }
  },
}

runProbe(commands)
