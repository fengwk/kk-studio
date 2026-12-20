import { existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

import { SHARD_COUNT } from './wait-java-shards.mjs'
import { matchesSurefireName } from './plan-java-shards.mjs'

const SCRIPT = fileURLToPath(import.meta.url)
const SHARED_CHECK_ID = 'check-merged-line-coverage'
const CHAT_SPACE_CHECK_ID = 'check-chat-space-merged-coverage'
const SHARD_NAMES = Array.from({ length: SHARD_COUNT }, (_, index) => `java-shard-${index + 1}`)

function parseModules(pom) {
  const modules = []
  const block = pom.match(/<modules\b[^>]*>([\s\S]*?)<\/modules>/u)?.[1]
  if (block) {
    for (const match of block.matchAll(/<module\b[^>]*>\s*([^<]+?)\s*<\/module>/gu)) {
      modules.push(match[1])
    }
  }
  return modules
}

function checkExecutionIds(pom) {
  const ids = []
  for (const pluginMatch of pom.matchAll(/<plugin\b[^>]*>([\s\S]*?)<\/plugin>/gu)) {
    const plugin = pluginMatch[1]
    if (!/<artifactId\b[^>]*>\s*jacoco-maven-plugin\s*<\/artifactId>/u.test(plugin)) {
      continue
    }
    for (const executionMatch of plugin.matchAll(/<execution\b[^>]*>([\s\S]*?)<\/execution>/gu)) {
      const execution = executionMatch[1]
      if (/<goal\b[^>]*>\s*check\s*<\/goal>/u.test(execution)) {
        ids.push(execution.match(/<id\b[^>]*>\s*([^<]+?)\s*<\/id>/u)?.[1] ?? '')
      }
    }
  }
  return ids
}

function resolveMavenRoot(root) {
  const resolved = path.resolve(root)
  if (!existsSync(path.join(resolved, 'pom.xml')) && existsSync(path.join(resolved, 'server', 'pom.xml'))) {
    return path.join(resolved, 'server')
  }
  return resolved
}

/** Traverse only POMs reachable from the root reactor's declared modules. */
export function inspectReactor(root) {
  const repositoryRoot = resolveMavenRoot(root)
  const modules = []
  const checks = []
  const coverageChecks = []
  const visited = new Set()

  function visit(relativeDirectory) {
    const normalized = relativeDirectory || '.'
    if (visited.has(normalized)) {
      return
    }
    visited.add(normalized)
    const pomPath = path.join(repositoryRoot, normalized, 'pom.xml')
    if (!existsSync(pomPath)) {
      throw new Error(`reactor module has no pom.xml: ${normalized}`)
    }
    const pom = readFileSync(pomPath, 'utf8').replace(/<!--[\s\S]*?-->/gu, '')
    for (const id of checkExecutionIds(pom)) {
      if (normalized === 'apps/chat-space' && id === CHAT_SPACE_CHECK_ID) {
        coverageChecks.push(normalized)
        continue
      }
      if (id !== SHARED_CHECK_ID) {
        throw new Error(`unsupported JaCoCo check execution id '${id}' in ${normalized}/pom.xml`)
      }
      checks.push(normalized)
      coverageChecks.push(normalized)
    }
    modules.push(normalized)
    for (const declaredModule of parseModules(pom)) {
      visit(path.posix.normalize(path.posix.join(normalized === '.' ? '' : normalized, declaredModule)))
    }
  }

  visit('.')
  return {
    modules: [...new Set(modules)].sort(),
    checkedModules: [...new Set(checks)].sort(),
    coverageModules: [...new Set(coverageChecks)].sort(),
  }
}

function hasCompiledTests(root, module) {
  // The packaging job compiles tests with -DskipTests. Check actual classes independently of the source planner.
  const directory = path.join(root, module, 'target', 'test-classes')
  return existsSync(directory) && readdirSync(directory, { recursive: true, withFileTypes: true }).some((entry) =>
    entry.isFile() && entry.name.endsWith('.class') && matchesSurefireName(path.basename(entry.name, '.class')))
}

/** Merge all shard data and enforce coverage data for test and checked modules. */
export function mergeCoverage(root, artifactParent) {
  const repositoryRoot = resolveMavenRoot(root)
  const parent = path.resolve(artifactParent)
  const { modules, checkedModules, coverageModules } = inspectReactor(repositoryRoot)
  const requiredModules = new Set([...coverageModules, ...modules.filter((module) => hasCompiledTests(repositoryRoot, module))])
  const dataByModule = new Map()

  for (const shardName of SHARD_NAMES) {
    const shardDirectory = path.join(parent, shardName)
    if (!existsSync(shardDirectory) || !statSync(shardDirectory).isDirectory()) {
      throw new Error(`missing expected shard artifact directory: ${shardDirectory}`)
    }
    let shardHasData = false
    for (const module of modules) {
      const file = path.join(shardDirectory, module, 'target', 'jacoco.exec')
      if (!existsSync(file)) {
        continue
      }
      const data = readFileSync(file)
      if (data.length === 0) {
        continue
      }
      shardHasData = true
      const parts = dataByModule.get(module) ?? []
      parts.push(data)
      dataByModule.set(module, parts)
    }
    if (!shardHasData) {
      throw new Error(`shard artifact directory contains no module jacoco.exec data: ${shardDirectory}`)
    }
  }

  for (const module of [...requiredModules].sort()) {
    if (!dataByModule.has(module)) {
      throw new Error(`no merged JaCoCo execution data for required module: ${module}`)
    }
  }

  for (const [module, parts] of dataByModule) {
    const output = path.join(repositoryRoot, module, 'target', 'jacoco.exec')
    mkdirSync(path.dirname(output), { recursive: true })
    writeFileSync(output, Buffer.concat(parts))
  }
  return checkedModules
}

function main(args) {
  if (args.length !== 1) {
    throw new Error('usage: node scripts/dev/ci/merge-java-coverage.mjs <artifact-parent>')
  }
  const root = process.cwd()
  const checkedModules = mergeCoverage(root, args[0])
  process.stdout.write(`${checkedModules.join(',')}\n`)
}

if (process.argv[1] && path.resolve(process.argv[1]) === SCRIPT) {
  try {
    main(process.argv.slice(2))
  } catch (error) {
    process.stderr.write(`${error.message}\n`)
    process.exitCode = 1
  }
}
