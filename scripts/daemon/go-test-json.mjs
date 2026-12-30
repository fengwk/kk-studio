import { createReadStream } from 'node:fs'
import { createInterface } from 'node:readline'

const [file] = process.argv.slice(2)
if (!file || process.argv.length !== 3) {
  console.error('usage: node scripts/daemon/go-test-json.mjs <json-file>')
  process.exit(2)
}

const nativePackage = 'github.com/fengwk/kk-studio/environment/internal/native'
const requiredWindowsTests = [
  'TestWindowsInstallerACLAndProgramSnapshot',
  'TestWindowsInstallerACLAndProgramSnapshot/recovery_from_PowerShell_7',
  'TestWindowsJobProtocol_OwnerCloseJoinsWaitBeforeClosingHandles',
  'TestWindowsEnvironmentBlock_FiltersAndSortsEntries',
  'TestWindowsSupervisor_EnvironmentBlockNormalizesKeysAndRejectsInvalidNames',
]
const terminalActions = new Set(['pass', 'skip', 'fail'])

const counts = { pass: 0, skip: 0 }
const native = { pass: 0, skip: 0 }
const nativeResults = new Map()
const failures = new Set()
const locations = new Map()
const unfinished = new Set()
const input = createReadStream(file, { encoding: 'utf8' })
const lines = createInterface({ input, crlfDelay: Infinity })

try {
  for await (const line of lines) {
    if (!line.trim()) {
      continue
    }
    let event
    try {
      event = JSON.parse(line)
    } catch {
      console.error('invalid Go test JSON event')
      process.exit(1)
    }
    const name = event.Test?.split('/')[0]
    const key = name ? `${event.Package}:${name}` : event.Package
    if (event.Action === 'output' || event.Action === 'build-output') {
      // Keep only source coordinates, never absolute paths, messages or subtest arguments.
      const location = /(?:^|[\s/\\])((?:[\w.-]+\.go|install(?:-windows-acl)?\.ps1):\d+(?::\d+)?)\b/u.exec(event.Output)?.[1]
      if (location) {
        const source = event.Action === 'build-output' ? event.ImportPath : key
        const lines = locations.get(source) ?? new Set()
        if (lines.size < 5) lines.add(location)
        locations.set(source, lines)
      }
      continue
    }
    // A package timeout can terminate the process before the running test emits 'fail'.
    if (event.Action === 'run' && name && name === event.Test) unfinished.add(key)
    if (!terminalActions.has(event.Action)) continue
    if (name === event.Test) unfinished.delete(key)
    if (event.Action === 'fail') {
      failures.add(key)
      if (event.FailedBuild) failures.add(event.FailedBuild)
      continue
    }
    if (!event.Test) continue
    counts[event.Action]++
    if (event.Package === nativePackage) native[event.Action]++
    if (event.Package === nativePackage && requiredWindowsTests.includes(event.Test)) {
      const results = nativeResults.get(event.Test) ?? []
      results.push(event.Action)
      nativeResults.set(event.Test, results)
    }
  }
} catch {
  console.error('unable to read Go test JSON report')
  process.exit(1)
}

console.log(`Go test events: pass=${counts.pass}, skip=${counts.skip}; internal/native: pass=${native.pass}, skip=${native.skip}`)
if (failures.size || unfinished.size) {
  for (const [status, keys] of [['failed', failures], ['unfinished', unfinished]]) {
    for (const key of keys) {
      const coordinates = [...(locations.get(key) ?? [])].join(', ')
      console.error(`Go test ${status}: ${key}${coordinates ? ` (${coordinates})` : ''}`)
    }
  }
  process.exit(1)
}

if (!native.pass) {
  console.error('no passing internal/native tests in Go test report')
  process.exit(1)
}

if (process.env.RUNNER_OS !== 'Windows') {
  process.exit(0)
}

for (const name of requiredWindowsTests) {
  const results = nativeResults.get(name) ?? []
  if (results.length !== 1 || results[0] !== 'pass') {
    console.error(`Windows native test contract failed: ${name}`)
    process.exit(1)
  }
  console.log(`${name}: pass`)
}
