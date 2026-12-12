import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { checks, identity } from './checks.ts'
import Reporter from './playwright-reporter.mjs'
import { createPlaywrightReview } from './playwright-review.mjs'

const readJson = (file) => JSON.parse(fs.readFileSync(file, 'utf8'))
const planFile = new URL('./plan.json', import.meta.url)
const plan = readJson(planFile)

function setup(t) {
  const runDir = fs.mkdtempSync(path.join(os.tmpdir(), 'workbench-review-'))
  t.after(() => fs.rmSync(runDir, { recursive: true, force: true }))
  fs.writeFileSync(path.join(runDir, 'run.json'), '{}')
  fs.copyFileSync(planFile, path.join(runDir, 'plan.json'))
  const info = { title: 'navigation', annotations: identity('navigation', 'zh-CN').annotation }
  return { runDir, info }
}

test('rejects inline scenarios before recording', async (t) => {
  const { runDir, info } = setup(t)
  await assert.rejects(createPlaywrightReview({}, info, plan.scenarios[0], { runDir }), /spec must be a string/)
  assert.equal(fs.existsSync(path.join(runDir, 'fragments')), false)
})

test('records planned dimensions, observed viewport and screenshot once per attempt', async (t) => {
  const { runDir, info } = setup(t)
  const viewport = { width: 800, height: 600 }
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
  const page = {
    title: async () => 'Workbench', url: () => 'about:blank', viewportSize: () => viewport,
    screenshot: async ({ path }) => fs.writeFileSync(path, png),
  }
  const attachments = []
  info.attach = async (name, options) => attachments.push({ name, ...options })
  const record = () => createPlaywrightReview(page, info, 'workbench/navigation', { runDir })
  const review = await record()
  const dir = path.join(runDir, 'fragments')
  const fragments = () => fs.readdirSync(dir).map((file) => readJson(path.join(dir, file)))
  assert.deepEqual(fragments().map((f) => f.execution.status), ['not_run', 'not_run'])
  await review.checkpoint('tabs', async () => {})
  const fragment = fragments().find((f) => f.checkpoint.id === 'tabs')
  assert.equal(fragment.execution.status, 'passed')
  assert.deepEqual(fragment.instance, plan.instances.find((i) => i.id === 'zh-CN'))
  assert.deepEqual(fragment.context.viewport, viewport)
  assert.deepEqual(fragment.collectionErrors, [])
  const [shot] = fragment.evidence
  assert.equal(shot.kind, 'screenshot')
  assert.equal(shot.sha256, createHash('sha256').update(png).digest('hex'))
  const file = path.join(runDir, shot.path)
  assert.deepEqual(fs.readFileSync(file), png)
  assert.deepEqual(attachments, [{ name: 'e2e-review-tabs', path: file, contentType: 'image/png' }])
  await assert.rejects(review.checkpoint('tabs', assert.fail), /already executed/)
  await assert.rejects((await record()).checkpoint('tabs', assert.fail), /refusing to overwrite/)
  assert.deepEqual(fragments().find((f) => f.checkpoint.id === 'tabs'), fragment)

  const reporter = new Reporter({ runDir })
  reporter.onBegin()
  reporter.onTestEnd(info, { status: 'passed', attachments })
  await reporter.onEnd()
  const tests = path.join(runDir, 'tests')
  const records = fs.readdirSync(tests).map((file) => readJson(path.join(tests, file)))
  assert.deepEqual(records.map((r) => r.status).sort(), ['not_run', 'not_run', 'not_run', 'passed'])
  assert.deepEqual(records.find((r) => r.status === 'passed').evidence, [])
})

test('reporter cannot pass an annotated result without a plan', async (t) => {
  const { runDir, info } = setup(t)
  fs.unlinkSync(path.join(runDir, 'plan.json'))
  const reporter = new Reporter({ runDir })
  reporter.onBegin()
  reporter.onTestEnd(info, { status: 'passed' })
  assert.deepEqual(await reporter.onEnd(), { status: 'failed' })
  assert.match(readJson(path.join(runDir, 'runner-errors.json')).errors[0], /plan\.json is missing/)
  assert.deepEqual(fs.readdirSync(path.join(runDir, 'tests')), [])
})

test('ordinary browser checks still propagate assertions without a review run', async (t) => {
  const previous = process.env.E2E_REVIEW_RUN_DIR
  delete process.env.E2E_REVIEW_RUN_DIR
  t.after(() => { if (previous !== undefined) process.env.E2E_REVIEW_RUN_DIR = previous })
  const review = await checks({}, {}, 'navigation')
  await assert.rejects(review.checkpoint('tabs', async () => assert.fail('assertion ran')), /assertion ran/)
})
