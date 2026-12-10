import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { normalizePlan, scenarioKey, atomicWriteJson } from './review-contract.mjs'

const ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]*$/
const REVIEW_ANNOTATION = 'e2e-review'
const INSTANCE_ANNOTATION = 'e2e-review-instance'

function slug(value) {
  return String(value).replace(/[^A-Za-z0-9._-]+/g, '-').replace(/^-+|-+$/g, '') || 'item'
}

function sha256Buffer(buffer) {
  return crypto.createHash('sha256').update(buffer).digest('hex')
}

function testRecordName(featureId, scenarioId, instanceId, attempt) {
  const identity = ['test', featureId, scenarioId, instanceId, attempt].join('/')
  return `${crypto.createHash('sha256').update(identity).digest('hex').slice(0, 24)}.json`
}

function testTitlePath(test) {
  const titles = typeof test.titlePath === 'function' ? test.titlePath() : [test.title]
  const filtered = titles.filter((title) => typeof title === 'string' && title.length > 0)
  return filtered.length > 0 ? filtered : [test.title || '']
}

function projectNameOf(test) {
  let suite = test.parent
  while (suite) {
    if (suite.type === 'project') return suite.project?.()?.name || suite.title || ''
    suite = suite.parent
  }
  return test.parent?.project?.()?.name || ''
}

function relativeTo(cwd, file) {
  if (!file) return ''
  return path.relative(cwd, file).split(path.sep).join('/')
}

// Collect the distinct descriptions declared for an annotation type across the
// declaration and every attempt. More than one distinct value means the test's
// identity is ambiguous and must be flagged rather than silently resolved.
function annotationValues(annotations, type) {
  const values = new Set()
  for (const annotation of annotations) {
    if (!annotation || annotation.type !== type) continue
    values.add(typeof annotation.description === 'string' ? annotation.description : String(annotation.description))
  }
  return [...values]
}

function errorText(result) {
  const messages = []
  if (Array.isArray(result.errors)) {
    for (const error of result.errors) {
      if (error?.message) messages.push(error.message)
      else if (error?.stack) messages.push(error.stack)
      else if (error?.value) messages.push(String(error.value))
    }
  }
  if (messages.length === 0 && result.error?.message) messages.push(result.error.message)
  return messages.length > 0 ? messages.join('\n') : null
}

function statusOf(result) {
  switch (result.status) {
    case 'passed': return 'passed'
    case 'failed': return 'failed'
    case 'timedOut': return 'failed'
    case 'skipped': return 'skipped'
    case 'interrupted': return 'interrupted'
    default: return 'failed'
  }
}

function kindFor(contentType, name) {
  const type = String(contentType || '')
  const lower = String(name || '').toLowerCase()
  if (type.startsWith('image/')) return 'screenshot'
  if (type.startsWith('video/')) return 'video'
  if (type.includes('zip') || type.includes('trace') || lower.includes('trace')) return 'trace'
  return null
}

function extensionFor(contentType, name) {
  const type = String(contentType || '')
  if (type.includes('png')) return '.png'
  if (type.includes('jpeg') || type.includes('jpg')) return '.jpg'
  if (type.includes('webm')) return '.webm'
  if (type.includes('zip')) return '.zip'
  const match = /\.([A-Za-z0-9]+)$/.exec(String(name || ''))
  return match ? `.${match[1]}` : '.bin'
}

export default class E2EReviewReporter {
  constructor(options = {}) {
    this.options = options || {}
    this.mapping = this.options.mapping || {}
    this.runDir = this.options.runDir || process.env.E2E_REVIEW_RUN_DIR || ''
    if (this.runDir) this.runDir = path.resolve(this.runDir)
    this.disabled = !this.runDir
    if (this.disabled) {
      console.error('[e2e-review] E2E_REVIEW_RUN_DIR is not set; the review reporter is disabled')
    }
    this.plan = null
    this.planLoaded = false
    this.collected = []
    this.runnerErrors = []
    this.titleCounts = new Map()
    this.seenResults = new Map()
    this.ended = false
  }

  onBegin(_config, suite) {
    if (this.disabled) return
    this.loadPlan()
    if (suite && typeof suite.allTests === 'function') {
      for (const test of suite.allTests()) {
        const title = testTitlePath(test).join(' > ')
        this.titleCounts.set(title, (this.titleCounts.get(title) || 0) + 1)
      }
    }
  }

  loadPlan() {
    if (this.planLoaded) return
    this.planLoaded = true
    const planFile = path.join(this.runDir, 'plan.json')
    if (!fs.existsSync(planFile)) return
    try {
      this.plan = normalizePlan(JSON.parse(fs.readFileSync(planFile, 'utf8')))
    } catch (error) {
      this.plan = null
      this.runnerErrors.push(`plan.json is invalid: ${error.message}`)
    }
  }

  annotationsFor(test, result) {
    const annotations = []
    if (Array.isArray(test.annotations)) annotations.push(...test.annotations)
    for (const attemptResult of test.results || []) {
      if (Array.isArray(attemptResult.annotations)) annotations.push(...attemptResult.annotations)
    }
    if (Array.isArray(result.annotations)) annotations.push(...result.annotations)
    return annotations.filter(Boolean)
  }

  mappingFor(test) {
    const id = test.id
    if (id && this.mapping[id] != null) return this.mapping[id]
    const title = testTitlePath(test).join(' > ')
    const project = projectNameOf(test)
    const scoped = `${project}::${title}`
    if (this.mapping[scoped] != null) return this.mapping[scoped]
    if (this.titleCounts.get(title) === 1 && this.mapping[title] != null) return this.mapping[title]
    return null
  }

  resolveIdentity(test, result) {
    const annotations = this.annotationsFor(test, result)
    const title = testTitlePath(test).join(' > ')
    const reviewValues = annotationValues(annotations, REVIEW_ANNOTATION)
    if (reviewValues.length > 1) {
      return { error: `test "${title}" has conflicting ${REVIEW_ANNOTATION} annotations ${reviewValues.map((value) => `"${value}"`).join(', ')}` }
    }
    const key = reviewValues[0] || this.mappingFor(test)
    if (!key) return { error: `test "${title}" has no ${REVIEW_ANNOTATION} annotation or configured mapping` }
    const parts = String(key).split('/')
    if (parts.length !== 2 || !parts.every((part) => ID_RE.test(part))) {
      return { error: `test "${title}" has an invalid ${REVIEW_ANNOTATION} identity "${key}"` }
    }
    const [featureId, scenarioId] = parts
    const instanceValues = annotationValues(annotations, INSTANCE_ANNOTATION)
    if (instanceValues.length > 1) {
      return { error: `test "${title}" has conflicting ${INSTANCE_ANNOTATION} annotations ${instanceValues.map((value) => `"${value}"`).join(', ')}` }
    }
    const instanceId = instanceValues[0] || projectNameOf(test)
    if (!ID_RE.test(String(instanceId))) {
      return { error: `test "${title}" resolved an invalid instance id "${instanceId}"` }
    }
    if (this.plan) {
      const planned = this.plan.scenarios.find((entry) => entry.feature.id === featureId && entry.scenario.id === scenarioId)
      if (!planned) return { error: `test "${title}" resolved to unplanned scenario ${scenarioKey(featureId, scenarioId)}` }
      if (!planned.instanceIds.includes(instanceId)) {
        return { error: `test "${title}" resolved to unplanned instance ${instanceId} for ${scenarioKey(featureId, scenarioId)}` }
      }
    }
    return { featureId, scenarioId, instanceId }
  }

  onTestEnd(test, result) {
    if (this.disabled) return
    const identity = this.resolveIdentity(test, result)
    const title = testTitlePath(test).join(' > ')
    if (identity.error) {
      this.runnerErrors.push(identity.error)
      return
    }
    const attempt = Number.isInteger(result.retry) && result.retry >= 0 ? result.retry : 0
    // One planned scenario x instance is a single logical test; retries are the
    // same identity with distinct attempts. A second result for the same
    // identity and attempt would overwrite the same file, so flag it instead.
    const logicalKey = `${identity.featureId}/${identity.scenarioId}/${identity.instanceId}/attempt-${attempt}`
    const previousTitle = this.seenResults.get(logicalKey)
    if (previousTitle != null) {
      this.runnerErrors.push(
        `duplicate test result for ${identity.featureId}/${identity.scenarioId}/${identity.instanceId} attempt ${attempt}: "${title}" was already recorded by "${previousTitle}"`,
      )
      return
    }
    this.seenResults.set(logicalKey, title)
    const record = {
      schemaVersion: 1,
      featureId: identity.featureId,
      scenarioId: identity.scenarioId,
      instanceId: identity.instanceId,
      attempt,
      status: statusOf(result),
      durationMs: Number.isFinite(result.duration) ? result.duration : null,
      error: statusOf(result) === 'failed' || statusOf(result) === 'interrupted' ? errorText(result) : null,
      source: {
        testFile: relativeTo(process.cwd(), test.location?.file),
        testTitle: title,
      },
      evidence: [],
      collectionErrors: [],
    }
    this.collected.push({ identity, attempt, record, attachments: result.attachments || [] })
  }

  onError(error, workerInfo) {
    if (this.disabled) return
    const label = workerInfo ? `worker ${workerInfo.workerIndex}` : 'runner'
    const text = error?.stack || error?.message || String(error)
    this.runnerErrors.push(`[${label}] ${text}`)
  }

  async flushTestRecords() {
    const testsDir = path.join(this.runDir, 'tests')
    fs.mkdirSync(testsDir, { recursive: true })
    const writtenIdentities = new Set()

    for (const item of this.collected) {
      const { identity, attempt, record, attachments } = item
      writtenIdentities.add(`${identity.featureId}/${identity.scenarioId}/${identity.instanceId}`)
      await this.copyAttachments(item)
      const file = path.join(testsDir, testRecordName(identity.featureId, identity.scenarioId, identity.instanceId, attempt))
      atomicWriteJson(file, record)
    }

    if (this.plan) {
      for (const entry of this.plan.scenarios) {
        for (const instanceId of entry.instanceIds) {
          const key = `${entry.feature.id}/${entry.scenario.id}/${instanceId}`
          if (writtenIdentities.has(key)) continue
          const file = path.join(testsDir, testRecordName(entry.feature.id, entry.scenario.id, instanceId, 0))
          atomicWriteJson(file, {
            schemaVersion: 1,
            featureId: entry.feature.id,
            scenarioId: entry.scenario.id,
            instanceId,
            attempt: 0,
            status: 'not_run',
            durationMs: null,
            error: null,
            source: {},
            evidence: [],
            collectionErrors: [],
          })
        }
      }
    }
  }

  async copyAttachments(item) {
    const { identity, attempt, record, attachments } = item
    const artifactDir = path.join(
      this.runDir,
      'artifacts',
      'tests',
      slug(identity.featureId),
      slug(identity.scenarioId),
      slug(identity.instanceId),
      `attempt-${attempt}`,
    )
    let index = 0
    for (const attachment of attachments) {
      index += 1
      // Recorder-owned review screenshots use the `e2e-review-` prefix and must
      // never be overwritten or duplicated here.
      if (String(attachment.name || '').startsWith(`${REVIEW_ANNOTATION}-`)) continue
      const kind = kindFor(attachment.contentType, attachment.name)
      if (!kind) continue
      try {
        let buffer
        if (attachment.body) {
          buffer = Buffer.isBuffer(attachment.body) ? attachment.body : Buffer.from(attachment.body)
        } else if (attachment.path && fs.existsSync(attachment.path)) {
          buffer = fs.readFileSync(attachment.path)
        } else {
          record.collectionErrors.push(`Attachment "${attachment.name}" has no readable path or body`)
          continue
        }
        const hash = sha256Buffer(buffer)
        const extension = extensionFor(attachment.contentType, attachment.name)
        const filename = `${String(index).padStart(2, '0')}-${slug(attachment.name || kind)}-${hash.slice(0, 16)}${extension}`
        const target = path.join(artifactDir, filename)
        fs.mkdirSync(artifactDir, { recursive: true })
        fs.writeFileSync(target, buffer)
        record.evidence.push({
          kind,
          path: path.relative(this.runDir, target).split(path.sep).join('/'),
          mimeType: attachment.contentType || 'application/octet-stream',
          label: attachment.name || kind,
          sha256: hash,
        })
      } catch (error) {
        record.collectionErrors.push(`Failed to copy attachment "${attachment.name}": ${error.message}`)
      }
    }
  }

  async onEnd(_result) {
    if (this.disabled || this.ended) return
    this.ended = true
    try {
      await this.flushTestRecords()
    } catch (error) {
      this.runnerErrors.push(`Failed to write test records: ${error.message}`)
    }
    atomicWriteJson(path.join(this.runDir, 'runner-errors.json'), {
      schemaVersion: 1,
      errors: this.runnerErrors,
    })
  }
}

export { testRecordName }
