/** Both branches publish the same packaged app image; only the mutable tag differs. */

import assert from 'node:assert/strict'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT, readText } from './support/shell.mjs'

const WORKFLOW = readText(path.join(REPOSITORY_ROOT, '.github/workflows/docker-publish.yml'))

test('test intent: dev and main build one Dockerfile and push one image repository', () => {
  assert.ok(WORKFLOW.includes('file: deploy/local/Dockerfile'))
  assert.ok(WORKFLOW.includes('file: ${{ github.workspace }}/deploy/local/Dockerfile'))
  // Assembled so this file does not itself count as a live reference to the removed node.
  assert.ok(!WORKFLOW.includes('deploy/' + 'dev'))
  assert.ok(!WORKFLOW.includes('kk-studio-' + 'dev'))
  assert.ok(WORKFLOW.includes('${{ secrets.DOCKERHUB_NAMESPACE }}/kk-studio:${{ steps.target.outputs.tag }}'))
  assert.ok(WORKFLOW.includes('${{ secrets.DOCKERHUB_NAMESPACE }}/kk-studio:${{ github.sha }}'))
})

test('test intent: main reuses the verified artifact while dev keeps the source build', () => {
  // Main separates the closed artifact context from the same-checkout native probe source.
  // Dev keeps the default source stage and does not need a named context.
  assert.ok(WORKFLOW.includes('name: kk-studio-app-${{ github.sha }}'))
  const [verified, source] = WORKFLOW.split('      - name: Build and push linux/amd64 image from source')
  assert.match(verified, /context: \$\{\{ runner\.temp \}\}\/verified-app\n\s+build-contexts: \|\n\s+heif-probe-src=\$\{\{ github\.workspace \}\}\/deploy\/local\/media\n\s+file: [^\n]+\n\s+target: verified-artifact/u)
  assert.match(source, /context: \.\n\s+file: deploy\/local\/Dockerfile/u)
  assert.doesNotMatch(source, /build-contexts:/u)
  assert.ok(WORKFLOW.includes('node scripts/dev/ci/app-artifact.mjs verify'))
  assert.ok(!WORKFLOW.includes('run-id:'))
  assert.ok(!WORKFLOW.includes('mvn -B -ntp verify'))
})

test('test intent: the mutable tag is selected fail-closed from the pushed branch', () => {
  // Only main/dev yield a mutable tag; every other ref must fail instead of guessing.
  for (const branch of ['main', 'dev']) {
    assert.match(WORKFLOW, new RegExp(`^\\s+${branch}\\)\\n\\s+echo "tag=${branch}"`, 'm'))
  }
  assert.ok(WORKFLOW.includes('echo "unsupported publish branch: ${GITHUB_REF_NAME}" >&2'))
})

test('test intent: push validation stays main-only and credentials stay in secrets', () => {
  // Only Java also runs for pull requests. Dev pushes keep the unconditional preflight.
  const pushOrManual =
    "github.ref_name == 'main' || (github.event_name == 'workflow_dispatch' && inputs.validate_only)"
  const jobCondition = (id) =>
    WORKFLOW.match(new RegExp(`^  ${id}:\\n    name: [^\\n]+\\n    if: ([^\\n]+)$`, 'm'))?.[1]
  assert.equal(jobCondition('daemon_ci'), pushOrManual)
  assert.equal(jobCondition('validate_frontend'), pushOrManual)
  assert.equal(jobCondition('frontend_browser'), jobCondition('validate_frontend'))
  assert.equal(jobCondition('validate'), `github.event_name == 'pull_request' || ${pushOrManual}`)
  assert.equal(jobCondition('java_shard'), jobCondition('validate'))
  assert.ok(WORKFLOW.includes("needs.preflight.result == 'success'"))
  assert.ok(WORKFLOW.includes("needs.validate.result == 'skipped'"))
  assert.ok(WORKFLOW.includes("needs.java_shard.result == 'skipped'"))
  assert.match(WORKFLOW, /github\.ref_name == 'main'\n(?: +&& [^\n]+\n)* +&& needs\.validate_frontend\.result == 'success'\n +&& needs\.frontend_browser\.result == 'success'/)
  assert.match(WORKFLOW, /github\.ref_name != 'main'\n(?: +&& [^\n]+\n)* +&& needs\.validate_frontend\.result == 'skipped'\n +&& needs\.frontend_browser\.result == 'skipped'/)
  assert.ok(WORKFLOW.includes('!cancelled()'))
  assert.ok(WORKFLOW.includes('password: ${{ secrets.DOCKERHUB_TOKEN }}'))
  assert.ok(!WORKFLOW.includes('build-args'))
})
