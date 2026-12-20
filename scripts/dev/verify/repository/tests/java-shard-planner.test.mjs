import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import {
  mkdtempSync,
  mkdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { repositoryRoot } from '../../../lib/repo-root.mjs'
import { discoverTestClasses, excludesForShard, planShards } from '../../../ci/plan-java-shards.mjs'

const ROOT = repositoryRoot()
const SCRIPT = path.join(ROOT, 'scripts/dev/ci/plan-java-shards.mjs')

function writeJava(root, relativePath, source) {
  const file = path.join(root, relativePath)
  mkdirSync(path.dirname(file), { recursive: true })
  writeFileSync(file, source)
}

test('discovery follows Surefire default source-name patterns and returns module-relative entries', () => {
  const root = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-java-shards-'))
  try {
    writeJava(root, 'common/src/test/java/example/AlphaTest.java', 'package example; class AlphaTest {}\n')
    writeJava(root, 'common/src/test/java/example/TestBeta.java', 'package example; class TestBeta {}\n')
    writeJava(root, 'common/src/test/java/example/GammaTests.java', 'package example; class GammaTests {}\n')
    writeJava(root, 'common/src/test/java/example/DeltaTestCase.java', 'package example; class DeltaTestCase {}\n')
    writeJava(root, 'common/src/test/java/example/Support.java', 'package example; class Support {}\n')
    writeJava(root, 'common/src/test/java/example/Outer$NestedTest.java', 'package example; class Outer$NestedTest {}\n')
    writeJava(root, 'src/test/java/not-a-package/RootTest.java', 'class RootTest {}\n')
    writeJava(root, 'common/target/generated-test-sources/FakeTest.java', 'class FakeTest {}\n')

    assert.deepEqual(discoverTestClasses(root), [
      { module: '.', className: 'RootTest' },
      { module: 'common', className: 'example.AlphaTest' },
      { module: 'common', className: 'example.DeltaTestCase' },
      { module: 'common', className: 'example.GammaTests' },
      { module: 'common', className: 'example.TestBeta' },
    ])
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('LPT assignment is deterministic, exhaustive, balanced, and estimates unknown classes at median', () => {
  const classes = ['slow', 'medium', 'fast', 'unknown'].map((className) => ({ module: 'm', className }))
  const durations = { slow: 10, medium: 5, fast: 1 }
  const shards = planShards(classes, durations, 2)

  assert.deepEqual(shards.map(({ classes: entries, seconds }) => ({
    entries: entries.map(({ className }) => className).sort(),
    seconds,
  })), [
    { entries: ['fast', 'slow'], seconds: 11 },
    { entries: ['medium', 'unknown'], seconds: 10 },
  ])
  assert.deepEqual(planShards(classes, durations, 2), shards)
  assert.equal(shards.flatMap(({ classes: entries }) => entries).length, classes.length)
})

test('exclude files omit only other planned shards and retain the nested-class exclusion', () => {
  const shards = [
    { number: 1, classes: [{ module: 'a', className: 'example.FirstTest' }] },
    { number: 2, classes: [{ module: 'b', className: 'other.SecondTest' }] },
  ]

  assert.deepEqual(excludesForShard(shards, 1), ['**/*$*', 'other/SecondTest.java'])
  assert.deepEqual(excludesForShard(shards, 2), ['**/*$*', 'example/FirstTest.java'])
  assert.throws(() => excludesForShard(shards, 3), /between 1 and 2/u)
})

test('classes with the same qualified name stay together under a reactor-wide excludes file', () => {
  const classes = ['a', 'b'].map((module) => ({ module, className: 'example.SharedTest' }))
  const shards = planShards(classes, { 'example.SharedTest': 3 }, 2)
  assert.deepEqual(shards[0].classes, classes)
  assert.deepEqual(excludesForShard(shards, 1), ['**/*$*'])
  assert.deepEqual(excludesForShard(shards, 2), ['**/*$*', 'example/SharedTest.java'])
})

test('duration generation averages class times from the Java shard jobs of complete CI run logs', () => {
  const directory = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-java-shard-durations-'))
  const output = path.join(directory, 'durations.json')
  // `gh run view --log` prefixes each line with the job and step names.
  const line = (job, text) => `${job}\tUNKNOWN STEP\t2026-01-01T00:00:00.0000000Z ${text}`
  const summary = (seconds, className) =>
    `[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: ${seconds} s -- in ${className}`
  const runLog = (name, slowSeconds) => {
    const file = path.join(directory, name)
    writeFileSync(file, [
      ...Array.from({ length: 10 }, (_, index) => line(`java shard ${index + 1}/10`, '[INFO] Scanning for projects...')),
      line('java shard 2/10', summary(slowSeconds, 'example.SlowTest')),
      line('java shard 5/10', summary('0.004', 'example.FastTest')),
      // The release gate re-runs a startup test against the distribution JAR; that is not a shard measurement.
      line('validate repository', summary('99.000', 'example.SlowTest')),
      '',
    ].join('\n'))
    return file
  }
  try {
    const runs = [runLog('first.log', '1,000.5'), runLog('second.log', '999.5')]
    const result = spawnSync(process.execPath, [SCRIPT, '--generate-durations', output, ...runs], { encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr)
    assert.equal(readFileSync(output, 'utf8'), `${JSON.stringify({ 'example.FastTest': 0.004, 'example.SlowTest': 1000 }, null, 2)}\n`)

    // A single job's log or another workflow's log would silently drop most classes.
    const partial = path.join(directory, 'partial.log')
    writeFileSync(partial, `${line('java shard 1/10', summary('1.000', 'example.SlowTest'))}\n`)
    const rejected = spawnSync(process.execPath, [SCRIPT, '--generate-durations', output, runs[0], partial], { encoding: 'utf8' })
    assert.equal(rejected.status, 1)
    assert.match(rejected.stderr, /partial\.log must contain the logs of all 10 Java shard jobs/u)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
})

test('CLI writes the requested exclude file and reports every shard estimate', () => {
  const outputDirectory = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-java-shards-cli-'))
  const excludesFile = path.join(outputDirectory, 'excludes.txt')
  try {
    const result = spawnSync(process.execPath, [SCRIPT, '10', excludesFile], {
      cwd: ROOT,
      encoding: 'utf8',
    })
    assert.equal(result.status, 0, result.stderr)
    assert.equal(result.stdout.split('\n').filter(Boolean).length, 10)
    assert.match(result.stdout, /^shard 1\/10: \d+ classes, [\d.]+ seconds$/mu)
    assert.match(readFileSync(excludesFile, 'utf8'), /^\*\*\/\*\$\*\n/u)

    const invalid = spawnSync(process.execPath, [SCRIPT, '11', excludesFile], { cwd: ROOT, encoding: 'utf8' })
    assert.equal(invalid.status, 1)
    assert.match(invalid.stderr, /usage:/u)
  } finally {
    rmSync(outputDirectory, { recursive: true, force: true })
  }
})
