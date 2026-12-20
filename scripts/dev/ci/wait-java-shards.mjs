import path from 'node:path'
import { setTimeout as sleepFor } from 'node:timers/promises'
import { pathToFileURL } from 'node:url'

export const SHARD_COUNT = 10
export const SHARD_JOB_NAMES = Array.from({ length: SHARD_COUNT }, (_, index) => `java shard ${index + 1}/${SHARD_COUNT}`)

function jobsUrl(env) {
  const { GITHUB_API_URL, GITHUB_REPOSITORY, GITHUB_RUN_ID, GITHUB_RUN_ATTEMPT, GITHUB_TOKEN } = env
  if (!GITHUB_API_URL || !GITHUB_TOKEN || !/^[\w.-]+\/[\w.-]+$/u.test(GITHUB_REPOSITORY ?? '') ||
    !/^[1-9]\d*$/u.test(GITHUB_RUN_ID ?? '') || !/^[1-9]\d*$/u.test(GITHUB_RUN_ATTEMPT ?? '')) {
    throw new Error('missing or invalid GitHub Actions run context')
  }
  const api = GITHUB_API_URL.replace(/\/+$/u, '')
  return new URL(`${api}/repos/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}/attempts/${GITHUB_RUN_ATTEMPT}/jobs?per_page=100`)
}

/** Poll the current attempt's job list, which may include successful jobs reused from earlier attempts of this run. */
export async function waitForJavaShards({
  env = process.env,
  fetchImpl = fetch,
  // Waiting is cheap; the bound only catches shards that never finish, including account-level queueing.
  timeoutMs = 60 * 60 * 1000,
  intervalMs = 15 * 1000,
  now = Date.now,
  sleep = sleepFor,
} = {}) {
  const url = jobsUrl(env)
  const deadline = now() + timeoutMs
  for (let remaining = deadline - now(); remaining > 0; remaining = deadline - now()) {
    const response = await fetchImpl(url, {
      headers: {
        Accept: 'application/vnd.github+json',
        Authorization: `Bearer ${env.GITHUB_TOKEN}`,
        'X-GitHub-Api-Version': '2022-11-28',
      },
      signal: AbortSignal.timeout(Math.min(15_000, remaining)),
    })
    if (!response.ok) {
      throw new Error(`GitHub API returned HTTP ${response.status} while listing Java shard jobs`)
    }
    const { jobs, total_count: totalCount } = await response.json()
    // Require a complete job list; this request is intentionally limited to one 100-job page.
    if (!Array.isArray(jobs) || totalCount > 100) {
      throw new Error('GitHub API did not return a complete list of jobs for the current attempt')
    }
    const successful = new Set()
    for (const { name, status, conclusion } of jobs) {
      if (!SHARD_JOB_NAMES.includes(name) || status !== 'completed') {
        continue
      }
      if (conclusion !== 'success') {
        throw new Error(`Java shard job "${name}" completed with conclusion ${conclusion ?? 'unknown'}`)
      }
      successful.add(name)
    }
    if (successful.size === SHARD_JOB_NAMES.length) {
      return
    }
    remaining = deadline - now()
    if (remaining > 0) {
      await sleep(Math.min(intervalMs, remaining))
    }
  }
  throw new Error(`timed out waiting for all ${SHARD_COUNT} Java shard jobs to succeed`)
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  try {
    await waitForJavaShards()
    process.stdout.write(`all ${SHARD_COUNT} Java shard jobs succeeded for the current run attempt\n`)
  } catch (error) {
    process.stderr.write(`wait-java-shards: ${error.message}\n`)
    process.exitCode = 1
  }
}
