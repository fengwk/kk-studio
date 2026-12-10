import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'

// Shared, dependency-free contract helpers used by the CLI/report runtime, the
// Playwright adapter and the reporter. Keep the exported API stable.

export const SCHEMA_VERSION = 1

export const EXECUTION_STATUSES = Object.freeze([
  'not_run',
  'passed',
  'failed',
  'blocked',
  'skipped',
  'interrupted',
])

export const EVIDENCE_KINDS = Object.freeze([
  'screenshot',
  'video',
  'trace',
  'log',
  'snapshot',
  'other',
])

export const ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]*$/

const EXECUTION_STATUS_SET = new Set(EXECUTION_STATUSES)
const EVIDENCE_KIND_SET = new Set(EVIDENCE_KINDS)
const REVIEW_DECISIONS = new Set(['unreviewed', 'approved', 'needs_change', 'question'])
const REVIEW_SEVERITIES = new Set(['low', 'medium', 'high', 'critical'])

export function isPlainObject(value) {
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

// Same deterministic hash filename algorithm the recorder has always used.
export function fragmentName(featureId, scenarioId, checkpointId, instanceId, attempt) {
  const identity = [featureId, scenarioId, checkpointId, instanceId, attempt].join('/')
  return `${crypto.createHash('sha256').update(identity).digest('hex').slice(0, 24)}.json`
}

export function scenarioKey(featureId, scenarioId) {
  return `${featureId}/${scenarioId}`
}

// Normalize an evidence path and guarantee it stays inside runDir. Resolution
// against symlinks is left to callers that need it (they must realpath both).
export function safeRelativePath(runDir, rel) {
  if (typeof rel !== 'string' || rel.length === 0) return { ok: false, reason: 'path must be a non-empty string' }
  if (path.isAbsolute(rel)) return { ok: false, reason: 'absolute paths are not allowed' }
  const normalized = path.normalize(rel)
  if (normalized === '..' || normalized.startsWith(`..${path.sep}`)) {
    return { ok: false, reason: 'parent traversal is not allowed' }
  }
  const root = path.resolve(runDir)
  const resolved = path.resolve(runDir, normalized)
  if (resolved !== root && !resolved.startsWith(`${root}${path.sep}`)) {
    return { ok: false, reason: 'path escapes run directory' }
  }
  return { ok: true, normalized: normalized.split(path.sep).join('/'), resolved }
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

// Expand a plan into one base (not_run) fragment per checkpoint x instance x scenario.
export function expandPlan(plan) {
  const normalized = normalizePlan(plan)
  const byId = new Map(normalized.instances.map((instance) => [instance.id, instance]))
  const fragments = []
  for (const scenario of normalized.scenarios) {
    for (const instanceId of scenario.instanceIds) {
      const instance = byId.get(instanceId)
      for (const checkpoint of scenario.checkpoints) {
        fragments.push({
          schemaVersion: SCHEMA_VERSION,
          feature: { ...scenario.feature },
          scenario: { ...scenario.scenario },
          checkpoint: { ...checkpoint },
          instance: { id: instance.id, dimensions: { ...instance.dimensions } },
          attempt: 0,
          execution: { status: 'not_run', durationMs: null, error: null },
          context: {},
          source: {},
          evidence: [],
          collectionErrors: [],
        })
      }
    }
  }
  return fragments
}

// Validate exported feedback. Throws on malformed input; returns the input.
export function validateFeedback(value) {
  if (!isPlainObject(value)) fail('feedback must be an object')
  if (value.schemaVersion !== SCHEMA_VERSION) fail(`feedback.schemaVersion must be ${SCHEMA_VERSION}`)
  requireText('feedback.reportId', value.reportId)
  requireText('feedback.reportTitle', value.reportTitle)
  requireText('feedback.exportedAt', value.exportedAt)

  const featureNotes = value.featureNotes === undefined ? [] : value.featureNotes
  requireArray('feedback.featureNotes', featureNotes)
  featureNotes.forEach((note, i) => {
    if (!isPlainObject(note)) fail(`feedback.featureNotes[${i}] must be an object`)
    if (!isPlainObject(note.feature)) fail(`feedback.featureNotes[${i}].feature must be an object`)
    requireId(`feedback.featureNotes[${i}].feature.id`, note.feature.id)
    if (note.note !== undefined) requireText(`feedback.featureNotes[${i}].note`, note.note)
  })

  const items = value.items === undefined ? [] : value.items
  requireArray('feedback.items', items)
  items.forEach((item, i) => {
    const label = `feedback.items[${i}]`
    if (!isPlainObject(item)) fail(`${label} must be an object`)
    requireText(`${label}.key`, item.key)
    for (const key of ['feature', 'scenario', 'checkpoint', 'instance']) {
      if (!isPlainObject(item[key])) fail(`${label}.${key} must be an object`)
    }
    requireId(`${label}.feature.id`, item.feature.id)
    requireText(`${label}.feature.title`, item.feature.title)
    requireId(`${label}.scenario.id`, item.scenario.id)
    requireText(`${label}.scenario.title`, item.scenario.title)
    requireId(`${label}.checkpoint.id`, item.checkpoint.id)
    requireText(`${label}.checkpoint.title`, item.checkpoint.title)
    requireText(`${label}.checkpoint.expected`, item.checkpoint.expected)
    requireId(`${label}.instance.id`, item.instance.id)
    if (item.instance.dimensions !== undefined && !isPlainObject(item.instance.dimensions)) {
      fail(`${label}.instance.dimensions must be an object`)
    }
    // Tolerate legacy alias field names while validating the canonical shape.
    const execution = isPlainObject(item.execution) ? item.execution : {}
    const executionStatus = execution.status ?? item.status
    if (!EXECUTION_STATUS_SET.has(executionStatus)) {
      fail(`${label}.execution.status must be one of ${EXECUTION_STATUSES.join(', ')}`)
    }
    if (execution.error !== undefined && execution.error !== null && typeof execution.error !== 'string') {
      fail(`${label}.execution.error must be a string or null`)
    }
    const review = isPlainObject(item.review) ? item.review : item.feedback
    if (!isPlainObject(review)) fail(`${label}.review must be an object`)
    if (!REVIEW_DECISIONS.has(review.decision)) {
      fail(`${label}.review.decision must be one of ${[...REVIEW_DECISIONS].join(', ')}`)
    }
    if (review.severity !== undefined && !REVIEW_SEVERITIES.has(review.severity)) {
      fail(`${label}.review.severity must be one of ${[...REVIEW_SEVERITIES].join(', ')}`)
    }
    if (review.observation !== undefined && typeof review.observation !== 'string') {
      fail(`${label}.review.observation must be a string`)
    }
    if (review.expectedCorrection !== undefined && typeof review.expectedCorrection !== 'string') {
      fail(`${label}.review.expectedCorrection must be a string`)
    }
    if (review.decision === 'needs_change') {
      requireText(`${label}.review.observation`, review.observation)
      requireText(`${label}.review.expectedCorrection`, review.expectedCorrection)
    }
    const evidence = item.evidence ?? item.primaryEvidence
    if (evidence !== undefined && evidence !== null) {
      if (!isPlainObject(evidence)) fail(`${label}.evidence must be an object or null`)
      if (!EVIDENCE_KIND_SET.has(evidence.kind)) fail(`${label}.evidence.kind is unsupported`)
      if (typeof evidence.path !== 'string' || evidence.path.length === 0) {
        fail(`${label}.evidence.path must be a non-empty string`)
      }
      if (evidence.sha256 !== undefined && evidence.sha256 !== null && typeof evidence.sha256 !== 'string') {
        fail(`${label}.evidence.sha256 must be a string or null`)
      }
    }
  })

  return value
}
