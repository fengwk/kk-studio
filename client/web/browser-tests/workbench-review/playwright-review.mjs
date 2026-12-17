import fs from 'node:fs'
import path from 'node:path'
import {
  normalizePlan,
  ID_RE,
  SCHEMA_VERSION,
  fragmentName,
  scenarioKey,
  atomicWriteJson,
  sha256File,
} from './review-contract.mjs'

const REVIEW_ANNOTATION = 'e2e-review'
const INSTANCE_ANNOTATION = 'e2e-review-instance'

function assertSpec(condition, message) {
  if (!condition) throw new Error(`E2E review spec error: ${message}`)
}

function validateIdentity(label, value) {
  assertSpec(typeof value === 'string' && ID_RE.test(value), `${label} must match ${ID_RE}`)
}

function errorText(error) {
  if (error == null) return null
  if (error instanceof Error) return error.stack || error.message
  return String(error)
}

function annotationList(testInfo) {
  if (!Array.isArray(testInfo.annotations)) testInfo.annotations = []
  return testInfo.annotations
}

// Resolve a single annotation description for a type. Duplicate annotations
// with conflicting descriptions are rejected instead of silently picking the
// first one with `.find`.
function resolveAnnotation(testInfo, type) {
  const descriptions = new Set()
  for (const annotation of annotationList(testInfo)) {
    if (!annotation || annotation.type !== type) continue
    descriptions.add(typeof annotation.description === 'string' ? annotation.description : String(annotation.description))
  }
  assertSpec(
    descriptions.size <= 1,
    `conflicting ${type} annotations: ${[...descriptions].map((value) => `"${value}"`).join(', ')}`,
  )
  return descriptions.size === 1 ? [...descriptions][0] : null
}

function ensureReviewAnnotation(testInfo, key) {
  const existing = resolveAnnotation(testInfo, REVIEW_ANNOTATION)
  if (existing != null) {
    assertSpec(existing === key, `existing ${REVIEW_ANNOTATION} annotation "${existing}" does not match "${key}"`)
  } else {
    annotationList(testInfo).push({ type: REVIEW_ANNOTATION, description: key })
  }
}

// Resolve the instance identity used for fragments. A caller-supplied
// options.instanceId must agree with a declared e2e-review-instance annotation;
// when no annotation exists the annotation is written so the reporter (which
// prefers the annotation and otherwise falls back to the project name) resolves
// the same identity. Conflicting duplicates are rejected.
function resolveInstanceId(testInfo, explicitInstanceId, fallbackInstanceId) {
  let annotated = resolveAnnotation(testInfo, INSTANCE_ANNOTATION)
  if (explicitInstanceId != null) {
    validateIdentity('options.instanceId', explicitInstanceId)
    assertSpec(
      annotated == null || annotated === explicitInstanceId,
      `options.instanceId "${explicitInstanceId}" conflicts with existing ${INSTANCE_ANNOTATION} annotation "${annotated}"`,
    )
    if (annotated == null) {
      annotationList(testInfo).push({ type: INSTANCE_ANNOTATION, description: explicitInstanceId })
      annotated = explicitInstanceId
    }
  }
  const instanceId = explicitInstanceId || annotated || fallbackInstanceId
  validateIdentity('instance.id', instanceId)
  return instanceId
}

async function pageContext(page, testInfo) {
  let pageTitle = ''
  try { pageTitle = await page.title() } catch {}
  let url = ''
  try { url = page.url() } catch {}
  let viewport = null
  try { viewport = page.viewportSize() } catch {}
  return {
    url,
    pageTitle,
    viewport,
    project: testInfo.project?.name || '',
  }
}

function currentAttempt(testInfo) {
  return Number.isInteger(testInfo.retry) && testInfo.retry >= 0 ? testInfo.retry : 0
}

function sourceOf(testInfo) {
  return {
    testFile: testInfo.file ? path.relative(process.cwd(), testInfo.file).split(path.sep).join('/') : '',
    testTitle: typeof testInfo.titlePath === 'function' ? testInfo.titlePath().join(' > ') : (testInfo.title || ''),
  }
}

export async function createPlaywrightReview(page, testInfo, spec, options = {}) {
  assertSpec(typeof spec === 'string', 'plan spec must be a string')
  const parts = spec.split('/')
  assertSpec(parts.length === 2 && parts.every((id) => ID_RE.test(id)), `plan spec must be 'featureId/scenarioId', got "${spec}"`)
  const runDirValue = options.runDir || process.env.E2E_REVIEW_RUN_DIR
  assertSpec(runDirValue, 'set E2E_REVIEW_RUN_DIR or pass options.runDir')
  const runDir = path.resolve(runDirValue)
  assertSpec(fs.existsSync(path.join(runDir, 'run.json')), `run.json is missing under ${runDir}`)
  assertSpec(page, 'page is required')
  assertSpec(testInfo, 'testInfo is required')

  const planFile = path.join(runDir, 'plan.json')
  assertSpec(fs.existsSync(planFile), `plan.json is missing under ${runDir}`)
  const plan = normalizePlan(JSON.parse(fs.readFileSync(planFile, 'utf8')))
  const planned = plan.scenarios.find((entry) => scenarioKey(entry.feature.id, entry.scenario.id) === spec)
  assertSpec(planned, `scenario ${spec} is not declared in plan.json`)
  const instanceId = resolveInstanceId(testInfo, options.instanceId, testInfo.project?.name || 'default')
  assertSpec(planned.instanceIds.includes(instanceId), `instance ${instanceId} is not planned for ${spec}`)
  const instance = plan.instances.find((entry) => entry.id === instanceId)
  ensureReviewAnnotation(testInfo, spec)

  const { feature, scenario } = planned
  const checkpoints = new Map(planned.checkpoints.map((checkpoint) => [checkpoint.id, checkpoint]))
  const attempt = currentAttempt(testInfo)
  const source = sourceOf(testInfo)
  const fragmentsDir = path.join(runDir, 'fragments')
  const artifactDir = path.join(
    runDir,
    'artifacts',
    feature.id,
    scenario.id,
    instanceId,
    `attempt-${attempt}`,
  )
  fs.mkdirSync(fragmentsDir, { recursive: true })
  fs.mkdirSync(artifactDir, { recursive: true })

  function fileFor(checkpointId) {
    return path.join(fragmentsDir, fragmentName(feature.id, scenario.id, checkpointId, instanceId, attempt))
  }

  function baseFragment(checkpoint) {
    return {
      schemaVersion: SCHEMA_VERSION,
      feature,
      scenario,
      checkpoint,
      instance,
      attempt,
      execution: { status: 'not_run', durationMs: null, error: null },
      context: {},
      source,
      evidence: [],
      collectionErrors: [],
    }
  }

  // Pre-register planned checkpoints as not_run. Never overwrite a checkpoint
  // identity that already recorded a completed (non-not_run) result.
  for (const checkpoint of checkpoints.values()) {
    const file = fileFor(checkpoint.id)
    if (fs.existsSync(file)) {
      try {
        const existing = JSON.parse(fs.readFileSync(file, 'utf8'))
        if (existing?.execution?.status && existing.execution.status !== 'not_run') continue
      } catch {}
    }
    atomicWriteJson(file, baseFragment(checkpoint))
  }

  let running = false
  const executed = new Set()

  async function captureEvidence(fragment, checkpoint, captureOptions) {
    const shouldCapture = checkpoint.reviewable && captureOptions.screenshot !== false
    if (!shouldCapture) return
    const screenshotFile = path.join(artifactDir, `${String(checkpoint.order).padStart(4, '0')}-${checkpoint.id}.png`)
    try {
      await page.screenshot({
        path: screenshotFile,
        fullPage: captureOptions.fullPage ?? options.fullPage ?? false,
        animations: captureOptions.animations ?? 'disabled',
        timeout: captureOptions.timeout ?? options.screenshotTimeout ?? 10000,
      })
      const rel = path.relative(runDir, screenshotFile).split(path.sep).join('/')
      fragment.evidence.push({
        kind: 'screenshot',
        path: rel,
        mimeType: 'image/png',
        label: checkpoint.title,
        sha256: sha256File(screenshotFile),
      })
      if (options.attachToPlaywright !== false && typeof testInfo.attach === 'function') {
        try {
          await testInfo.attach(`${REVIEW_ANNOTATION}-${checkpoint.id}`, { path: screenshotFile, contentType: 'image/png' })
        } catch (error) {
          fragment.collectionErrors.push(`Playwright attachment failed: ${errorText(error)}`)
        }
      }
    } catch (error) {
      fragment.collectionErrors.push(`Screenshot failed: ${errorText(error)}`)
    }
  }

  async function checkpoint(checkpointId, body, captureOptions = {}) {
    assertSpec(!running, 'review.checkpoint calls must not overlap inside one scenario recorder')
    const checkpointSpec = checkpoints.get(checkpointId)
    assertSpec(checkpointSpec, `unknown checkpoint ${checkpointId}`)
    assertSpec(!executed.has(checkpointId), `checkpoint ${checkpointId} already executed in attempt ${attempt}`)
    assertSpec(typeof body === 'function', 'checkpoint body must be a function')
    const fragmentFile = fileFor(checkpointId)
    // A different recorder may share this test identity/attempt (for example a
    // second call to createPlaywrightReview). The in-memory `executed` set is
    // per-recorder, so also consult the persisted fragment: never overwrite a
    // completed, failed, blocked, skipped or interrupted result.
    if (fs.existsSync(fragmentFile)) {
      let persistedStatus = null
      try {
        persistedStatus = JSON.parse(fs.readFileSync(fragmentFile, 'utf8'))?.execution?.status || null
      } catch {}
      assertSpec(
        persistedStatus == null || persistedStatus === 'not_run',
        `checkpoint ${checkpointId} already recorded status "${persistedStatus}" for attempt ${attempt}; refusing to overwrite`,
      )
    }
    running = true
    const startedAt = Date.now()
    let thrown = null
    let didThrow = false
    try {
      // Write an interrupted fragment before running the body so an abrupt
      // process close cannot leave the checkpoint looking passed.
      const interrupted = baseFragment(checkpointSpec)
      interrupted.execution = { status: 'interrupted', durationMs: null, error: null }
      atomicWriteJson(fragmentFile, interrupted)

      try {
        await body()
      } catch (error) {
        didThrow = true
        thrown = error
      }

      const fragment = baseFragment(checkpointSpec)
      fragment.execution = {
        status: didThrow ? 'failed' : 'passed',
        durationMs: Date.now() - startedAt,
        error: didThrow ? (errorText(thrown) ?? String(thrown)) : null,
      }
      fragment.context = await pageContext(page, testInfo)

      await captureEvidence(fragment, checkpointSpec, captureOptions)
      atomicWriteJson(fragmentFile, fragment)
    } finally {
      executed.add(checkpointId)
      running = false
    }
    if (didThrow) throw thrown
  }

  async function markRemaining(status, reason = null) {
    assertSpec(['blocked', 'skipped', 'interrupted'].includes(status), 'markRemaining status must be blocked, skipped, or interrupted')
    for (const checkpointSpec of checkpoints.values()) {
      if (executed.has(checkpointSpec.id)) continue
      const file = fileFor(checkpointSpec.id)
      const current = JSON.parse(fs.readFileSync(file, 'utf8'))
      if (current.execution?.status !== 'not_run') continue
      current.execution = { status, durationMs: null, error: reason ? String(reason) : null }
      current.context = await pageContext(page, testInfo)
      atomicWriteJson(file, current)
    }
  }

  return { checkpoint, markRemaining, runDir, instanceId, attempt }
}
