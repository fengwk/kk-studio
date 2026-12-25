import { existsSync, readdirSync, statSync } from 'node:fs'
import path from 'node:path'
import { javaImports } from './support/java.mjs'
import { pomDependencies } from './support/maven.mjs'
import { isWithin, relativeFromRoot, walkFiles } from './support/repository.mjs'

/**
 * Maven 模块与分层：apps -> platform -> harness -> common。表中是每个模块允许声明的内部生产依赖（artifactId 去掉
 * `kk-studio-` 前缀；除空间产品具名依赖 canvas-runtime 编排画布资源外，产品之间在任何 scope 下均互不依赖，其余 test scope 依赖不受此表限制）；
 * platform 与 harness 不在生产中依赖 apps，platform-runtime 装配 agent-builtin，web 是唯一应用组合根（`null`）。
 */
const mavenRoot = 'server'
export const moduleDependencies = {
  'server/common': [],
  'server/mux': ['common'],
  'server/schema': [],
  'server/work': ['common'],
  'server/harness/environment': ['common'],
  'server/harness/model': ['common'],
  'server/harness/runtime': ['common', 'harness-environment', 'harness-model'],
  'server/harness/agent-builtin': ['common', 'harness-model', 'harness-runtime'],
  'server/harness/agent-local': ['common', 'harness-runtime'],
  'server/platform/plugin-api': ['common'],
  'server/platform/daemon-server': ['common', 'harness-environment', 'mux'],
  'server/platform/runtime': [
    'common',
    'mux',
    'work',
    'harness-environment',
    'harness-model',
    'harness-runtime',
    'harness-agent-builtin',
    'harness-agent-local',
    'platform-plugin-api',
    'platform-daemon-server',
  ],
  'server/apps/canvas/spi': ['common'],
  'server/apps/canvas/runtime': [
    'common',
    'work',
    'canvas-spi',
    'platform-plugin-api',
    'platform-runtime',
  ],
  'server/apps/chat-space': ['common', 'platform-runtime', 'canvas-runtime', 'work'],
  'server/apps/ide': ['common', 'harness-environment', 'platform-daemon-server', 'platform-runtime'],
  'server/plugins/comfyui': ['common', 'canvas-spi', 'platform-plugin-api'],
  'server/plugins/media': ['common', 'canvas-spi', 'platform-plugin-api'],
  'server/plugins/minimax-mavis': ['common', 'platform-plugin-api'],
  'server/plugins/opencli': ['common', 'canvas-spi', 'platform-plugin-api'],
  'server/web': null,
}

const appArtifactProducts = {
  'canvas-spi': 'canvas',
  'canvas-runtime': 'canvas',
  ide: 'ide',
  'chat-space': 'chat-space',
}

/** 插件只经平台插件 SPI 接触宿主：Harness contributor/tool 契约、Canvas Function SPI 与共享值类型。 */
const pluginImportPrefixes = [
  'fun.fengwk.kkstudio.platform.plugin.',
  'fun.fengwk.kkstudio.canvas.function.',
  'fun.fengwk.kkstudio.harness.contributor.api.',
  'fun.fengwk.kkstudio.harness.tool.',
  'fun.fengwk.kkstudio.common.',
]

/** 内核里的 SPI 与内置工具包只依赖契约，绝不触碰 runtime 内部实现。 */
const kernelContractPackages = ['api', 'tool', 'contributor', 'prompt']

function extractPomModules(context, pomRelativePath) {
  const source = context.read(pomRelativePath)
  const modulesBlock = source.match(/<modules>([\s\S]*?)<\/modules>/u)
  if (!modulesBlock) {
    return []
  }
  return [...modulesBlock[1].matchAll(/<module>\s*([^<\s]+)\s*<\/module>/gu)].map(
    (match) => match[1],
  )
}

function isIgnoredResidualShellDirectory(directoryPath) {
  let entries
  try {
    entries = readdirSync(directoryPath, { withFileTypes: true })
  } catch {
    return false
  }
  return (
    entries.length > 0 &&
    entries.every((child) => child.name === 'target' || child.name.startsWith('.'))
  )
}

export function checkModuleBoundaries(context) {
  const modulePaths = Object.keys(moduleDependencies)
  const aggregators = new Map()
  for (const modulePath of modulePaths) {
    const parent = path.posix.dirname(modulePath)
    aggregators.set(parent, [...(aggregators.get(parent) ?? []), path.posix.basename(modulePath)])
    for (let ancestor = parent; ancestor !== mavenRoot; ) {
      const above = path.posix.dirname(ancestor)
      const name = path.posix.basename(ancestor)
      if (!(aggregators.get(above) ?? []).includes(name)) {
        aggregators.set(above, [...(aggregators.get(above) ?? []), name])
      }
      ancestor = above
    }
  }
  for (const [aggregator, expected] of aggregators) {
    const pomPath = `${aggregator}/pom.xml`
    if (!existsSync(path.join(context.root, pomPath))) {
      context.addError(`missing aggregator POM: ${pomPath}`)
      continue
    }
    const actual = extractPomModules(context, pomPath)
    if (JSON.stringify([...actual].sort()) !== JSON.stringify([...expected].sort())) {
      context.addError(
        `${pomPath} modules mismatch: expected [${[...expected].sort().join(', ')}], found [${[...actual].sort().join(', ')}]`,
      )
    }
    // 聚合目录下不允许遗留未声明的模块目录。
    const aggregatorPath = path.join(context.root, aggregator)
    const directories = readdirSync(aggregatorPath, { withFileTypes: true })
      .filter(
        (entry) =>
          (entry.isDirectory() ||
            (entry.isSymbolicLink() &&
              existsSync(path.join(aggregatorPath, entry.name)) &&
              statSync(path.join(aggregatorPath, entry.name)).isDirectory())) &&
          entry.name !== 'target' &&
          entry.name !== 'src' &&
          !entry.name.startsWith('.') &&
          !isIgnoredResidualShellDirectory(path.join(aggregatorPath, entry.name)),
      )
      .map((entry) => entry.name)
      .sort()
    if (JSON.stringify(directories) !== JSON.stringify([...expected].sort())) {
      context.addError(
        `${aggregator} directories mismatch: expected [${[...expected].sort().join(', ')}], found [${directories.join(', ')}]`,
      )
    }
  }

  for (const [modulePath, allowed] of Object.entries(moduleDependencies)) {
    const pomPath = `${modulePath}/pom.xml`
    if (!existsSync(path.join(context.root, pomPath))) {
      context.addError(`missing module POM: ${pomPath}`)
      continue
    }
    for (const dependency of pomDependencies(context, pomPath)) {
      if (dependency.groupId !== 'fun.fengwk.kk-studio') {
        continue
      }
      const name = dependency.artifactId.replace(/^kk-studio-/u, '')
      if (allowed === null) {
        if ((name.startsWith('plugin-') || name === 'schema') && dependency.scope !== 'runtime') {
          context.addError(`${pomPath}: ${dependency.artifactId} must use runtime scope`)
        }
        continue
      }
      if (dependency.scope === 'test') {
        const targetApp = appArtifactProducts[name]
        const currentApp = modulePath.startsWith('server/apps/') ? modulePath.split('/')[2] : null
        if (currentApp && targetApp && targetApp !== currentApp && !allowed.includes(name)) {
          context.addError(`${pomPath}: ${modulePath} must not depend on ${dependency.artifactId}`)
        }
        continue
      }
      if (!allowed.includes(name)) {
        context.addError(`${pomPath}: ${modulePath} must not depend on ${dependency.artifactId}`)
      }
    }
  }

  for (const modulePath of modulePaths.filter((value) => value.startsWith('server/plugins/'))) {
    const pluginPackage = `fun.fengwk.kkstudio.plugin.${path.posix.basename(modulePath).replaceAll('-', '')}.`
    for (const { file, imported } of javaImports(context, path.join(context.root, modulePath, 'src/main/java'))) {
      if (
        imported.startsWith('fun.fengwk.kkstudio.') &&
        !imported.startsWith(pluginPackage) &&
        !pluginImportPrefixes.some((prefix) => imported.startsWith(prefix))
      ) {
        context.addError(`${file}: plugins may only import the platform plugin SPI, found ${imported}`)
      }
    }
  }

  for (const contractPackage of kernelContractPackages) {
    const directory = path.join(
      context.root,
      'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness',
      contractPackage,
    )
    for (const { file, imported } of javaImports(context, directory)) {
      if (imported.startsWith('fun.fengwk.kkstudio.harness.runtime.')) {
        context.addError(`${file}: kernel contract packages must not import runtime internals (${imported})`)
      }
    }
  }

  // 内置工具实现只由目录注册；Harness 核心其余包按 api.tool.BuiltinTools 的身份识别，不依赖实现。
  const harnessCore = 'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness'
  for (const { file, imported } of javaImports(context, path.join(context.root, harnessCore))) {
    if (
      imported.startsWith('fun.fengwk.kkstudio.harness.contributor.builtin.') &&
      !isWithin(file, `${harnessCore}/contributor/builtin`)
    ) {
      context.addError(`${file}: Harness core must not import builtin tool implementations (${imported})`)
    }
  }
}

/** 内核与 Common 的生产包必须包含 package-info 和 Javadoc。 */
const packageDocumentedModules = [
  'server/common',
  'server/harness/environment',
  'server/harness/model',
  'server/harness/runtime',
  'server/harness/agent-builtin',
  'server/harness/agent-local',
]

function walkJavaSourceDirectories(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (!entry.isDirectory() || entry.name === 'target' || entry.name === 'generated') {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    return [absolutePath, ...walkJavaSourceDirectories(absolutePath)]
  })
}

function productionPackages(context, modulePath) {
  const srcMainJava = path.join(context.root, modulePath, 'src/main/java')
  if (!existsSync(srcMainJava)) {
    return []
  }
  const dirs = [srcMainJava, ...walkJavaSourceDirectories(srcMainJava)]
  return dirs.flatMap((dir) => {
    let entries = []
    try {
      entries = readdirSync(dir, { withFileTypes: true })
    } catch {
      return []
    }
    const hasProductionJava = entries.some((entry) => {
      return (
        entry.isFile() &&
        entry.name.endsWith('.java') &&
        entry.name !== 'package-info.java' &&
        entry.name !== 'module-info.java'
      )
    })
    if (!hasProductionJava) {
      return []
    }
    const relativePackagePath = path.relative(srcMainJava, dir).split(path.sep).join('/')
    return [
      {
        dir,
        name: relativePackagePath.split('/').join('.'),
      },
    ]
  })
}

/**
 * Java 包在 Maven 模块之间全局唯一（无论出现在 main 还是 test）。
 * 同一模块内部的 main 与 test 可以同名。
 */
function packageOwners(context) {
  const owners = new Map()
  function visitModule(modulePath) {
    const pomPath = path.join(modulePath, 'pom.xml')
    if (!existsSync(path.join(context.root, pomPath))) {
      return
    }
    for (const sourceSet of ['main', 'test']) {
      const sourceRoot = path.join(context.root, modulePath, 'src', sourceSet, 'java')
      for (const file of walkFiles(sourceRoot).filter((file) => file.endsWith('.java'))) {
        const match = context
          .read(relativeFromRoot(context, file))
          .match(/^\s*package\s+([\w.]+)\s*;/mu)
        if (!match) {
          continue
        }
        const name = match[1]
        if (!owners.has(name)) {
          owners.set(name, new Set())
        }
        owners.get(name).add(modulePath || '.')
      }
    }
    for (const match of context.read(pomPath).matchAll(/<module>\s*([^<]+?)\s*<\/module>/gu)) {
      visitModule(path.posix.join(modulePath, match[1]))
    }
  }
  visitModule(mavenRoot)
  return owners
}

export function checkUniquePackages(context) {
  for (const [name, modules] of packageOwners(context)) {
    if (modules.size < 2) {
      continue
    }
    context.addError(
      `Java package shared across Maven modules: ${name} (${[...modules].sort().join(', ')})`,
    )
  }
}

export function checkPackageInfo(context) {
  for (const modulePath of packageDocumentedModules) {
    for (const { dir, name: expectedPackageName } of productionPackages(context, modulePath)) {
      const packageInfoPath = path.join(dir, 'package-info.java')
      const relativePackageInfoPath = relativeFromRoot(context, packageInfoPath)

      if (!existsSync(packageInfoPath)) {
        context.addError(`missing package-info.java: ${relativePackageInfoPath}`)
        continue
      }

      const content = context.read(relativePackageInfoPath)
      const packageMatch = content.match(/\bpackage\s+([a-zA-Z0-9_.]+)\s*;/u)
      if (!packageMatch) {
        context.addError(`missing package declaration in ${relativePackageInfoPath}`)
        continue
      }
      const declaredPackage = packageMatch[1]
      if (declaredPackage !== expectedPackageName) {
        context.addError(
          `package declaration mismatch in ${relativePackageInfoPath}: expected '${expectedPackageName}', found '${declaredPackage}'`,
        )
        continue
      }

      const beforePackage = content.slice(0, packageMatch.index)
      const javadocMatch = beforePackage.match(/\/\*\*([\s\S]*?)\*\//u)
      if (!javadocMatch) {
        context.addError(`missing package Javadoc in ${relativePackageInfoPath}`)
        continue
      }
      const javadocText = javadocMatch[1].replace(/^\s*\* ?/gm, '').trim()
      if (javadocText.length === 0) {
        context.addError(`empty package Javadoc in ${relativePackageInfoPath}`)
      }
    }
  }
}
