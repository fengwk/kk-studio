import fs from 'node:fs'
import path from 'node:path'
import {
  normalizePlan,
  expandPlan,
  fragmentName,
  scenarioKey,
  atomicWriteJson,
  sha256File,
} from './review-contract.mjs'

const ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]*$/
const REVIEW_ANNOTATION = 'e2e-review'
const INSTANCE_ANNOTATION = 'e2e-review-instance'

function assertSpec(condition, message) {
  if (!condition) throw new Error(`E2E review spec error: ${message}`)
}

function validateIdentity(label, value) {
  assertSpec(typeof value === 'string' && ID_RE.test(value), `${label} must match ${ID_RE}`)
}

function validateText(label, value) {
  assertSpec(typeof value === 'string' && value.trim().length > 0, `${label} must be a non-empty string`)
}

function slug(value) {
  return String(value).replace(/[^A-Za-z0-9._-]+/g, '-').replace(/^-+|-+$/g, '') || 'item'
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

function normalizeCheckpoints(spec) {
  assertSpec(Array.isArray(spec.checkpoints) && spec.checkpoints.length > 0, 'spec.checkpoints must contain at least one checkpoint')
  const map = new Map()
  spec.checkpoints.forEach((checkpoint, index) => {
    validateIdentity('checkpoint.id', checkpoint.id)
    validateText('checkpoint.title', checkpoint.title)
    validateText('checkpoint.expected', checkpoint.expected)
    assertSpec(!map.has(checkpoint.id), `duplicate checkpoint.id ${checkpoint.id}`)
    map.set(checkpoint.id, {
      id: checkpoint.id,
      title: checkpoint.title,
      expected: checkpoint.expected,
      order: Number.isFinite(checkpoint.order) ? checkpoint.order : (index + 1) * 10,
      reviewable: checkpoint.reviewable !== false,
    })
  })
  return map
}

async function buildRecorder({ page, testInfo, runDir, feature, scenario, checkpoints, instanceId, dimensions, attempt, source, options, planMode }) {
  const fragmentsDir = path.join(runDir, 'fragments')
  const artifactDir = path.join(
    runDir,
    'artifacts',
    slug(feature.id),
    slug(scenario.id),
    slug(instanceId),
    `attempt-${attempt}`,
  )
  fs.mkdirSync(fragmentsDir, { recursive: true })
  fs.mkdirSync(artifactDir, { recursive: true })

  function fileFor(checkpointId) {
    return path.join(fragmentsDir, fragmentName(feature.id, scenario.id, checkpointId, instanceId, attempt))
  }

  function baseFragment(checkpoint) {
    return {
      schemaVersion: 1,
      feature: { id: feature.id, title: feature.title },
      scenario: {
        id: scenario.id,
        title: scenario.title,
        ...(scenario.purpose ? { purpose: scenario.purpose } : {}),
      },
      checkpoint: {
        id: checkpoint.id,
        title: checkpoint.title,
        expected: checkpoint.expected,
        order: checkpoint.order,
        reviewable: checkpoint.reviewable,
      },
      instance: { id: instanceId, dimensions: { ...dimensions } },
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
    const screenshotFile = path.join(artifactDir, `${String(checkpoint.order).padStart(4, '0')}-${slug(checkpoint.id)}.png`)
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
      if (!planMode && fragment.context.viewport) {
        fragment.instance.dimensions.viewport = `${fragment.context.viewport.width}x${fragment.context.viewport.height}`
      }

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
      if (!planMode && current.context.viewport) {
        current.instance.dimensions.viewport = `${current.context.viewport.width}x${current.context.viewport.height}`
      }
      atomicWriteJson(file, current)
    }
  }

  return { checkpoint, markRemaining, runDir, instanceId, attempt, planMode }
}

function legacyRecorder({ page, testInfo, spec, options, runDir }) {
  assertSpec(spec && typeof spec === 'object', 'spec must be an object')
  assertSpec(spec.feature && spec.scenario, 'spec.feature and spec.scenario are required')
  validateIdentity('feature.id', spec.feature.id)
  validateText('feature.title', spec.feature.title)
  validateIdentity('scenario.id', spec.scenario.id)
  validateText('scenario.title', spec.scenario.title)

  const checkpoints = normalizeCheckpoints(spec)
  const key = scenarioKey(spec.feature.id, spec.scenario.id)
  ensureReviewAnnotation(testInfo, key)

  const projectName = testInfo.project?.name || 'default'
  const instanceId = resolveInstanceId(testInfo, options.instanceId, ID_RE.test(projectName) ? projectName : slug(projectName))
  const viewport = page.viewportSize?.() || null
  const dimensions = {
    project: projectName,
    ...(viewport ? { viewport: `${viewport.width}x${viewport.height}` } : {}),
    ...(options.dimensions || {}),
  }
  const attempt = currentAttempt(testInfo)
  const source = sourceOf(testInfo)

  return buildRecorder({
    page,
    testInfo,
    runDir,
    feature: { id: spec.feature.id, title: spec.feature.title },
    scenario: {
      id: spec.scenario.id,
      title: spec.scenario.title,
      ...(spec.scenario.purpose ? { purpose: spec.scenario.purpose } : {}),
    },
    checkpoints,
    instanceId,
    dimensions,
    attempt,
    source,
    options,
    planMode: false,
  })
}

function planRecorder({ page, testInfo, spec, options, runDir }) {
  const parts = String(spec).split('/')
  assertSpec(parts.length === 2 && ID_RE.test(parts[0]) && ID_RE.test(parts[1]), `plan spec must be 'featureId/scenarioId', got "${spec}"`)
  const [featureId, scenarioId] = parts
  const key = scenarioKey(featureId, scenarioId)

  const planFile = path.join(runDir, 'plan.json')
  assertSpec(fs.existsSync(planFile), `plan.json is missing under ${runDir}`)
  const plan = normalizePlan(JSON.parse(fs.readFileSync(planFile, 'utf8')))
  const plannedScenario = plan.scenarios.find((entry) => entry.feature.id === featureId && entry.scenario.id === scenarioId)
  assertSpec(plannedScenario, `scenario ${key} is not declared in plan.json`)

  const projectName = testInfo.project?.name || 'default'
  const instanceId = resolveInstanceId(testInfo, options.instanceId, projectName)
  assertSpec(plannedScenario.instanceIds.includes(instanceId), `instance ${instanceId} is not planned for ${key}`)

  const plannedInstance = plan.instances.find((entry) => entry.id === instanceId)
  assertSpec(plannedInstance, `instance ${instanceId} is not declared in plan.json`)

  ensureReviewAnnotation(testInfo, key)

  const attempt = currentAttempt(testInfo)
  const source = sourceOf(testInfo)
  const checkpoints = new Map()
  for (const checkpoint of expandPlan(plan)) {
    if (checkpoint.feature.id !== featureId) continue
    if (checkpoint.scenario.id !== scenarioId) continue
    if (checkpoint.instance.id !== instanceId) continue
    checkpoints.set(checkpoint.checkpoint.id, checkpoint.checkpoint)
  }
  assertSpec(checkpoints.size > 0, `planned scenario ${key} has no checkpoints`)

  return buildRecorder({
    page,
    testInfo,
    runDir,
    feature: { id: featureId, title: plannedScenario.feature.title },
    scenario: {
      id: scenarioId,
      title: plannedScenario.scenario.title,
      ...(plannedScenario.scenario.purpose ? { purpose: plannedScenario.scenario.purpose } : {}),
    },
    checkpoints,
    instanceId,
    // Planned dimensions are the source of truth; observed viewport is only
    // recorded in context and must not overwrite planned dimensions.
    dimensions: { ...plannedInstance.dimensions },
    attempt,
    source,
    options,
    planMode: true,
  })
}

export async function createPlaywrightReview(page, testInfo, spec, options = {}) {
  const runDirValue = options.runDir || process.env.E2E_REVIEW_RUN_DIR
  assertSpec(runDirValue, 'set E2E_REVIEW_RUN_DIR or pass options.runDir')
  const runDir = path.resolve(runDirValue)
  assertSpec(fs.existsSync(path.join(runDir, 'run.json')), `run.json is missing under ${runDir}`)
  assertSpec(page, 'page is required')
  assertSpec(testInfo, 'testInfo is required')

  if (typeof spec === 'string') {
    return planRecorder({ page, testInfo, spec, options, runDir })
  }
  return legacyRecorder({ page, testInfo, spec, options, runDir })
}
