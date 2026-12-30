/** CLI contract, remote coverage and pull-request ref tests for the full-history scanner. */

import assert from 'node:assert/strict'
import { readFileSync, rmSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import childProcess, { spawnSync } from 'node:child_process'
import { syncBuiltinESMExports } from 'node:module'
import test from 'node:test'

import * as history from '../check-sensitive-history.mjs'
import {
  HISTORY_SCANNER,
  auditorGit,
  git,
  initRepository,
  runCli,
  sampleToken,
  seedOrigin,
  withTempDir,
  writeAndCommit,
} from './support/history-fixture.mjs'

test('test intent: the CLI writes redacted reports and fails on a high-confidence hit', () => {
  withTempDir((directory) => {
    initRepository(directory)
    writeAndCommit(directory, { 'secret.txt': 'key=' + sampleToken() + '\n' }, 'add')
    const jsonPath = `${directory}-scan.json`
    try {
      const completed = spawnSync(
        process.execPath,
        [HISTORY_SCANNER, '--root', directory, '--json', jsonPath, '--fail-on-high'],
        { encoding: 'utf8' },
      )
      assert.equal(completed.status, 1)
      const payload = readFileSync(jsonPath, 'utf8')
      assert.ok(payload.includes('aws-access-key'))
      for (const text of [payload, completed.stdout, completed.stderr]) {
        assert.ok(!text.includes(sampleToken()))
      }
    } finally {
      rmSync(jsonPath, { force: true })
    }
  })
})

test('test intent: the gate covers an untracked worktree secret, not only history', () => {
  withTempDir((directory) => {
    initRepository(directory)
    writeAndCommit(directory, { 'clean.txt': 'x\n' }, 'clean')
    writeFileSync(path.join(directory, 'untracked.txt'), 'key=' + sampleToken() + '\n')

    const completed = runCli(directory, '--fail-on-high')
    assert.equal(completed.status, 1)
    assert.ok(!(completed.stdout + completed.stderr).includes(sampleToken()))
  })
})

test('test intent: a PR-only secret fails the gate and the PR rows are the evidence', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'key=' + sampleToken())

    const completed = runCli(consumer, '--remote-pr', '--fail-on-high')
    assert.equal(completed.status, 1)
    assert.ok(completed.stdout.includes('remote_pr_refs='))
    assert.ok(!(completed.stdout + completed.stderr).includes(sampleToken()))
  })
})

test('test intent: an unverifiable remote is never reported as a clean exit', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'clean', null)
    git(consumer, 'remote', 'set-url', 'origin', path.join(directory, 'missing.git'))

    const completed = runCli(consumer)
    assert.equal(completed.status, 3)
    assert.ok(completed.stderr.includes('scan-incomplete'))
    // The reason itself is printed, so a CI log alone says what to fix.
    assert.ok(completed.stderr.includes('scan-incomplete-item remote remote-coverage:ls-remote-failed'))
  })
})

test('test intent: --baseline gates only findings published after the previous release', () => {
  withTempDir((directory) => {
    initRepository(directory)
    writeAndCommit(directory, { 'old.txt': 'key=' + sampleToken() + '\n' }, 'leak')
    writeAndCommit(directory, { 'old.txt': 'clean\n' }, 'remove')
    git(directory, 'tag', 'v1')

    // The released finding stays in the report but no longer blocks the gate.
    const released = runCli(directory, '--fail-on-high', '--baseline', 'v1')
    assert.equal(released.status, 0)
    assert.ok(released.stdout.includes('high_confidence_findings=1\n'))
    assert.ok(released.stdout.includes('high_confidence_findings_after_baseline=0\n'))

    // A new object committed after the release fails even after it is removed again.
    writeAndCommit(directory, { 'new.txt': 'token=' + sampleToken() + '\n' }, 'leak again')
    writeAndCommit(directory, { 'new.txt': 'clean\n' }, 'remove again')
    const fresh = runCli(directory, '--fail-on-high', '--baseline', 'v1')
    assert.equal(fresh.status, 1)
    assert.ok(fresh.stdout.includes('high_confidence_findings_after_baseline=1\n'))
    assert.ok(!(fresh.stdout + fresh.stderr).includes(sampleToken()))
  })
})

test('baseline does not exempt new ref names that point to the released commit', () => {
  withTempDir((directory) => {
    initRepository(directory)
    writeAndCommit(directory, { 'clean.txt': 'clean\n' }, 'release')
    git(directory, 'tag', 'v1')
    git(directory, 'branch', `fixture-${sampleToken()}`, 'v1')
    git(directory, 'tag', `fixture-${sampleToken()}`, 'v1')

    const jsonPath = path.join(directory, '.git', 'report.json')
    const result = runCli(directory, '--fail-on-high', '--baseline', 'v1', '--json', jsonPath)
    assert.equal(result.status, 1)
    assert.ok(result.stdout.includes('high_confidence_findings_after_baseline=2\n'))
    const report = readFileSync(jsonPath, 'utf8')
    const rows = JSON.parse(report).history.findings
    assert.equal(rows.length, 2)
    assert.ok(rows.every((row) => row.path === '<ref-name>' && row.rule === 'aws-access-key'))
    assert.equal(new Set(rows.map((row) => row.object)).size, 2)
    assert.ok(![report, result.stdout, result.stderr].some((output) => output.includes(sampleToken())))
  })
})

test('baseline only exempts object findings, not names of files removed before the release', () => {
  withTempDir((directory) => {
    initRepository(directory)
    const file = `${sampleToken()}.txt`
    writeAndCommit(directory, { [file]: 'clean\n' }, 'add file')
    git(directory, 'rm', '--', file)
    auditorGit(directory, 'commit', '-m', 'remove file')
    git(directory, 'tag', 'v1')

    const jsonPath = path.join(directory, '.git', 'report.json')
    const result = runCli(directory, '--fail-on-high', '--baseline', 'v1', '--json', jsonPath)
    assert.equal(result.status, 1)
    assert.ok(result.stdout.includes('high_confidence_findings_after_baseline=1\n'))
    const report = readFileSync(jsonPath, 'utf8')
    const { history, worktree } = JSON.parse(report)
    assert.deepEqual(history.findings.map(({ rule, path }) => [rule, path]), [
      ['aws-access-key', '<redacted:aws-access-key>.txt'],
    ])
    assert.deepEqual(worktree.findings, [])
    assert.ok(![report, result.stdout, result.stderr].some((output) => output.includes(sampleToken())))
  })
})

test('test intent: an unknown baseline is a scan error, never a pass', () => {
  withTempDir((directory) => {
    initRepository(directory)
    writeAndCommit(directory, { 'a.txt': 'key=' + sampleToken() + '\n' }, 'leak')

    const completed = runCli(directory, '--fail-on-high', '--baseline', 'missing-release')
    assert.equal(completed.status, 2)
    assert.ok(completed.stderr.includes('scan-error'))
  })
})

test('test intent: public PR refs are audited in an isolated bare repo that leaves the main refs untouched', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'key=' + sampleToken())
    const before = git(consumer, 'for-each-ref', '--format=%(refname)')

    const result = history.scanRemotePrRefs(consumer, history.DEFAULT_MAX_BLOB_BYTES)

    assert.equal(git(consumer, 'for-each-ref', '--format=%(refname)'), before, 'main repository refs must not be touched')
    assert.equal(result.status, 'scanned')
    assert.equal(result.refs, 1)
    assert.ok(result.findings >= 1)
    assert.ok(!JSON.stringify(result).includes(sampleToken()))
  })
})

test('test intent: the absence of PR refs is recorded', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'clean', null)
    const result = history.scanRemotePrRefs(consumer, history.DEFAULT_MAX_BLOB_BYTES)
    assert.equal(result.status, 'none')
    assert.equal(result.refs, 0)
  })
})

test('test intent: a report only ever labels the remote origin and never carries its URL', (t) => {
  // A remote URL can embed a query token, userinfo or a local filesystem path.
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'clean', null)
    const result = history.scanRemotePrRefs(consumer, history.DEFAULT_MAX_BLOB_BYTES)
    assert.equal(result.remote, 'origin')
    const payload = JSON.stringify(result)
    assert.ok(!payload.includes(directory))
    assert.ok(!payload.includes('origin.git'))

    git(consumer, 'remote', 'set-url', 'origin', 'https://user' + ':' + 'password' + '@private.invalid/owner/repo.git?token=querytokenvalue')
    const refs = history.listRefs(consumer)
    const run = spawnSync
    const lookup = t.mock.method(childProcess, 'spawnSync', (command, args, options) => {
      assert.equal(command, 'git')
      assert.equal(options.cwd, consumer)
      if (args[0] === 'remote') {
        assert.deepEqual(args, ['remote', 'get-url', 'origin'])
        return run(command, args, options)
      }
      assert.deepEqual(args, ['ls-remote', '--refs', 'origin', 'refs/heads/*', 'refs/tags/*'])
      return { status: 128, stdout: Buffer.alloc(0) }
    })
    let covered
    try {
      syncBuiltinESMExports()
      covered = history.remoteCoverage(consumer, refs)
      assert.deepEqual(lookup.mock.calls.map(({ arguments: [, args] }) => args[0]), ['remote', 'ls-remote'])
    } finally {
      lookup.mock.restore()
      syncBuiltinESMExports()
    }
    const coveredPayload = JSON.stringify(covered)
    for (const leaked of ['private.invalid', 'password', 'querytokenvalue', 'user']) {
      assert.ok(!coveredPayload.includes(leaked), leaked)
    }
    assert.equal(covered.status, 'ls-remote-failed')
    assert.equal(covered.label, 'origin')
  })
})

test('test intent: a tracking ref that was never fetched cannot be claimed as remote coverage', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'clean', null)
    const result = history.remoteCoverage(consumer, history.listRefs(consumer))
    assert.equal(result.status, 'mismatch')
    assert.ok(result.absent_locally >= 1)
    assert.ok(!JSON.stringify(result).includes(directory))
  })
})

test('test intent: only an OID match is reported as verified coverage', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'clean', null)
    git(consumer, 'fetch', '--quiet', 'origin')
    const result = history.remoteCoverage(consumer, history.listRefs(consumer))
    assert.equal(result.status, 'verified')
    assert.equal(result.heads, 1)
    assert.equal(result.oid_mismatch, 0)
    assert.equal(result.absent_locally, 0)
  })
})

test('test intent: "no origin" is its own state, not success', () => {
  withTempDir((directory) => {
    initRepository(directory)
    writeAndCommit(directory, { 'a.txt': 'x\n' }, 'a')
    assert.equal(history.remoteCoverage(directory, history.listRefs(directory)).status, 'no-remote')
  })
})

test('test intent: a failed remote lookup marks the scan incomplete', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'clean', null)
    git(consumer, 'remote', 'set-url', 'origin', path.join(directory, 'missing.git'))
    const report = history.run(consumer)
    assert.equal(report.coverage.remote.status, 'ls-remote-failed')
    assert.equal(report.degraded.incomplete, true)
  })
})

test('test intent: the PR audit exposes the same finding rows as the local history scan', () => {
  withTempDir((directory) => {
    const consumer = seedOrigin(directory, 'key=' + sampleToken())
    const result = history.scanRemotePrRefs(consumer, history.DEFAULT_MAX_BLOB_BYTES)
    assert.equal(result.status, 'scanned')
    assert.ok(result.findings_detail.length > 0, 'detail rows are required for gating')
    assert.deepEqual(
      new Set(Object.keys(result.findings_detail[0])),
      new Set(['rule', 'category', 'object', 'commit', 'path', 'line']),
    )
    assert.ok(!JSON.stringify(result).includes(sampleToken()))
  })
})
