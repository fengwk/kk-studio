import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'

export const SCHEMA_VERSION = 1
export const ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]*$/

function isPlainObject(value) {
  return value != null && typeof value === 'object' && !Array.isArray(value)
}

function fail(message) {
  throw new Error(message)
}

function requireId(label, value) {
  if (typeof value !== 'string' || !ID_RE.test(value)) {
    fail(`${label} must match ${ID_RE}`)
  }
}

function requireText(label, value) {
  if (typeof value !== 'string' || value.trim().length === 0) {
    fail(`${label} must be a non-empty string`)
  }
}

function requireArray(label, value, { nonEmpty = false } = {}) {
  if (!Array.isArray(value)) fail(`${label} must be an array`)
  if (nonEmpty && value.length === 0) fail(`${label} must not be empty`)
}

export function atomicWriteJson(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  const tmp = `${file}.tmp-${process.pid}-${crypto.randomBytes(3).toString('hex')}`
  fs.writeFileSync(tmp, `${JSON.stringify(value, null, 2)}\n`)
  fs.renameSync(tmp, file)
}

export function sha256File(file) {
  const hash = crypto.createHash('sha256')
  hash.update(fs.readFileSync(file))
  return hash.digest('hex')
}

export function fragmentName(featureId, scenarioId, checkpointId, instanceId, attempt) {
  const identity = [featureId, scenarioId, checkpointId, instanceId, attempt].join('/')
  return `${crypto.createHash('sha256').update(identity).digest('hex').slice(0, 24)}.json`
}

export function scenarioKey(featureId, scenarioId) {
  return `${featureId}/${scenarioId}`
}

// Validate + apply defaults for a declarative plan. Throws a descriptive Error.
// Explicit per-scenario instanceIds only; no implicit Cartesian product.
export function normalizePlan(value) {
  if (!isPlainObject(value)) fail('plan must be an object')
  if (value.schemaVersion !== SCHEMA_VERSION) fail(`plan.schemaVersion must be ${SCHEMA_VERSION}`)
  requireText('plan.title', value.title)

  requireArray('plan.instances', value.instances, { nonEmpty: true })
  const instances = []
  const instanceIds = new Set()
  value.instances.forEach((raw, i) => {
    if (!isPlainObject(raw)) fail(`plan.instances[${i}] must be an object`)
    requireId(`plan.instances[${i}].id`, raw.id)
    if (instanceIds.has(raw.id)) fail(`duplicate instance id ${raw.id} in plan`)
    instanceIds.add(raw.id)
    const dimensions = raw.dimensions === undefined ? {} : raw.dimensions
    if (!isPlainObject(dimensions)) fail(`plan.instances[${i}].dimensions must be an object`)
    for (const [key, dim] of Object.entries(dimensions)) {
      if (typeof dim !== 'string' || dim.length === 0) {
        fail(`plan.instances[${i}].dimensions.${key} must be a non-empty string`)
      }
    }
    instances.push({ id: raw.id, dimensions: { ...dimensions } })
  })

  requireArray('plan.scenarios', value.scenarios, { nonEmpty: true })
  const scenarios = []
  const seenScenarioKeys = new Set()
  const featureTitles = new Map()
  value.scenarios.forEach((raw, i) => {
    if (!isPlainObject(raw)) fail(`plan.scenarios[${i}] must be an object`)
    if (!isPlainObject(raw.feature)) fail(`plan.scenarios[${i}].feature must be an object`)
    if (!isPlainObject(raw.scenario)) fail(`plan.scenarios[${i}].scenario must be an object`)
    requireId(`plan.scenarios[${i}].feature.id`, raw.feature.id)
    requireText(`plan.scenarios[${i}].feature.title`, raw.feature.title)
    requireId(`plan.scenarios[${i}].scenario.id`, raw.scenario.id)
    requireText(`plan.scenarios[${i}].scenario.title`, raw.scenario.title)
    if (raw.scenario.purpose !== undefined) {
      requireText(`plan.scenarios[${i}].scenario.purpose`, raw.scenario.purpose)
    }
    const knownTitle = featureTitles.get(raw.feature.id)
    if (knownTitle !== undefined && knownTitle !== raw.feature.title) {
      fail(`plan feature ${raw.feature.id} has inconsistent titles "${knownTitle}" and "${raw.feature.title}"`)
    }
    featureTitles.set(raw.feature.id, raw.feature.title)

    const key = scenarioKey(raw.feature.id, raw.scenario.id)
    if (seenScenarioKeys.has(key)) fail(`duplicate scenario key ${key} in plan`)
    seenScenarioKeys.add(key)

    requireArray(`plan.scenarios[${i}].instanceIds`, raw.instanceIds, { nonEmpty: true })
    const seenInstances = new Set()
    for (const instanceId of raw.instanceIds) {
      requireId(`plan.scenarios[${i}].instanceIds[]`, instanceId)
      if (seenInstances.has(instanceId)) fail(`duplicate instanceId ${instanceId} in scenario ${key}`)
      seenInstances.add(instanceId)
      if (!instanceIds.has(instanceId)) fail(`unknown instance reference ${instanceId} in scenario ${key}`)
    }

    requireArray(`plan.scenarios[${i}].checkpoints`, raw.checkpoints, { nonEmpty: true })
    const seenCheckpoints = new Set()
    const checkpoints = raw.checkpoints.map((cp, j) => {
      if (!isPlainObject(cp)) fail(`plan.scenarios[${i}].checkpoints[${j}] must be an object`)
      requireId(`plan.scenarios[${i}].checkpoints[${j}].id`, cp.id)
      requireText(`plan.scenarios[${i}].checkpoints[${j}].title`, cp.title)
      requireText(`plan.scenarios[${i}].checkpoints[${j}].expected`, cp.expected)
      if (seenCheckpoints.has(cp.id)) fail(`duplicate checkpoint ${cp.id} in scenario ${key}`)
      seenCheckpoints.add(cp.id)
      const order = cp.order === undefined ? (j + 1) * 10 : cp.order
      if (!Number.isFinite(order)) fail(`plan.scenarios[${i}].checkpoints[${j}].order must be a number`)
      const reviewable = cp.reviewable === undefined ? true : cp.reviewable
      if (typeof reviewable !== 'boolean') fail(`plan.scenarios[${i}].checkpoints[${j}].reviewable must be a boolean`)
      return { id: cp.id, title: cp.title, expected: cp.expected, order, reviewable }
    })

    scenarios.push({
      feature: { id: raw.feature.id, title: raw.feature.title },
      scenario: {
        id: raw.scenario.id,
        title: raw.scenario.title,
        ...(raw.scenario.purpose !== undefined ? { purpose: raw.scenario.purpose } : {}),
      },
      instanceIds: [...raw.instanceIds],
      checkpoints,
    })
  })

  const exclusionsRaw = value.exclusions === undefined ? [] : value.exclusions
  requireArray('plan.exclusions', exclusionsRaw)
  const exclusions = exclusionsRaw.map((ex, i) => {
    if (!isPlainObject(ex)) fail(`plan.exclusions[${i}] must be an object`)
    requireText(`plan.exclusions[${i}].scope`, ex.scope)
    if (ex.reason !== undefined) requireText(`plan.exclusions[${i}].reason`, ex.reason)
    return { scope: ex.scope, ...(ex.reason !== undefined ? { reason: ex.reason } : {}) }
  })

  return { schemaVersion: SCHEMA_VERSION, title: value.title, instances, scenarios, exclusions }
}
