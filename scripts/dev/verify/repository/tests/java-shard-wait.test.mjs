import assert from 'node:assert/strict'
import test from 'node:test'

import { SHARD_JOB_NAMES, waitForJavaShards } from '../../../ci/wait-java-shards.mjs'

const ENV = {
  GITHUB_TOKEN: 'test-token',
  GITHUB_API_URL: 'https://api.github.test',
  GITHUB_REPOSITORY: 'example/project',
  GITHUB_RUN_ID: '12345',
  GITHUB_RUN_ATTEMPT: '2',
}

function response(jobs) {
  return {
    ok: true,
    status: 200,
    async json() {
      return { total_count: jobs.length, jobs }
    },
  }
}

function successfulJobs() {
  return SHARD_JOB_NAMES.map((name) => ({ name, status: 'completed', conclusion: 'success' }))
}

function quickWaitOptions(overrides = {}) {
  return {
    env: ENV,
    timeoutMs: 100,
    intervalMs: 5,
    now: () => 0,
    sleep: async () => assert.fail('unexpected extra poll'),
    ...overrides,
  }
}

test('fails immediately when a shard reaches a non-success terminal conclusion', async () => {
  for (const conclusion of ['failure', 'cancelled']) {
    const jobs = [{ name: SHARD_JOB_NAMES[3], status: 'completed', conclusion }]
    await assert.rejects(
      waitForJavaShards(quickWaitOptions({ fetchImpl: async () => response(jobs) })),
      new RegExp(`java shard 4/8.*${conclusion}`, 'u'),
    )
  }
})

test('queries the jobs endpoint for the current run attempt', async () => {
  const requests = []
  await waitForJavaShards(quickWaitOptions({
    fetchImpl: async (url, options) => {
      requests.push({ url: new URL(url), options })
      return response(successfulJobs())
    },
  }))

  assert.equal(requests.length, 1)
  assert.equal(
    requests[0].url.pathname,
    '/repos/example/project/actions/runs/12345/attempts/2/jobs',
  )
  assert.equal(requests[0].url.searchParams.get('per_page'), '100')
  assert.equal(requests[0].options.headers.Authorization, 'Bearer test-token')
})

test('keeps pending shards pending, then succeeds only when every shard completes successfully', async () => {
  const queued = successfulJobs()
  queued[7] = { name: SHARD_JOB_NAMES[7], status: 'in_progress', conclusion: null }
  let calls = 0
  let sleeps = 0

  await waitForJavaShards(quickWaitOptions({
    fetchImpl: async () => {
      calls += 1
      return response(calls === 1 ? queued : successfulJobs())
    },
    sleep: async () => {
      sleeps += 1
      assert.equal(sleeps, 1)
    },
  }))

  assert.equal(calls, 2)
  assert.equal(sleeps, 1)
})

test('times out when the current attempt never reports all eight successful shards', async () => {
  let time = 0
  const sevenJobs = successfulJobs().slice(0, 7)

  await assert.rejects(
    waitForJavaShards(quickWaitOptions({
      timeoutMs: 11,
      intervalMs: 5,
      now: () => time,
      sleep: async (milliseconds) => {
        time += milliseconds
      },
      fetchImpl: async () => response(sevenJobs),
    })),
    /timed out waiting for all 8 Java shard jobs/u,
  )
})
