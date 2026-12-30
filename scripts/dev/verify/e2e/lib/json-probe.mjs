#!/usr/bin/env node
/**
 * JSON probes for the E2E shell helpers: each command reads one API response from stdin.
 *
 *   json-probe.mjs model-config-print          assert + print the model config default variant
 *   json-probe.mjs model-config-check          exit 0 when the first model carries a structured config
 *   json-probe.mjs environment-status NAME     print the status of the named environment ("" if absent)
 *   json-probe.mjs environment-ready NAME      exit 0 only when the named environment is READY
 *   json-probe.mjs environment-selector ID     join the deployment UUID from the response with the environment number
 *   json-probe.mjs providers-ready [MODEL]     print "ok" or "missing:<names>" for the target real providers
 */

import { readFileSync } from 'node:fs'

import { render, runProbe } from '../../../lib/json-probe.mjs'
import { selectProviderSpecs } from '../sync-provider-credentials.mjs'
import { environmentSelector } from './daemon-binding.mjs'

const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value)

const document = JSON.parse(readFileSync(0, 'utf8'))
const rows = Array.isArray(document) ? document : []
const firstModel = () => rows[0] ?? null

const commands = {
  'model-config-print'() {
    const model = firstModel()
    if (!(model && isObject(model.config) && model.config.defaultVariant)) {
      throw new Error(`model config is missing defaultVariant: ${JSON.stringify(model)}`)
    }
    console.log(`frontend proxy model.config.defaultVariant= ${model.config.defaultVariant}`)
  },
  'model-config-check'() {
    const model = firstModel()
    process.exitCode = model && isObject(model.config) ? 0 : 1
  },
  'environment-ready'(name) {
    const match = (document ?? []).find((row) => row?.name === name)
    process.exitCode = match && match.status === 'READY' ? 0 : 1
  },
  'environment-status'(name) {
    const match = (document ?? []).find((row) => row?.name === name)
    console.log(match ? render(match.status) : '')
  },
  'environment-selector'(id) {
    console.log(environmentSelector(document?.deploymentId, id))
  },
  'providers-ready'(idSuffix) {
    const configured = new Set(rows.filter((row) => row.credential?.configured && row.baseUrl).map((row) => row.name))
    const missing = selectProviderSpecs(idSuffix).map((spec) => spec.name).filter((name) => !configured.has(name)).sort()
    console.log(missing.length > 0 ? `missing:${missing.join(',')}` : 'ok')
  },
}

runProbe(commands)
