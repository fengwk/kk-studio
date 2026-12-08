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

test('duration generation keeps the first measured class time and writes JSON', () => {
  const directory = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-java-shard-durations-'))
  const input = path.join(directory, 'class-times.txt')
  const output = path.join(directory, 'durations.json')
  try {
    writeFileSync(input, [
      '1.250 2 example.FirstTest',
      '2.000 2 example.FirstTest',
      '0.000 1 example.FastTest',
      '',
    ].join('\n'))
    const result = spawnSync(process.execPath, [SCRIPT, '--generate-durations', input, output], { encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr)
    assert.deepEqual(JSON.parse(readFileSync(output, 'utf8')), {
      'example.FirstTest': 1.25,
      'example.FastTest': 0,
    })
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
})

test('CLI writes the requested exclude file and reports every shard estimate', () => {
  const outputDirectory = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-java-shards-cli-'))
  const excludesFile = path.join(outputDirectory, 'excludes.txt')
  try {
    const result = spawnSync(process.execPath, [SCRIPT, '1', excludesFile], {
      cwd: ROOT,
      encoding: 'utf8',
    })
    assert.equal(result.status, 0, result.stderr)
    assert.equal(result.stdout.split('\n').filter(Boolean).length, 8)
    assert.match(result.stdout, /^shard 1\/8: \d+ classes, [\d.]+ seconds$/mu)
    assert.match(readFileSync(excludesFile, 'utf8'), /^\*\*\/\*\$\*\n/u)

    const invalid = spawnSync(process.execPath, [SCRIPT, '9', excludesFile], { cwd: ROOT, encoding: 'utf8' })
    assert.equal(invalid.status, 1)
    assert.match(invalid.stderr, /usage:/u)
  } finally {
    rmSync(outputDirectory, { recursive: true, force: true })
  }
})
