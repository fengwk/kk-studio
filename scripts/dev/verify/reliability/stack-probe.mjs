#!/usr/bin/env node
/**
 * JSON probes for the reliability stack shell helper: each command reads one API or Docker
 * response from stdin and either prints a value or fails with a one-line reason.
 *
 *   stack-probe.mjs environment-ready NAME     exit 0 only when the environment is READY and ready=true
 *   stack-probe.mjs environment-status NAME    print "environment=<n> status=<s> ready=<r>"
 *   stack-probe.mjs workspace-volume           print the named volume mounted at /workspace
 *   stack-probe.mjs daemon-mount               verify its named workspace and read-only CA mount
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
    if (mounts.length !== 2) {
      throw new ProbeError(`daemon expected one named workspace and one CA bind, found ${mounts.length} mounts`)
    }
    const workspace = mounts.find((mount) => mount.Destination === '/workspace')
    if (!workspace || workspace.Type !== 'volume' || !workspace.Name) {
      throw new ProbeError('daemon workspace must be a named volume mounted at /workspace')
    }
    if (workspace.RW !== true) {
      throw new ProbeError('daemon workspace volume is not writable')
    }
    const ca = mounts.find((mount) => mount.Type === 'bind')
    const expectedCa = process.env.STACK_TLS_DIR
      ? `${process.env.STACK_TLS_DIR}/ca.crt`
      : undefined
    if (
      !ca
      || !expectedCa
      || ca.Source !== expectedCa
      || ca.Destination !== '/run/kk-studio-ca/ca.crt'
    ) {
      throw new ProbeError('daemon CA bind does not match the generated trust file')
    }
    if (ca.RW !== false) {
      throw new ProbeError('daemon CA bind must be read-only')
    }
    console.log('daemon_mount=volume:/workspace ca:/run/kk-studio-ca/ca.crt readonly=true')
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
