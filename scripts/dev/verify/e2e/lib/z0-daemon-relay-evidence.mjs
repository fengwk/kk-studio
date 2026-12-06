import { execFileSync } from 'node:child_process'

import { ENV_A_ID, ENV_B_ID } from './distributed.mjs'
import { assert, sleep } from './http.mjs'

const route = `source=${ENV_A_ID} target=${ENV_B_ID}`
const pattern = new RegExp(`Daemon relay (ticket issued|OPEN|completed) ${route}(.*)$`)

export function readDaemonRelayEvents() {
  // The e2e profile uses file appenders. Return only the diagnostic lines, not raw logs.
  const logs = execFileSync('docker', ['exec', 'z0-distributed-stack-app-a-1', 'cat', '/app/logs/kk-studio-all.log'], {
    encoding: 'utf8', timeout: 10_000, maxBuffer: 16 * 1024 * 1024,
  })
  return logs.split('\n').flatMap(line => {
    const event = line.match(pattern)
    return event ? [{ kind: event[1], details: event[2] }] : []
  })
}

export async function verifyDaemonRelayPhase(phase, before) {
  let events
  const deadline = Date.now() + 5_000
  do {
    events = readDaemonRelayEvents().slice(before)
    if (events.filter(event => event.kind === 'completed').length >= 3) break
    await sleep(100)
  } while (Date.now() < deadline)

  const tickets = events.filter(event => event.kind === 'ticket issued')
  const relayOpens = events.filter(event => event.kind === 'OPEN').length
  const carriers = events.filter(event => event.kind === 'completed').map(({ details }) => {
    const value = details.match(/^ operation=(EXEC|FILE) selection=(\d+) relayBytes=(\d+) answered=(true|false)$/)
    assert(value, `${phase}: did not observe complete cross-node RTC selection: ${details}`)
    return { operation: value[1], selection: Number(value[2]), relayBytes: Number(value[3]), answered: value[4] === 'true' }
  })
  assert(tickets.map(event => event.details).join(',') === ' operation=EXEC, operation=FILE, operation=EXEC',
    `${phase}: expected one ticket per CLI call (exec, cp, exec): ${JSON.stringify(events)}`)
  assert(relayOpens === 3, `${phase}: expected one relay OPEN per ticket: ${JSON.stringify(events)}`)
  assert(carriers.map(carrier => carrier.operation).sort().join(',') === 'EXEC,EXEC,FILE',
    `${phase}: missing completed cross-node leases: ${JSON.stringify(events)}`)
  for (const carrier of carriers) {
    assert(carrier.answered, `${phase}: RTC answer did not traverse the signed relay hop`)
    // A successful CLI call and only the selection byte on a direct lease proves
    // the inner Noise session and its operation crossed the DataChannel, not Studio.
    assert(phase === 'direct' ? carrier.selection === 1 && carrier.relayBytes === 1
      : carrier.selection === 0 && carrier.relayBytes > 1,
    `${phase}: wrong carrier: ${JSON.stringify(carrier)}`)
  }
  return { tickets: tickets.length, relayOpens, carriers }
}
