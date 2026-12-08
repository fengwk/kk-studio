import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const SCRIPT = fileURLToPath(import.meta.url)
const DURATION_FILE = path.join(path.dirname(SCRIPT), 'java-test-durations.json')
const SHARD_COUNT = 8
const SUREFIRE_INCLUDES = [/^Test/u, /Test$/u, /Tests$/u, /TestCase$/u]
const IGNORED_DIRECTORIES = new Set(['.git', '.workspace', 'node_modules', 'target'])

function compareText(left, right) {
  return left < right ? -1 : left > right ? 1 : 0
}

export function matchesSurefireName(simpleName) {
  return !simpleName.includes('$') && SUREFIRE_INCLUDES.some((pattern) => pattern.test(simpleName))
}

function sourceClassName(sourcePath) {
  const source = readFileSync(sourcePath, 'utf8')
  const packageName = source.match(/^\s*package\s+([\w.]+)\s*;/mu)?.[1]
  const simpleName = path.basename(sourcePath, '.java')
  return packageName ? `${packageName}.${simpleName}` : simpleName
}

/** Find Maven test classes selected by Surefire's default Java filename include patterns. */
export function discoverTestClasses(root) {
  const repositoryRoot = path.resolve(root)
  const found = []

  function visit(directory) {
    const entries = readdirSync(directory, { withFileTypes: true }).sort((left, right) => compareText(left.name, right.name))
    const testSourceRoot = path.join(directory, 'src', 'test', 'java')
    let files = []
    try {
      files = readdirSync(testSourceRoot, { withFileTypes: true })
    } catch (error) {
      if (error.code !== 'ENOENT') {
        throw error
      }
    }
    if (files.length > 0) {
      const module = path.relative(repositoryRoot, directory).split(path.sep).join('/') || '.'
      collectJavaFiles(testSourceRoot, (sourcePath) => {
        if (matchesSurefireName(path.basename(sourcePath, '.java'))) {
          found.push({ module, className: sourceClassName(sourcePath) })
        }
      })
    }

    for (const entry of entries) {
      if (entry.isDirectory() && !IGNORED_DIRECTORIES.has(entry.name)) {
        visit(path.join(directory, entry.name))
      }
    }
  }

  visit(repositoryRoot)
  return found.sort((left, right) => compareText(left.module, right.module) || compareText(left.className, right.className))
}

function collectJavaFiles(directory, callback) {
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    const fullPath = path.join(directory, entry.name)
    if (entry.isDirectory()) {
      collectJavaFiles(fullPath, callback)
    } else if (entry.isFile() && entry.name.endsWith('.java')) {
      callback(fullPath)
    }
  }
}

function readDurations(file = DURATION_FILE) {
  const durations = JSON.parse(readFileSync(file, 'utf8'))
  if (durations === null || typeof durations !== 'object' || Array.isArray(durations)) {
    throw new Error(`duration data must be an object: ${file}`)
  }
  return durations
}

function median(values) {
  const sorted = [...values].sort((left, right) => left - right)
  const middle = Math.floor(sorted.length / 2)
  return sorted.length % 2 === 0 ? (sorted[middle - 1] + sorted[middle]) / 2 : sorted[middle]
}

export function planShards(classes, durations, shardCount = SHARD_COUNT) {
  if (!Number.isInteger(shardCount) || shardCount < 1) {
    throw new Error('shardCount must be a positive integer')
  }
  const measured = Object.values(durations)
  if (measured.length === 0 || measured.some((duration) => !Number.isFinite(duration) || duration < 0)) {
    throw new Error('duration data must contain nonnegative measured durations')
  }
  const fallback = median(measured)
  const shards = Array.from({ length: shardCount }, (_, index) => ({ number: index + 1, classes: [], seconds: 0 }))
  // Surefire applies the same excludes file in every module, so identical class names must stay together.
  const groups = new Map()
  for (const item of classes) {
    const group = groups.get(item.className) ?? { classes: [], seconds: 0 }
    group.classes.push(item)
    group.seconds += Object.hasOwn(durations, item.className) ? durations[item.className] : fallback
    groups.set(item.className, group)
  }
  const sorted = [...groups.values()].sort((left, right) => right.seconds - left.seconds ||
    compareText(left.classes[0].module, right.classes[0].module) ||
    compareText(left.classes[0].className, right.classes[0].className))
  for (const group of sorted) {
    const shard = shards.reduce((best, current) =>
      current.seconds < best.seconds || (current.seconds === best.seconds && current.classes.length < best.classes.length) ? current : best)
    shard.classes.push(...group.classes)
    shard.seconds += group.seconds
  }
  return shards
}

export function excludesForShard(shards, shardNumber) {
  const shard = shards[shardNumber - 1]
  if (!shard) {
    throw new Error(`shard number must be between 1 and ${shards.length}`)
  }
  const classes = shards.flatMap((candidate) => candidate.number === shardNumber ? [] : candidate.classes)
  return ['**/*$*', ...new Set(classes.map(({ className }) => `${className.replaceAll('.', '/')}.java`).sort())]
}

function generateDurationData(inputFile, outputFile) {
  const records = readFileSync(inputFile, 'utf8').split(/\r?\n/u).filter(Boolean)
  const durations = Object.create(null)
  for (const [index, record] of records.entries()) {
    const match = record.match(/^\s*([\d.]+)\s+\d+\s+([\w.$]+)\s*$/u)
    if (!match) {
      throw new Error(`invalid measured duration record at ${inputFile}:${index + 1}`)
    }
    const seconds = Number(match[1])
    const className = match[2]
    if (!Number.isFinite(seconds) || seconds < 0) {
      throw new Error(`invalid measured duration at ${inputFile}:${index + 1}`)
    }
    // Keep its first Surefire measurement; the trailing duplicate is the separate distribution-JAR smoke execution.
    if (!(className in durations)) {
      durations[className] = seconds
    }
  }
  writeFileSync(outputFile, `${JSON.stringify(durations, null, 2)}\n`)
}

function main(args) {
  if (args[0] === '--generate-durations' && args.length === 3) {
    generateDurationData(path.resolve(args[1]), path.resolve(args[2]))
    return
  }
  if (args.length !== 2 || !/^[1-8]$/u.test(args[0])) {
    throw new Error('usage: node scripts/dev/ci/plan-java-shards.mjs <shard-number-1-to-8> <excludes-output>')
  }
  const shardNumber = Number(args[0])
  const root = process.cwd()
  const shards = planShards(discoverTestClasses(root), readDurations())
  for (const shard of shards) {
    process.stdout.write(`shard ${shard.number}/8: ${shard.classes.length} classes, ${shard.seconds.toFixed(3)} seconds\n`)
  }
  writeFileSync(path.resolve(args[1]), `${excludesForShard(shards, shardNumber).join('\n')}\n`)
}

if (process.argv[1] && path.resolve(process.argv[1]) === SCRIPT) {
  try {
    main(process.argv.slice(2))
  } catch (error) {
    process.stderr.write(`${error.message}\n`)
    process.exitCode = 1
  }
}
