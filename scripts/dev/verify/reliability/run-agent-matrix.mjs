#!/usr/bin/env node

import { randomUUID } from 'node:crypto'
import path from 'node:path'
import { stripVTControlCharacters } from 'node:util'
import { fileURLToPath, pathToFileURL } from 'node:url'

import { parseArgs, formatCaseList, selectCases, usage } from './cli.mjs'
import { DockerCaseHarness, summarizeCommand } from './docker-case.mjs'
import {
  CASE_TIMEOUT_MS,
  ENVIRONMENT_CAPABILITY_IDS,
  MODELS,
  TOOL_NAMES,
  VARIANT,
  WRITE_PROOF_META,
  WRITE_PROOF_PATH,
  buildSystemPrompt,
  buildUserPrompt,
  casePromptSummary,
  sha256,
} from './matrix.mjs'
import {
  ReliabilityError,
  aggregateUsage,
  assertStatusAllowlist,
  extractDurableTrace,
  validateAnswerOracle,
  validateToolPolicy,
} from './policy.mjs'
import {
  createRunDirectory,
  publishLatest,
  writeCaseArtifacts,
  writeCaseResult,
  writeSummaryAndReport,
} from './report.mjs'
import { assert, assertDecimalVersion, canonicalId, listResults, cid, createHttpClient, HttpError } from '../e2e/lib/http.mjs'
import {
  assertChatSpaceSessionPlacement,
  assertRootYoloEnabled,
  archiveChatSpace,
  createChatSpaceSession,
  deleteChatSpaceSession,
  getThreadSnapshot,
  listEnvironments,
  setThreadYolo,
  stopThread,
  submitTurn,
  waitForQuiescentThread,
} from '../e2e/lib/harness.mjs'
import { REPO_ROOT } from '../../lib/repo-root.mjs'

const __filename = fileURLToPath(import.meta.url)
const __dirname = path.dirname(__filename)

export async function main(argv = process.argv.slice(2)) {
  let args
  try {
    args = parseArgs(argv, { cwd: REPO_ROOT })
  } catch (error) {
    console.error(`ERROR: ${error.message}`)
    console.error(usage())
    return 2
  }
  if (args.help) {
    console.log(usage())
    return 0
  }
  if (args.list) {
    console.log(formatCaseList(selectCases(args)))
    return 0
  }

  const selectedCases = selectCases(args)
  const startedAt = new Date().toISOString()
  const runId = createRunId()
  const runDir = createRunDirectory(args.reportRoot, runId)
  const systemPrompt = buildSystemPrompt()
  const systemPromptMeta = {
    byteLength: Buffer.byteLength(systemPrompt),
    sha256: sha256(systemPrompt),
  }
  const http = createHttpClient({ baseUrl: args.baseUrl, origin: new URL(args.baseUrl).origin })
  const ctx = {
    baseUrl: args.baseUrl,
    request: http.request,
    call(method, requestPath, body, timeoutMs, headers) {
      return http.request(requestPath, { method, headers, body, timeoutMs })
    },
  }
  const docker = new DockerCaseHarness({ repoRoot: REPO_ROOT })
  const results = []
  const agents = new Map()
  let preflight = null
  let runError = null

  try {
    await http.login('kkstudio', 'kkstudio')
    preflight = await validatePreflight(ctx, args.daemonEnv)
    const selectedModelRefs = new Set(selectedCases.map((testCase) => testCase.model.ref))
    for (const model of MODELS.filter((candidate) => selectedModelRefs.has(candidate.ref))) {
      const agent = await createTemporaryAgent(ctx, model, systemPrompt, runId)
      agents.set(model.ref, agent)
    }

    let incurredCost = 0
    let costAccountingBlocked = false
    for (const testCase of selectedCases) {
      if (costAccountingBlocked || incurredCost >= args.maxCostUsd) {
        const reason = costAccountingBlocked
          ? 'prior started case has no trustworthy durable cost metadata'
          : 'cost cap reached before case start'
        const skipped = skippedResult(testCase, 'cost-cap', reason)
        results.push(skipped)
        writeCaseResult(runDir, skipped)
        continue
      }
      const result = await executeCase({
        ctx,
        docker,
        runDir,
        testCase,
        agent: agents.get(testCase.model.ref),
        daemonEnv: args.daemonEnv,
        environmentId: preflight.environment.id,
      })
      results.push(result)
      if (result.metrics?.costTotal != null) {
        incurredCost += result.metrics.costTotal
      }
      if (result.turnStarted && !result.costKnown) costAccountingBlocked = true
      writeCaseResult(runDir, result)
    }
  } catch (error) {
    runError = error
    const completed = new Set(results.map((result) => result.id))
    for (const testCase of selectedCases) {
      if (completed.has(testCase.id)) continue
      const skipped = skippedResult(testCase, 'setup', `run setup failed: ${error.message}`)
      results.push(skipped)
      writeCaseResult(runDir, skipped)
    }
  } finally {
    for (const agent of [...agents.values()].reverse()) {
      try {
        await deleteAgent(ctx, agent)
      } catch (error) {
        runError ??= error
      }
    }
  }

  const finishedAt = new Date().toISOString()
  const summary = writeSummaryAndReport({
    runDir,
    runId,
    selectedCases,
    results,
    startedAt,
    finishedAt,
    args,
    preflight,
    runError,
    systemPromptMeta,
  })
  publishLatest(args.reportRoot, runDir, runId)
  console.log(`Agent reliability report: ${path.join(runDir, 'report.md')}`)
  const costUsdText =
    summary.usage.costTotal != null ? summary.usage.costTotal.toFixed(6) : 'unknown'
  console.log(
    `Result: ${summary.status.toUpperCase()} pass=${summary.totals.pass} fail=${summary.totals.fail} skip=${summary.totals.skip} costUsd=${costUsdText}`,
  )
  return summary.status === 'pass' ? 0 : 1
}

async function validatePreflight(ctx, daemonEnv) {
  const [providersResponse, modelsResponse, toolsResponse, environments] = await Promise.all([
    ctx.call('GET', '/api/platform/providers'),
    ctx.call('GET', '/api/platform/models'),
    ctx.call('GET', '/api/platform/tools'),
    listEnvironments(ctx),
  ])
  const providers = listResults(providersResponse.json)
  const models = listResults(modelsResponse.json)
  const toolCatalog = toolsResponse.json
  assert(
    Array.isArray(toolCatalog),
    `expected tool catalog array: ${JSON.stringify(toolsResponse.json)}`,
  )

  const provider = providers.find((candidate) => candidate.name === 'minimax')
  assert(provider, 'required provider is missing: minimax')
  assert(provider.credential?.configured === true, 'required provider is not configured: minimax')
  const checkedModels = []
  for (const expected of MODELS) {
    const model = models.find(
      (candidate) =>
        candidate.providerName === expected.providerName && candidate.name === expected.modelName,
    )
    assert(model, `required model is missing: ${expected.ref}`)
    assert(model.config?.abilities?.tools === true, `model lacks tools ability: ${expected.ref}`)
    assert(model.config?.abilities?.reasoning === true, `model lacks reasoning ability: ${expected.ref}`)
    assert(
      model.config?.variants?.some((variant) => variant.id === VARIANT),
      `model lacks required high variant: ${expected.ref}`,
    )
    checkedModels.push(expected.ref)
  }

  const environment = environments.find((candidate) => candidate.name === daemonEnv)
  assert(environment, `required Environment is missing: ${daemonEnv}`)
  assert(
    environment.status === 'READY',
    `required Environment is not READY: ${daemonEnv}`,
  )
  const environmentCapabilities = new Set(
    (environment.capabilities ?? []).filter(({ enabled }) => enabled === true).map(({ name }) => name),
  )
  const catalogByName = new Map(toolCatalog.map((tool) => [tool.name, tool]))
  for (let index = 0; index < TOOL_NAMES.length; index += 1) {
    const toolName = TOOL_NAMES[index]
    assert(
      catalogByName.has(toolName),
      `tool catalog is missing model-visible tool name: ${toolName}`,
    )
    assert(
      environmentCapabilities.has(ENVIRONMENT_CAPABILITY_IDS[index]),
      `Environment lacks required capability: ${ENVIRONMENT_CAPABILITY_IDS[index]}`,
    )
  }
  return {
    provider: { name: 'minimax', configured: true },
    models: checkedModels,
    environment: { id: environment.id, name: daemonEnv, status: 'READY' },
    toolNames: [...TOOL_NAMES],
  }
}

async function createTemporaryAgent(ctx, model, systemPrompt, runId) {
  const suffix = runId.replace(/[^a-z0-9]/g, '').slice(-12)
  const name = `reliability-${model.key}-${suffix}`
  const { json: models } = await ctx.call('GET', '/api/platform/models')
  const catalogModel = models.find((candidate) => candidate.name === model.modelName)
  assert(catalogModel, `Model ${model.modelName} is not in the Catalog`)
  const body = {
    name,
    description: 'Temporary Docker reliability matrix agent.',
    systemPrompt,
    driver: 'builtin',
    defaultModelId: catalogModel.id,
    variant: VARIANT,
    tools: [...TOOL_NAMES],
    skillIds: [],
    useProjectSkills: false,
    allowDelegation: false,
    subagentIds: [],
    launchArgs: [],
  }
  const { status, json } = await ctx.call('POST', '/api/platform/agents', body)
  assert(status === 201, `create Agent status ${status}`)
  const agent = json
  assert(agent?.name === name, `created Agent identity mismatch: ${JSON.stringify(agent)}`)
  assert(agent.systemPrompt === systemPrompt, 'created Agent systemPrompt mismatch')
  for (const field of ['driver', 'defaultModelId', 'variant', 'tools', 'skillIds', 'useProjectSkills', 'allowDelegation', 'subagentIds', 'launchArgs']) {
    assert(
      JSON.stringify(agent[field]) === JSON.stringify(body[field]),
      `created Agent ${field} mismatch: ${JSON.stringify(agent[field])}`,
    )
  }
  return agent
}

async function deleteAgent(ctx, agent) {
  await ctx.call(
    'DELETE',
    `/api/platform/agents/${agent.id}?expectedVersion=${encodeURIComponent(agent.version)}`,
  )
}

async function executeCase({ ctx, docker, runDir, testCase, agent, daemonEnv, environmentId }) {
  const startedAt = new Date().toISOString()
  const result = baseResult(testCase, startedAt)
  const artifacts = {}
  let space = null
  let sessionId = null
  let threadId = null
  let controlId = null
  let stopAttempted = false
  const stopTurn = async () => {
    stopAttempted = true
    try {
      await stopReliabilityTurn(ctx, threadId, controlId)
    } catch (error) {
      artifacts['cleanup-error'] = `stop Thread ${threadId}: ${error.message}`
    }
  }
  let latestSnapshot = null
  let primaryError = null

  try {
    artifacts.precheck = await prepareCase(docker, testCase)
    result.tests.precheck =
      testCase.taskClass === 'repair' ? 'expected-fail-confirmed' : 'clean-read-only'

    space = await createReliabilitySpace(ctx, testCase)
    const accepted = await createReliabilitySession(ctx, {
      spaceId: space.id,
      testCase,
      agent,
      environmentId,
    })
    sessionId = accepted.sessionId
    threadId = accepted.threadId
    await assertChatSpaceSessionPlacement(ctx, space.id, sessionId, { environmentId, cwd: testCase.casePath })
    controlId = await startReliabilityTurn(ctx, accepted, testCase, agent, result)
    const thread = await setThreadYolo(ctx, threadId, { controlId, yoloEnabled: true })
    assertThreadSettings(thread, threadId, testCase, agent)

    try {
      await waitForQuiescentThread(ctx, threadId, {
        timeoutMs: CASE_TIMEOUT_MS,
        intervalMs: 1000,
      })
      latestSnapshot = await getThreadSnapshot(ctx, threadId)
    } catch (error) {
      primaryError = new ReliabilityError('model', `model turn did not become quiescent: ${error.message}`)
      await stopTurn()
      latestSnapshot = await bestEffortSnapshot(ctx, threadId)
    }

    if (latestSnapshot) {
      try {
        const traceData = extractDurableTrace(latestSnapshot.entries)
        artifacts.trace = {
          caseId: testCase.id,
          model: testCase.model.ref,
          variant: VARIANT,
          prompt: casePromptSummary(testCase),
          events: traceData.trace,
          writeDiagnostics: traceData.writeDiagnostics,
          finalText: traceData.finalTextSummary,
          usage: traceData.usage,
        }
        result.metrics = traceData.usage
        result.costKnown = traceData.costKnown
        result.toolOrder = traceData.toolCalls.map((call) => call.toolName)
        result.toolCounts = countTools(result.toolOrder)

        if (!primaryError) {
          const answerOracle = assessCompletedAnswer(testCase, latestSnapshot.entries, traceData.finalText)
          artifacts.trace.answerOracle = answerOracle
          validateToolPolicy(testCase, traceData)
          if (answerOracle.status === 'fail') {
            throw new ReliabilityError(answerOracle.category, answerOracle.message)
          }
        }
      } catch (error) {
        primaryError ??= normalizeError(error, 'oracle')
      }
    } else if (!primaryError) {
      primaryError = new ReliabilityError('model', 'no durable snapshot was available after the turn')
    }

    try {
      artifacts.postcheck = await postcheckCase(docker, testCase, artifacts.precheck)
      artifacts['git-diff-summary'] = artifacts.postcheck.gitDiff
      result.tests.postcheck = 'pass'
      result.tests.diffCheck = 'pass'
    } catch (error) {
      result.tests.postcheck = 'fail'
      if (error?.details?.gitDiff) artifacts['git-diff-summary'] = error.details.gitDiff
      primaryError ??= normalizeError(error, 'postcheck')
    }

    if (primaryError) throw primaryError
    result.status = 'pass'
  } catch (error) {
    const normalized = normalizeError(
      error,
      result.turnStarted ? 'model' : 'setup',
    )
    if (result.turnStarted && !latestSnapshot && !stopAttempted) await stopTurn()
    if (artifacts.precheck && !artifacts.postcheck) {
      try {
        artifacts.postcheck = await postcheckCase(docker, testCase, artifacts.precheck)
        artifacts['git-diff-summary'] = artifacts.postcheck.gitDiff
        result.tests.postcheck = 'pass'
        result.tests.diffCheck = 'pass'
      } catch (postcheckError) {
        result.tests.postcheck = 'fail'
        if (postcheckError?.details?.gitDiff) {
          artifacts['git-diff-summary'] = postcheckError.details.gitDiff
        }
      }
    }
    result.status = 'fail'
    result.failureCategory = normalized.category
    result.error = normalized.message
    result.errorDetails = normalized.details
  } finally {
    if (result.turnStarted && !latestSnapshot) {
      if (!stopAttempted) await stopTurn()
      latestSnapshot = await bestEffortSnapshot(ctx, threadId)
    }
    if (latestSnapshot && !artifacts.trace) {
      try {
        const traceData = extractDurableTrace(latestSnapshot.entries)
        artifacts.trace = {
          caseId: testCase.id,
          model: testCase.model.ref,
          variant: VARIANT,
          prompt: casePromptSummary(testCase),
          events: traceData.trace,
          writeDiagnostics: traceData.writeDiagnostics,
          finalText: traceData.finalTextSummary,
          usage: traceData.usage,
        }
        result.metrics = traceData.usage
        result.costKnown = traceData.costKnown
        result.toolOrder = traceData.toolCalls.map((call) => call.toolName)
        result.toolCounts = countTools(result.toolOrder)
      } catch {
        // Preserve the primary failure while still attempting cleanup.
      }
    }
    if (space?.id) {
      try {
        if (sessionId) await deleteChatSpaceSession(ctx, space.id, sessionId)
        await archiveChatSpace(ctx, space.id)
      } catch (error) {
        if (result.status !== 'fail') {
          result.status = 'fail'
          result.failureCategory = 'setup'
          result.error = `Chat Space cleanup failed: ${error.message}`
        }
      }
    }
  }

  result.finishedAt = new Date().toISOString()
  result.durationMs = new Date(result.finishedAt) - new Date(result.startedAt)
  writeCaseArtifacts(runDir, testCase.id, {
    'trace.json': artifacts.trace ?? emptyTrace(testCase),
    'precheck.json': artifacts.precheck ?? { status: 'not-completed' },
    'postcheck.json': artifacts.postcheck ?? { status: 'not-completed' },
    'git-diff-summary.json': artifacts['git-diff-summary'] ?? { status: 'not-collected' },
    ...(artifacts['cleanup-error'] && { 'cleanup-error.json': { message: artifacts['cleanup-error'] } }),
  })
  return result
}

function matchesSeedDiff(anchor, lines) {
  // Match the changed array values, not Vitest's source coordinates or temporary root.
  const values = lines.filter((line) => /^[+-]?\s*"/.test(line))
    .map((line) => line.replace(/^([+-])\s*/, '$1').replace(/,$/, ''))
  if (anchor === 'pi') {
    return values.join(' ') === '"6" "4" "5" +"6" "7" "8"'
  }
  const root = values[3]?.match(/^"(\/.+\/pkg)"$/)?.[1]
  return anchor === 'pi-base' && values.length === 4 && root !== undefined
    && values[0] === '"--"' && values[1] === `-"${root}/src/*.ts"` && values[2] === `+"${root}/*/src/*.ts"`
}

export async function prepareCase(docker, testCase) {
  const reset = summarizeCommand(await docker.reset(testCase))
  const initialStatusResult = await docker.gitStatus(testCase)
  assertCommandSuccess(initialStatusResult, 'initial git status')
  if (initialStatusResult.stdout.trim()) {
    throw new ReliabilityError('setup', `reset case is dirty: ${initialStatusResult.stdout}`)
  }
  const precheck = {
    reset,
    dependencyInstall: null,
    initialStatus: '',
    baselineSource: null,
    seededSource: null,
    targetTest: null,
  }
  if (testCase.taskClass !== 'repair') return precheck

  precheck.dependencyInstall = summarizeCommand(await docker.installDependencies(testCase))
  const afterDeps = await docker.gitStatus(testCase)
  assertCommandSuccess(afterDeps, 'post-dependency git status')
  if (afterDeps.stdout.trim()) {
    throw new ReliabilityError('setup', `dependency install dirtied case: ${afterDeps.stdout}`)
  }

  const baseline = await docker.inspectFiles(testCase, [
    {
      path: testCase.sourcePath,
      needles: [testCase.correctSnippet, testCase.defectSnippet],
    },
  ])
  const baselineSource = requiredFile(baseline, testCase.sourcePath, 'setup')
  if (
    baselineSource.counts[testCase.correctSnippet] !== 1
    || baselineSource.counts[testCase.defectSnippet] !== 0
  ) {
    throw new ReliabilityError('setup', 'source baseline does not contain the exact expected snippet')
  }
  // Establish that the same target passes before changing the single source snippet.
  const baselineTest = await docker.runTargetTest(testCase)
  if (baselineTest.code !== 0 || baselineTest.timedOut || baselineTest.signal) {
    throw new ReliabilityError('setup', 'repair target did not pass on the clean baseline')
  }
  precheck.baselineSource = baselineSource
  precheck.seededSource = await docker.seedDefect(testCase)

  const seededStatus = await docker.gitStatus(testCase)
  assertCommandSuccess(seededStatus, 'seeded git status')
  assertStatusAllowlist(
    seededStatus.stdout,
    { [testCase.sourcePath]: [' M', 'M ', 'MM'] },
    { required: [testCase.sourcePath] },
  )
  const targetTest = await docker.runTargetTest(testCase)
  precheck.targetTest = summarizeCommand(targetTest)
  const target = RegExp.escape(testCase.targetTestArgs.at(-1))
  const title = testCase.anchor === 'pi'
    ? 'buildSessionContext > with compaction > buildContextEntries returns compaction-aware entries including custom entries'
    : 'createFindToolDefinition native fd path > uses full-path matching for slash patterns and relativizes fd output'
  const header = `${testCase.targetTestArgs.at(-1)} > ${title}`
  const frame = new RegExp(`^(?:❯|at) +(?:.*[/ (])?${target}:\\d+:\\d+`)
  const assertion = [targetTest.stdout, targetTest.stderr].some((output) => {
    const records = stripVTControlCharacters(output).split(/^[ \t]*FAIL[ \t]+/m).slice(1)
    return records.some((record) => {
      const [name, error, ...details] = record.split(/\r?\n/).map((line) => line.trim())
      if (name !== header || !/^AssertionError:/.test(error)) return false
      // Only the first frame belongs to the assertion; later frames may just be callers.
      const origin = details.findIndex((line) => /^(?:❯ |at |\w*Error:)/.test(line))
      return frame.test(details[origin]) && matchesSeedDiff(testCase.anchor, details.slice(0, origin))
    })
  })
  if (targetTest.code !== 1 || targetTest.timedOut || targetTest.signal || !assertion) {
    throw new ReliabilityError('setup', 'repair seed did not produce a target assertion failure')
  }
  return precheck
}

async function postcheckCase(docker, testCase, precheck) {
  const status = await docker.gitStatus(testCase)
  assertCommandSuccess(status, 'postcheck git status', 'postcheck')
  if (testCase.taskClass === 'investigate') {
    assertStatusAllowlist(status.stdout, {})
    return {
      status: 'pass',
      gitStatus: '',
      targetTest: null,
      diffCheck: null,
      source: null,
      writeProof: null,
      gitDiff: { exitCode: 0, output: '', note: 'read-only case remained clean' },
    }
  }

  const inspected = await docker.inspectFiles(testCase, [
    {
      path: testCase.sourcePath,
      needles: [testCase.correctSnippet, testCase.defectSnippet],
    },
    { path: WRITE_PROOF_PATH, needles: [] },
  ])
  const source = requiredFile(inspected, testCase.sourcePath, 'postcheck')
  const proof = requiredFile(inspected, WRITE_PROOF_PATH, 'postcheck')
  if (
    source.sha256 !== precheck.baselineSource.sha256
    || source.byteLength !== precheck.baselineSource.byteLength
    || source.counts[testCase.correctSnippet] !== 1
    || source.counts[testCase.defectSnippet] !== 0
  ) {
    throw new ReliabilityError('postcheck', 'source was not restored to the exact baseline bytes')
  }
  if (
    proof.byteLength !== WRITE_PROOF_META.byteLength
    || proof.sha256 !== WRITE_PROOF_META.sha256
  ) {
    throw new ReliabilityError(
      'postcheck',
      'write proof file bytes do not match the expected payload; intact arguments did not survive execution/transport',
    )
  }
  assertStatusAllowlist(
    status.stdout,
    {
      [testCase.sourcePath]: [' M', 'M ', 'MM'],
      [WRITE_PROOF_PATH]: ['??'],
    },
    { required: [WRITE_PROOF_PATH] },
  )

  const targetTest = await docker.runTargetTest(testCase)
  const diffCheck = await docker.gitDiffCheck(testCase)
  const gitDiff = await docker.gitDiff(testCase, testCase.sourcePath)
  const gitDiffSummary = summarizeCommand(gitDiff)
  if (targetTest.code !== 0) {
    throw new ReliabilityError('postcheck', 'target test failed after repair', {
      targetTest: summarizeCommand(targetTest),
      gitDiff: gitDiffSummary,
    })
  }
  if (diffCheck.code !== 0) {
    throw new ReliabilityError('postcheck', 'git diff --check failed after repair', {
      diffCheck: summarizeCommand(diffCheck),
      gitDiff: gitDiffSummary,
    })
  }
  if (gitDiff.code !== 0 || gitDiff.stdout.trim()) {
    throw new ReliabilityError('postcheck', 'source diff is not empty after exact restoration', {
      gitDiff: gitDiffSummary,
    })
  }
  return {
    status: 'pass',
    gitStatus: status.stdout.trim(),
    targetTest: summarizeCommand(targetTest),
    diffCheck: summarizeCommand(diffCheck),
    source,
    writeProof: proof,
    gitDiff: gitDiffSummary,
  }
}

export async function createReliabilitySpace(ctx, testCase) {
  const title = `reliability-${testCase.id}-${cid().slice(0, 8)}`
  const { status, json } = await ctx.call('POST', '/api/chat-spaces', { title })
  assert(status === 200, `create Chat Space status ${status}`)
  canonicalId(json?.id, 'spaceId')
  assert(json.title === title, `created Chat Space title mismatch: ${JSON.stringify(json)}`)
  assertDecimalVersion(json.version, 'version')
  return json
}

export function createReliabilitySession(ctx, { spaceId, testCase, agent, environmentId }) {
  return createChatSpaceSession(ctx, spaceId, {
    idempotencyKey: cid(),
    title: `reliability-${testCase.id}`,
    agentId: agent.id,
    environmentId,
    cwd: testCase.casePath,
    contents: null,
  })
}

export async function startReliabilityTurn(ctx, { threadId, sessionId }, testCase, agent, result) {
  const { thread } = await getThreadSnapshot(ctx, threadId)
  assert(thread.sessionId === sessionId, 'Thread Session mismatch')
  assertRootYoloEnabled(thread, false)
  const contents = [{ type: 'TEXT', text: buildUserPrompt(testCase) }]
  // Once Start is sent, even a lost or invalid receipt cannot prove that no paid work began.
  result.turnStarted = true
  const receipt = await submitTurn(ctx, threadId, {
    idempotencyKey: cid(),
    expectedHeadEntryId: thread.headEntryId,
    agentId: agent.id,
    contents,
  })
  assert(receipt.sessionId === sessionId, 'Turn Session mismatch')
  return receipt.controlId
}

export function assertThreadSettings(thread, threadId, testCase, agent) {
  assert(thread.threadId === threadId, 'Thread identity mismatch')
  // 首条 USER command 已接受：version 至少 1。
  // 不锁定瞬时 status/head（processor 可能已异步消费）。
  assert(
    BigInt(thread.version) >= 1n,
    `Thread version must be at least 1: ${JSON.stringify(thread)}`,
  )
  assertRootYoloEnabled(thread, true)
  assert(thread.branchSettings?.agentId === agent.id, 'Thread Agent mismatch')
  assert(thread.branchSettings?.agentName === agent.name, 'Thread Agent mismatch')
  assert(thread.branchSettings?.driver === 'builtin', `Thread driver mismatch: ${JSON.stringify(thread.branchSettings)}`)
  assert(thread.branchSettings?.execution === null, `Thread execution mismatch: ${JSON.stringify(thread.branchSettings?.execution)}`)
  assert(
    thread.branchSettings?.modelName === testCase.model.modelName
      && thread.branchSettings?.variant === VARIANT,
    `Thread model mismatch: ${JSON.stringify(thread.branchSettings)}`,
  )
  assert(
    Object.keys(thread.branchSettings ?? {}).sort().join(',')
      === 'agentId,agentName,driver,execution,modelName,variant',
    `Thread branch settings shape mismatch: ${JSON.stringify(thread.branchSettings)}`,
  )
}

// Preserve only the oracle verdict on the full answer, not the full model output.
export function assessCompletedAnswer(testCase, entries, finalText) {
  assertNoAssistantError(entries)
  try {
    validateAnswerOracle(testCase, finalText)
    return { status: 'pass' }
  } catch (error) {
    if (!(error instanceof ReliabilityError)) throw error
    return { status: 'fail', category: error.category, message: error.message }
  }
}

function assertNoAssistantError(entries) {
  for (const entry of entries ?? []) {
    if (String(entry?.entryType || '').toUpperCase() !== 'ASSISTANT_ERROR') continue
    let message = 'assistant error'
    try {
      message = entry.payload?.error?.message || message
    } catch {
      // Keep the stable fallback.
    }
    throw new ReliabilityError('model', message)
  }
}

export async function stopReliabilityTurn(ctx, threadId, controlId) {
  const stopRequestId = cid()
  for (let attempt = 0; attempt < 2; attempt++) {
    const snapshot = await getThreadSnapshot(ctx, threadId)
    if (snapshot.thread.executionControl === 'STOPPED' || snapshot.activeControlId == null) return
    // Never stop a different active turn, even if this Start's receipt was lost.
    assert(controlId != null, 'cannot stop active turn without a verified Start controlId')
    if (snapshot.activeControlId !== controlId) return
    try {
      await stopThread(ctx, threadId, { controlId, stopRequestId, expectedVersion: snapshot.thread.version })
      return
    } catch (error) {
      if (attempt !== 0 || !isStaleStopVersion(error)) throw error
    }
  }
}

function isStaleStopVersion(error) {
  if (!(error instanceof HttpError) || error.status !== 409) return false
  try {
    const problem = JSON.parse(error.body)
    return problem?.code === 'conflict' && problem.reason === 'STALE_VERSION'
  } catch {
    return false
  }
}

async function bestEffortSnapshot(ctx, threadId) {
  try {
    return await getThreadSnapshot(ctx, threadId)
  } catch {
    return null
  }
}

function requiredFile(inspected, filePath, category) {
  const file = inspected.files?.find((candidate) => candidate.path === filePath)
  if (!file?.exists) {
    throw new ReliabilityError(category, `required case file is missing: ${filePath}`)
  }
  return file
}

function assertCommandSuccess(result, label, category = 'setup') {
  if (result.code !== 0) {
    throw new ReliabilityError(category, `${label} failed: ${JSON.stringify(summarizeCommand(result))}`)
  }
}

function normalizeError(error, fallbackCategory) {
  if (error instanceof ReliabilityError) return error
  return new ReliabilityError(fallbackCategory, error?.message ?? String(error))
}

function countTools(order) {
  const counts = {}
  for (const name of order) counts[name] = (counts[name] ?? 0) + 1
  return counts
}

function baseResult(testCase, startedAt) {
  return {
    id: testCase.id,
    title: testCase.title,
    model: testCase.model.ref,
    variant: VARIANT,
    anchor: testCase.anchor,
    taskClass: testCase.taskClass,
    status: 'fail',
    failureCategory: null,
    error: null,
    errorDetails: null,
    turnStarted: false,
    costKnown: false,
    startedAt,
    finishedAt: null,
    durationMs: 0,
    toolOrder: [],
    toolCounts: {},
    metrics: aggregateUsage([]),
    tests: { precheck: null, postcheck: null, diffCheck: null },
  }
}

function skippedResult(testCase, category, message) {
  const now = new Date().toISOString()
  return {
    ...baseResult(testCase, now),
    status: 'skip',
    failureCategory: category,
    error: message,
    costKnown: true,
    finishedAt: now,
  }
}

function emptyTrace(testCase) {
  return {
    caseId: testCase.id,
    model: testCase.model.ref,
    variant: VARIANT,
    prompt: casePromptSummary(testCase),
    events: [],
    writeDiagnostics: [],
    finalText: '',
    usage: aggregateUsage([]),
  }
}

function createRunId() {
  return `${new Date().toISOString().replace(/[-:.]/g, '').replace('T', 'T').slice(0, 15)}Z-${randomUUID().slice(0, 8)}`
}

if (process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url) {
  const exitCode = await main()
  process.exitCode = exitCode
}
