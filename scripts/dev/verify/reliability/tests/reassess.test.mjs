import assert from 'node:assert/strict'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { CASES, WRITE_PROOF_META, WRITE_PROOF_PATH } from '../matrix.mjs'
import { extractDurableTrace } from '../policy.mjs'
import { main, reassessResult } from '../reassess-agent-run.mjs'
import { assessCompletedAnswer } from '../run-agent-matrix.mjs'

const repair = CASES.find((testCase) => testCase.id === 'm27-pi-repair')

const acceptedAnswer = 'Fixed duplicate compaction handling; test/session-manager/build-context.test.ts passed.'
const priorFailure = (error, failureCategory = 'model') => ({
  status: 'fail', failureCategory, error, errorDetails: null, turnStarted: true,
  tests: { precheck: 'expected-fail-confirmed', postcheck: 'pass', diffCheck: 'pass' },
})

function repairTrace(finalText) {
  const toolNames = ['find', 'grep', 'read', 'edit', 'shell', 'write']
  return {
    events: [
      ...toolNames.map((toolName, index) => ({
        kind: 'tool_call',
        toolCallId: `call-${index}`,
        toolName,
        arguments:
          toolName === 'shell'
            ? { command: repair.targetTestCommand, workdir: repair.casePath }
            : toolName === 'write'
              ? { path: `${repair.casePath}/${WRITE_PROOF_PATH}` }
              : { path: '.', workdir: repair.casePath },
      })),
    ],
    writeDiagnostics: [
      {
        valid: true,
        path: `${repair.casePath}/${WRITE_PROOF_PATH}`,
        content: WRITE_PROOF_META,
        result: { error: false },
      },
    ],
    finalText,
  }
}

test('offline reassessment accepts an intact case-local write and retains facts beyond the text preview', () => {
  const entries = [{ entryId: '1', entryType: 'MESSAGE', payload: { message: {
    role: 'ASSISTANT', contents: [{ type: 'text', text: `${'Context. '.repeat(160)}${acceptedAnswer}` }],
  } } }]
  const { finalText, finalTextSummary } = extractDurableTrace(entries)
  assert.doesNotMatch(finalTextSummary, /build-context\.test\.ts/)
  const trace = repairTrace(finalTextSummary)
  trace.answerOracle = assessCompletedAnswer(repair, entries, finalText)

  const reassessed = reassessResult(repair, priorFailure('prior result rejected the write path'), trace)

  assert.equal(reassessed.status, 'pass')
  assert.equal(reassessed.failureCategory, null)
  assert.equal(reassessed.error, null)
})

test('a passing-looking trace cannot replace assistant errors, timeouts, or a legacy verdict', () => {
  const assistantError = 'synthetic assistant failure'
  assert.throws(() => assessCompletedAnswer(repair, [
    { entryType: 'ASSISTANT_ERROR', payload: { error: { message: assistantError } } },
  ], acceptedAnswer), { category: 'model', message: assistantError })
  const trace = repairTrace(acceptedAnswer)
  for (const previous of [priorFailure(assistantError), priorFailure('model turn did not become quiescent')]) {
    assert.deepEqual(reassessResult(repair, previous, trace), previous)
  }
  const legacyPass = { ...priorFailure(null), status: 'pass', failureCategory: null }
  assert.deepEqual(reassessResult(repair, legacyPass, repairTrace('truncated preview')), legacyPass)
})

test('offline reassessment preserves a negative full-answer verdict', () => {
  const trace = repairTrace('The change is ready.')
  trace.answerOracle = assessCompletedAnswer(repair, [], trace.finalText)
  const result = reassessResult(repair, priorFailure('prior tool policy failed'), trace)
  assert.equal(result.status, 'fail')
  assert.equal(result.failureCategory, 'oracle')
  assert.match(result.error, /missing required facts/)
})

test('offline reassessment exits nonzero when the reassessed matrix still fails', () => {
  const reportRoot = mkdtempSync(path.join(tmpdir(), 'kk-studio-reassess-'))
  const runId = '20260810T000000Z-deadbeef'
  const runDir = path.join(reportRoot, runId)
  const result = {
    id: repair.id,
    title: repair.title,
    model: repair.model.ref,
    variant: repair.model.variant,
    anchor: repair.anchor,
    taskClass: repair.taskClass,
    status: 'fail',
    failureCategory: 'oracle',
    error: 'prior failure',
    errorDetails: null,
    turnStarted: true,
    costKnown: true,
    startedAt: '2026-08-10T00:00:00.000Z',
    finishedAt: '2026-08-10T00:00:01.000Z',
    durationMs: 1000,
    toolOrder: [],
    toolCounts: {},
    metrics: {
      inputTokens: 0,
      outputTokens: 0,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      reasoningTokens: null,
      providerTotalTokens: null,
      costTotal: 0,
      assistantMessages: 1,
    },
    tests: { precheck: 'expected-fail-confirmed', postcheck: 'pass', diffCheck: 'pass' },
  }
  try {
    const second = CASES.find((item) => item.taskClass === 'repair' && item.id !== repair.id)
    const firstFile = path.join(runDir, 'cases', `${repair.id}.json`)
    const summary = path.join(runDir, 'summary.json')
    const latest = path.join(reportRoot, 'latest-agent', 'summary.json')
    const secondTrace = path.join(runDir, 'artifacts', second.id, 'trace.json')
    mkdirSync(path.dirname(firstFile), { recursive: true })
    mkdirSync(path.dirname(latest), { recursive: true })
    mkdirSync(path.dirname(secondTrace), { recursive: true })
    mkdirSync(path.join(runDir, 'artifacts', repair.id), { recursive: true })
    writeJson(firstFile, result)
    writeJson(latest, { runId: 'previous' })
    writeJson(summary, {
      startedAt: result.startedAt,
      finishedAt: result.finishedAt,
      configuration: {
        selectedCaseIds: [repair.id, second.id],
        daemonEnvironment: 'docker-reliability',
        maxCostUsd: 5,
        systemPrompt: { byteLength: 1, sha256: '0'.repeat(64) },
      },
      preflight: {},
      runError: null,
      results: [result, { ...result, id: second.id, model: second.model.ref, anchor: second.anchor }],
    })
    writeJson(path.join(runDir, 'artifacts', repair.id, 'trace.json'), {
      ...repairTrace(acceptedAnswer),
      answerOracle: assessCompletedAnswer(repair, [], acceptedAnswer),
    })
    const snapshot = () => [firstFile, summary, latest].map((file) => readFileSync(file, 'utf8'))
    const before = snapshot()
    writeFileSync(secondTrace, '{')
    assert.throws(() => main([runId, '--report-root', reportRoot]), SyntaxError)
    assert.deepEqual(snapshot(), before)

    writeJson(secondTrace, {
      events: [],
      writeDiagnostics: [],
      finalText: '',
      answerOracle: assessCompletedAnswer(second, [], ''),
    })

    assert.equal(main([runId, '--report-root', reportRoot]), 1)
    const [updated, published, copied] = snapshot().map((text) => JSON.parse(text))
    assert.equal(updated.status, 'pass')
    assert.deepEqual(published.results.map(({ status }) => status), ['pass', 'fail'])
    assert.deepEqual(copied, published)
  } finally {
    rmSync(reportRoot, { recursive: true, force: true })
  }
})

function writeJson(filePath, value) {
  writeFileSync(filePath, `${JSON.stringify(value)}\n`, 'utf8')
}
