#!/usr/bin/env node

import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import path from 'node:path'
import { releaseGuards } from './release-guards.mjs'
import { repositoryRoot as resolveDefaultRoot } from '../../lib/repo-root.mjs'

function resolveRepositoryRoot() {
  const args = process.argv.slice(2)
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--root' && i + 1 < args.length) {
      return path.resolve(args[i + 1])
    }
  }
  return resolveDefaultRoot()
}

const repositoryRoot = resolveRepositoryRoot()
const docsRoot = path.join(repositoryRoot, 'docs')

const serverDocuments = [
  'README.md',
  'canvas/README.md',
  'canvas/function-runtime.md',
  'canvas/graph-and-commands.md',
  'canvas/spec.md',
  'chat-space/README.md',
  'chat-space/access-and-revocation.md',
  'chat-space/data-model.md',
  'chat-space/directory-and-resources.md',
  'chat-space/membership-and-sharing.md',
  'chat-space/schedules.md',
  'common.md',
  'harness/README.md',
  'harness/builtin-agent.md',
  'harness/builtin-tools.md',
  'harness/environment.md',
  'harness/local-agent.md',
  'harness/model.md',
  'harness/runtime.md',
  'ide/README.md',
  'ide/session-and-isolation.md',
  'ide/spec.md',
  'platform/README.md',
  'platform/data-model.md',
  'platform/l1-cluster-infra.md',
  'platform/l2-catalog.md',
  'platform/l2-environment.md',
  'platform/l2-identity-settings.md',
  'platform/l2-plugin-host.md',
  'platform/l2-storage.md',
  'platform/l3-harness-platform.md',
  'platform/l3-harness-platform-spec.md',
  'platform-plugin-api.md',
  'plugins.md',
  'schema.md',
  'web/README.md',
  'web/client-events.md',
  'web/client-events-spec.md',
  'web/cluster-forwarding.md',
  'web/daemon-ingress.md',
  'web/http-boundary.md',
  'web/http-boundary-spec.md',
  'web/lifecycle.md',
  'web/lifecycle-spec.md',
  'work.md',
]

const clientWebDocuments = [
  'README.md',
  'design-system.md',
  'settings-and-catalog.md',
  'transport-and-events.md',
  'workspace-and-panes.md',
]

const environmentDocuments = [
  'README.md',
  'kk-cli.md',
  'runtime-and-capabilities.md',
  'spec.md',
]

const devDocuments = [
  'README.md',
  'architecture-rules.md',
  'testing-and-ci.md',
  'docs-guide.md',
]

const documentPaths = [
  'docs/README.md',
  'docs/system-design.md',
  'docs/connection-and-capabilities.md',
  'docs/mux.md',
  ...devDocuments.map((name) => `docs/dev/${name}`),
  ...serverDocuments.map((name) => `docs/server/${name}`),
  ...clientWebDocuments.map((name) => `docs/client/web/${name}`),
  ...environmentDocuments.map((name) => `docs/environment/${name}`),
  'docs/operations/deployment.md',
  'docs/operations/environment-daemon.md',
]

/**
 * 三角色递归文档架构与归属树声明：
 * - arch：Architecture（按三端与子模块向下递归，根节点的 parent 为 null，其余 arch 归属直接上级 arch）
 * - design：Design（归属对应 arch，仅允许向下引用 spec，禁止 design 间横跳）
 * - spec：Spec（归属对应 arch，允许按底层依赖方向引用更底层 spec，全图无环）
 */
const documentNodes = {
  'docs/system-design.md': { role: 'arch', parent: null },

  'docs/dev/README.md': { role: 'arch', parent: 'docs/system-design.md' },
  'docs/server/README.md': { role: 'arch', parent: 'docs/system-design.md' },
  'docs/client/web/README.md': { role: 'arch', parent: 'docs/system-design.md' },
  'docs/environment/README.md': { role: 'arch', parent: 'docs/system-design.md' },

  'docs/server/canvas/README.md': { role: 'arch', parent: 'docs/server/README.md' },
  'docs/server/chat-space/README.md': { role: 'arch', parent: 'docs/server/README.md' },
  'docs/server/harness/README.md': { role: 'arch', parent: 'docs/server/README.md' },
  'docs/server/ide/README.md': { role: 'arch', parent: 'docs/server/README.md' },
  'docs/server/platform/README.md': { role: 'arch', parent: 'docs/server/README.md' },
  'docs/server/web/README.md': { role: 'arch', parent: 'docs/server/README.md' },

  'docs/dev/architecture-rules.md': { role: 'design', parent: 'docs/dev/README.md' },
  'docs/dev/docs-guide.md': { role: 'design', parent: 'docs/dev/README.md' },
  'docs/dev/testing-and-ci.md': { role: 'design', parent: 'docs/dev/README.md' },
  'docs/server/canvas/function-runtime.md': { role: 'design', parent: 'docs/server/canvas/README.md' },
  'docs/server/canvas/graph-and-commands.md': { role: 'design', parent: 'docs/server/canvas/README.md' },
  'docs/server/chat-space/access-and-revocation.md': { role: 'design', parent: 'docs/server/chat-space/README.md' },
  'docs/server/chat-space/directory-and-resources.md': { role: 'design', parent: 'docs/server/chat-space/README.md' },
  'docs/server/chat-space/membership-and-sharing.md': { role: 'design', parent: 'docs/server/chat-space/README.md' },
  'docs/server/chat-space/schedules.md': { role: 'design', parent: 'docs/server/chat-space/README.md' },
  'docs/environment/runtime-and-capabilities.md': { role: 'design', parent: 'docs/environment/README.md' },
  'docs/client/web/design-system.md': { role: 'design', parent: 'docs/client/web/README.md' },
  'docs/client/web/settings-and-catalog.md': { role: 'design', parent: 'docs/client/web/README.md' },
  'docs/client/web/transport-and-events.md': { role: 'design', parent: 'docs/client/web/README.md' },
  'docs/client/web/workspace-and-panes.md': { role: 'design', parent: 'docs/client/web/README.md' },
  'docs/server/harness/builtin-agent.md': { role: 'design', parent: 'docs/server/harness/README.md' },
  'docs/server/harness/local-agent.md': { role: 'design', parent: 'docs/server/harness/README.md' },
  'docs/server/harness/runtime.md': { role: 'design', parent: 'docs/server/harness/README.md' },
  'docs/server/ide/session-and-isolation.md': { role: 'design', parent: 'docs/server/ide/README.md' },
  'docs/server/platform/l1-cluster-infra.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l2-catalog.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l2-environment.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l2-identity-settings.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l2-plugin-host.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l2-storage.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l3-harness-platform.md': { role: 'design', parent: 'docs/server/platform/README.md' },
  'docs/server/plugins.md': { role: 'design', parent: 'docs/server/README.md' },
  'docs/server/web/client-events.md': { role: 'design', parent: 'docs/server/web/README.md' },
  'docs/server/web/cluster-forwarding.md': { role: 'design', parent: 'docs/server/web/README.md' },
  'docs/server/web/daemon-ingress.md': { role: 'design', parent: 'docs/server/web/README.md' },
  'docs/server/web/http-boundary.md': { role: 'design', parent: 'docs/server/web/README.md' },
  'docs/server/web/lifecycle.md': { role: 'design', parent: 'docs/server/web/README.md' },
  'docs/operations/deployment.md': { role: 'design', parent: 'docs/system-design.md' },
  'docs/operations/environment-daemon.md': { role: 'design', parent: 'docs/system-design.md' },

  'docs/connection-and-capabilities.md': { role: 'spec', parent: 'docs/system-design.md' },
  'docs/mux.md': { role: 'spec', parent: 'docs/system-design.md' },
  'docs/server/canvas/spec.md': { role: 'spec', parent: 'docs/server/canvas/README.md' },
  'docs/server/chat-space/data-model.md': { role: 'spec', parent: 'docs/server/chat-space/README.md' },
  'docs/server/common.md': { role: 'spec', parent: 'docs/server/README.md' },
  'docs/environment/spec.md': { role: 'spec', parent: 'docs/environment/README.md' },
  'docs/environment/kk-cli.md': { role: 'spec', parent: 'docs/environment/README.md' },
  'docs/server/harness/builtin-tools.md': { role: 'spec', parent: 'docs/server/harness/README.md' },
  'docs/server/harness/environment.md': { role: 'spec', parent: 'docs/server/harness/README.md' },
  'docs/server/harness/model.md': { role: 'spec', parent: 'docs/server/harness/README.md' },
  'docs/server/ide/spec.md': { role: 'spec', parent: 'docs/server/ide/README.md' },
  'docs/server/platform-plugin-api.md': { role: 'spec', parent: 'docs/server/README.md' },
  'docs/server/platform/data-model.md': { role: 'spec', parent: 'docs/server/platform/README.md' },
  'docs/server/platform/l3-harness-platform-spec.md': { role: 'spec', parent: 'docs/server/platform/README.md' },
  'docs/server/schema.md': { role: 'spec', parent: 'docs/server/README.md' },
  'docs/server/web/client-events-spec.md': { role: 'spec', parent: 'docs/server/web/README.md' },
  'docs/server/web/http-boundary-spec.md': { role: 'spec', parent: 'docs/server/web/README.md' },
  'docs/server/web/lifecycle-spec.md': { role: 'spec', parent: 'docs/server/web/README.md' },
  'docs/server/work.md': { role: 'spec', parent: 'docs/server/README.md' },
}

const topLevelEntryTargets = [
  'docs/system-design.md',
  'docs/dev/README.md',
  'docs/connection-and-capabilities.md',
  'docs/mux.md',
  'docs/operations/deployment.md',
  'docs/operations/environment-daemon.md',
]

const multiDocRoots = [
  'docs/dev/',
  'docs/server/',
  'docs/client/web/',
  'docs/environment/',
]
const markdownSurfaces = [
  'README.md',
  'scripts/README.md',
  ...documentPaths,
  'deploy/local/README.md',
  'deploy/test/README.md',
  'environment/README.md',
  'environment/localagent-bridge/README.md',
]
const checkableTopLevels = new Set([
  'AGENTS.md',
  'README.md',
  'client',
  'deploy',
  'environment',
  'scripts',
  'server',
])
const generatedPathMarkers = ['/target/', '/coverage/', '/reports/']

const errors = []

function addError(message) {
  errors.push(message)
}

function read(relativePath) {
  const absolutePath = path.join(repositoryRoot, relativePath)
  try {
    return readFileSync(absolutePath, 'utf8')
  } catch {
    return ''
  }
}

function relativeFromRoot(absolutePath) {
  return path.relative(repositoryRoot, absolutePath).split(path.sep).join('/')
}

function walkFiles(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const absolutePath = path.join(directory, entry.name)
    return entry.isDirectory() ? walkFiles(absolutePath) : [absolutePath]
  })
}

function walkDirectories(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (!entry.isDirectory()) {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    return [absolutePath, ...walkDirectories(absolutePath)]
  })
}

function walkRepositoryFiles(directory) {
  if (!existsSync(directory)) {
    return []
  }
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (['.git', '.workspace', 'node_modules', 'target', 'dist', 'coverage', 'reports'].includes(entry.name)) {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    return entry.isDirectory() ? walkRepositoryFiles(absolutePath) : [absolutePath]
  })
}

function outsideFencedCode(source) {
  let fence = null
  const lines = []
  for (const line of source.split(/\r?\n/u)) {
    const fenceMatch = line.match(/^\s*(`{3,}|~{3,})/)
    if (fenceMatch) {
      const marker = fenceMatch[1][0]
      if (fence === null) {
        fence = marker
      } else if (fence === marker) {
        fence = null
      }
      lines.push('')
    } else {
      lines.push(fence === null ? line : '')
    }
  }
  return lines.join('\n')
}

function markdownLinks(source) {
  const links = []
  const pattern = /!?\[[^\]]*]\(([^)\n]+)\)/g
  for (const match of outsideFencedCode(source).matchAll(pattern)) {
    let destination = match[1].trim()
    if (destination.startsWith('<') && destination.includes('>')) {
      destination = destination.slice(1, destination.indexOf('>'))
    } else {
      destination = destination.split(/\s+/u, 1)[0]
    }
    links.push(destination)
  }
  return links
}

function localLinkPath(documentPath, destination) {
  if (!destination || destination.startsWith('#')) {
    return null
  }
  if (/^(?:[a-z][a-z\d+.-]*:|\/\/)/iu.test(destination)) {
    return null
  }
  const withoutFragment = destination.split(/[?#]/u, 1)[0]
  if (!withoutFragment) {
    return null
  }
  try {
    const resolved = path.resolve(
      repositoryRoot,
      path.dirname(documentPath),
      decodeURIComponent(withoutFragment),
    )
    const relative = path.relative(repositoryRoot, resolved)
    if (relative === '..' || relative.startsWith(`..${path.sep}`) || path.isAbsolute(relative)) {
      return false
    }
    return resolved
  } catch {
    return false
  }
}

function fenceAndHeadingCount(source) {
  return outsideFencedCode(source)
    .split(/\r?\n/u)
    .filter((line) => /^#\s+\S/u.test(line))
    .length
}

function inlineCodeValues(source) {
  const withoutLinks = outsideFencedCode(source).replace(/!?\[[^\]]*]\([^)]+\)/g, '')
  return [...withoutLinks.matchAll(/`([^`\n]+)`/g)].map((match) => match[1].trim())
}

function looksLikeCheckablePath(value) {
  if (!value || /\s/u.test(value)) {
    return false
  }
  if (
    value.startsWith('/') ||
    value.startsWith('$') ||
    value.startsWith('@') ||
    value.startsWith('classpath:') ||
    value.includes('://') ||
    value.includes('*') ||
    value.includes('{') ||
    value.includes('}') ||
    value.includes('<') ||
    value.includes('>') ||
    value.includes('=') ||
    value.includes('|') ||
    value.includes('\\') ||
    generatedPathMarkers.some((marker) => value.includes(marker))
  ) {
    return false
  }
  const firstSegment = value.split('/', 1)[0]
  return checkableTopLevels.has(firstSegment) || checkableTopLevels.has(value)
}

function checkFixedLayout() {
  const expected = new Set(documentPaths)
  const expectedDirectories = new Set([
    'docs',
    'docs/client',
    'docs/client/web',
    'docs/dev',
    'docs/environment',
    'docs/operations',
    'docs/server',
    'docs/server/canvas',
    'docs/server/chat-space',
    'docs/server/harness',
    'docs/server/ide',
    'docs/server/platform',
    'docs/server/web',
  ])
  const actual = new Set(
    walkFiles(docsRoot).map((absolutePath) => relativeFromRoot(absolutePath)),
  )
  const actualDirectories = new Set(
    [docsRoot, ...walkDirectories(docsRoot)].map(relativeFromRoot),
  )
  for (const relativePath of expected) {
    if (!existsSync(path.join(repositoryRoot, relativePath))) {
      addError(`missing fixed document: ${relativePath}`)
    }
  }
  for (const relativePath of actual) {
    if (!expected.has(relativePath)) {
      addError(`unexpected docs file: ${relativePath}`)
    }
  }
  for (const relativePath of actualDirectories) {
    if (!expectedDirectories.has(relativePath)) {
      addError(`unexpected docs directory: ${relativePath}`)
    }
  }
}

function checkHeadings() {
  for (const relativePath of markdownSurfaces) {
    const absolutePath = path.join(repositoryRoot, relativePath)
    if (!existsSync(absolutePath)) {
      addError(`missing markdown surface: ${relativePath}`)
      continue
    }
    const headings = fenceAndHeadingCount(read(relativePath))
    if (headings !== 1) {
      addError(`${relativePath}: expected exactly one H1 outside fenced code, found ${headings}`)
    }
  }
}

function checkLinks() {
  for (const relativePath of markdownSurfaces.filter((candidate) => candidate.startsWith('docs/'))) {
    const source = read(relativePath)
    for (const destination of markdownLinks(source)) {
      const absoluteTarget = localLinkPath(relativePath, destination)
      if (absoluteTarget === false) {
        addError(`${relativePath}: invalid relative link ${destination}`)
      } else if (absoluteTarget !== null && !existsSync(absoluteTarget)) {
        addError(`${relativePath}: broken relative link ${destination}`)
      }
    }
  }

  const topLevelLinkSurfaces = [
    'README.md',
    'scripts/README.md',
    'docs/README.md',
    ...devDocuments.map((name) => `docs/dev/${name}`),
    'docs/operations/deployment.md',
    'deploy/local/README.md',
    'deploy/test/README.md',
  ]
  for (const relativePath of topLevelLinkSurfaces) {
    const source = read(relativePath)
    for (const destination of markdownLinks(source)) {
      const absoluteTarget = localLinkPath(relativePath, destination)
      if (absoluteTarget === false) {
        addError(`${relativePath}: invalid relative link ${destination}`)
      } else if (absoluteTarget !== null && !existsSync(absoluteTarget)) {
        addError(`${relativePath}: broken relative link ${destination}`)
      }
    }
  }

  const indexLinks = markdownLinks(read('docs/README.md'))
  const resolvedIndexTargets = new Set(
    indexLinks
      .map((destination) => localLinkPath('docs/README.md', destination))
      .filter((resolved) => resolved !== null && resolved !== false)
      .map((resolved) => relativeFromRoot(resolved)),
  )
  for (const target of topLevelEntryTargets) {
    if (!resolvedIndexTargets.has(target)) {
      addError(`docs/README.md does not link to top-level entry ${target}`)
    }
  }
  for (const target of resolvedIndexTargets) {
    if (multiDocRoots.some((prefix) => target.startsWith(prefix) && !target.endsWith('/README.md'))) {
      addError(`docs/README.md must stay thin and not link directly to leaf ${target}`)
    }
  }

  for (const relativePath of [
    ...devDocuments.map((name) => `docs/dev/${name}`),
    ...serverDocuments.map((name) => `docs/server/${name}`),
    ...clientWebDocuments.map((name) => `docs/client/web/${name}`),
    ...environmentDocuments.map((name) => `docs/environment/${name}`),
    'docs/mux.md',
    'docs/operations/deployment.md',
  ]) {
    const hasSystemLink = markdownLinks(read(relativePath)).some((destination) => {
      const resolved = localLinkPath(relativePath, destination)
      return resolved !== null && resolved !== false && relativeFromRoot(resolved) === 'docs/system-design.md'
    })
    if (!hasSystemLink) {
      addError(`${relativePath}: missing parent System link`)
    }
  }
}

function checkInlineSourcePaths() {
  for (const relativePath of markdownSurfaces) {
    const source = read(relativePath)
    const linkedTargets = new Set(
      markdownLinks(source)
        .map((destination) => localLinkPath(relativePath, destination))
        .filter((target) => target !== null && target !== false)
        .map((target) => path.resolve(target)),
    )
    const reportedUnlinkedPaths = new Set()
    for (const value of inlineCodeValues(source)) {
      if (!looksLikeCheckablePath(value)) {
        continue
      }
      const absolutePath = path.join(repositoryRoot, value)
      if (!existsSync(absolutePath)) {
        addError(`${relativePath}: missing inline repository path ${value}`)
      } else if (
        (value.includes('/') || value.includes('.')) &&
        ![...linkedTargets].some((target) => {
          const resolvedPath = path.resolve(absolutePath)
          if (target === resolvedPath) {
            return true
          }
          return (
            statSync(resolvedPath).isDirectory() &&
            path.relative(resolvedPath, target) !== '..' &&
            !path.relative(resolvedPath, target).startsWith(`..${path.sep}`)
          )
        }) &&
        !reportedUnlinkedPaths.has(value)
      ) {
        addError(`${relativePath}: inline repository path must also be linked ${value}`)
        reportedUnlinkedPaths.add(value)
      }
    }
  }
}

function extractPomModules(pomRelativePath) {
  const source = read(pomRelativePath)
  const modulesBlock = source.match(/<modules>([\s\S]*?)<\/modules>/u)
  if (!modulesBlock) {
    return []
  }
  return [...modulesBlock[1].matchAll(/<module>\s*([^<\s]+)\s*<\/module>/gu)].map(
    (match) => match[1],
  )
}

/**
 * Maven 模块与分层：apps -> platform -> harness -> common。表中是每个模块允许声明的内部生产依赖（artifactId 去掉
 * `kk-studio-` 前缀；除空间产品具名依赖 canvas-runtime 编排画布资源外，产品之间在任何 scope 下均互不依赖，其余 test scope 依赖不受此表限制）；
 * platform 与 harness 不在生产中依赖 apps，platform-runtime 装配 agent-builtin，web 是唯一应用组合根（`null`）。
 */
const mavenRoot = 'server'
const moduleDependencies = {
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

function pomDependencies(pomRelativePath) {
  const source = read(pomRelativePath).replace(/<!--[\s\S]*?-->/gu, '')
  const block = source.match(/<dependencies>([\s\S]*?)<\/dependencies>/u)
  if (!block) {
    return []
  }
  return [...block[1].matchAll(/<dependency>([\s\S]*?)<\/dependency>/gu)].map((match) => {
    const tag = (name) => match[1].match(new RegExp(`<${name}>\\s*([^<\\s]+)\\s*</${name}>`, 'u'))?.[1]
    return {
      groupId: tag('groupId'),
      artifactId: tag('artifactId'),
      scope: tag('scope') ?? 'compile',
    }
  })
}

function lineNumberAt(source, index) {
  return source.slice(0, index).split('\n').length
}

function javaImportsForFile(relativePath) {
  const source = read(relativePath)
  return [...source.matchAll(/^\s*import\s+(?:static\s+)?([\w.*]+)\s*;/gmu)].map((match) => ({
    file: relativePath,
    imported: match[1],
    line: lineNumberAt(source, match.index),
  }))
}

function javaImports(directory) {
  return walkFiles(directory)
    .filter((filePath) => filePath.endsWith('.java'))
    .flatMap((filePath) => javaImportsForFile(relativeFromRoot(filePath)))
}

function fileLines(relativePath) {
  return read(relativePath)
    .split(/\r?\n/u)
    .map((line, index) => ({ line: index + 1, text: line }))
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

function checkModuleBoundaries() {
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
    if (!existsSync(path.join(repositoryRoot, pomPath))) {
      addError(`missing aggregator POM: ${pomPath}`)
      continue
    }
    const actual = extractPomModules(pomPath)
    if (JSON.stringify([...actual].sort()) !== JSON.stringify([...expected].sort())) {
      addError(
        `${pomPath} modules mismatch: expected [${[...expected].sort().join(', ')}], found [${[...actual].sort().join(', ')}]`,
      )
    }
    // 聚合目录下不允许遗留未声明的模块目录。
    const aggregatorPath = path.join(repositoryRoot, aggregator)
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
      addError(
        `${aggregator} directories mismatch: expected [${[...expected].sort().join(', ')}], found [${directories.join(', ')}]`,
      )
    }
  }

  for (const [modulePath, allowed] of Object.entries(moduleDependencies)) {
    const pomPath = `${modulePath}/pom.xml`
    if (!existsSync(path.join(repositoryRoot, pomPath))) {
      addError(`missing module POM: ${pomPath}`)
      continue
    }
    for (const dependency of pomDependencies(pomPath)) {
      if (dependency.groupId !== 'fun.fengwk.kk-studio') {
        continue
      }
      const name = dependency.artifactId.replace(/^kk-studio-/u, '')
      if (allowed === null) {
        if ((name.startsWith('plugin-') || name === 'schema') && dependency.scope !== 'runtime') {
          addError(`${pomPath}: ${dependency.artifactId} must use runtime scope`)
        }
        continue
      }
      if (dependency.scope === 'test') {
        const targetApp = appArtifactProducts[name]
        const currentApp = modulePath.startsWith('server/apps/') ? modulePath.split('/')[2] : null
        if (currentApp && targetApp && targetApp !== currentApp && !allowed.includes(name)) {
          addError(`${pomPath}: ${modulePath} must not depend on ${dependency.artifactId}`)
        }
        continue
      }
      if (!allowed.includes(name)) {
        addError(`${pomPath}: ${modulePath} must not depend on ${dependency.artifactId}`)
      }
    }
  }

  for (const modulePath of modulePaths.filter((value) => value.startsWith('server/plugins/'))) {
    const pluginPackage = `fun.fengwk.kkstudio.plugin.${path.posix.basename(modulePath).replaceAll('-', '')}.`
    for (const { file, imported } of javaImports(path.join(repositoryRoot, modulePath, 'src/main/java'))) {
      if (
        imported.startsWith('fun.fengwk.kkstudio.') &&
        !imported.startsWith(pluginPackage) &&
        !pluginImportPrefixes.some((prefix) => imported.startsWith(prefix))
      ) {
        addError(`${file}: plugins may only import the platform plugin SPI, found ${imported}`)
      }
    }
  }

  for (const contractPackage of kernelContractPackages) {
    const directory = path.join(
      repositoryRoot,
      'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness',
      contractPackage,
    )
    for (const { file, imported } of javaImports(directory)) {
      if (imported.startsWith('fun.fengwk.kkstudio.harness.runtime.')) {
        addError(`${file}: kernel contract packages must not import runtime internals (${imported})`)
      }
    }
  }

  // 内置工具实现只由目录注册；Harness 核心其余包按 api.tool.BuiltinTools 的身份识别，不依赖实现。
  const harnessCore = 'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness'
  for (const { file, imported } of javaImports(path.join(repositoryRoot, harnessCore))) {
    if (
      imported.startsWith('fun.fengwk.kkstudio.harness.contributor.builtin.') &&
      !isWithin(file, `${harnessCore}/contributor/builtin`)
    ) {
      addError(`${file}: Harness core must not import builtin tool implementations (${imported})`)
    }
  }
}

/**
 * web 是唯一应用组合根：生产源码只可接触公开的 Harness 契约包与声明过的组合根类型；Plugin 实现必须保持 runtime 可选，
 * Controller 不得接触 Harness runtime processor。约束在仓库级检查中维护，模块内不再写重复的架构测试。
 */
const webMainJavaRoot = 'server/web/src/main/java'
const webHarnessAllowedPrefixes = [
  'fun.fengwk.kkstudio.harness.runtime.',
  'fun.fengwk.kkstudio.harness.api.',
  'fun.fengwk.kkstudio.harness.spi.',
  'fun.fengwk.kkstudio.harness.codec.',
  'fun.fengwk.kkstudio.harness.contributor.api.',
  'fun.fengwk.kkstudio.harness.environment.',
]
const webHarnessValueImports = new Set([
  'fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec',
  'fun.fengwk.kkstudio.harness.model.ImageInputTier',
])

/** 精确按文件放行真实装配；不为 controller、普通 mapper 或任意 Driver 私有包开通配。 */
const webBuiltinImportAllowlist = new Map([
  [
    'fun/fengwk/kkstudio/web/runtime/HarnessRuntimeConfiguration.java',
    [
      'fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver',
      'fun.fengwk.kkstudio.harness.builtin.port.TurnResolver',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor',
    ],
  ],
  [
    'fun/fengwk/kkstudio/web/runtime/HarnessProcessorConfiguration.java',
    [
      'fun.fengwk.kkstudio.harness.builtin.port.ModelGateway',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig',
      'fun.fengwk.kkstudio.harness.builtin.processor.ModelStreamConfig',
    ],
  ],
  [
    'fun/fengwk/kkstudio/web/runtime/HarnessRealtimeConfiguration.java',
    ['fun.fengwk.kkstudio.harness.builtin.port.ModelCheckpointRequester'],
  ],
])

const webForbiddenImportPrefixes = [
  'fun.fengwk.kkstudio.platform.environment.gateway.EnvironmentDaemonGateway',
  'fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection',
  'fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry',
]

const webPluginImportPrefix = 'fun.fengwk.kkstudio.plugin.'
const webControllerSourcePrefix = 'server/web/src/main/java/fun/fengwk/kkstudio/web/controller/'
const webHarnessProcessorPrefix = 'fun.fengwk.kkstudio.harness.runtime.processor.'
const webForbiddenPomArtifacts = ['kk-studio-common']
const webRequiredPomArtifacts = [
  'kk-studio-platform-plugin-api',
  'kk-studio-platform-runtime',
  'kk-studio-canvas-runtime',
  'kk-studio-harness-environment',
  'kk-studio-harness-runtime',
  'kk-studio-harness-agent-builtin',
  'kk-studio-harness-model',
]
const webRequiredPluginConfigurationLines = [
  'poll-delay: ${KK_STUDIO_PLUGINS_REFRESH_POLL_DELAY:1h}',
  'lease-duration: ${KK_STUDIO_PLUGINS_REFRESH_LEASE_DURATION:2m}',
]
const webBusinessSqlPattern =
  /["'`](?:select\s+.+?\s+from|insert\s+into|update\s+.+?\s+set|delete\s+from)\s+/isu

/** Plugin 只能是构建期依赖：从运行目录或 classpath 之外动态发现插件一律不接受。 */
const dynamicDiscoveryTokens = ['URLClassLoader', 'ServiceLoader']

function checkWebArchitecture() {
  const webMainRoot = path.join(repositoryRoot, webMainJavaRoot)
  if (!existsSync(webMainRoot)) {
    addError(`missing web main sources: ${webMainJavaRoot}`)
    return
  }

  for (const { file, imported } of javaImports(webMainRoot)) {
    const relativeFile = path.relative(webMainRoot, path.join(repositoryRoot, file)).split(path.sep).join('/')
    if (imported.startsWith('fun.fengwk.kkstudio.harness.')) {
      const allowed =
        webHarnessAllowedPrefixes.some((prefix) => imported.startsWith(prefix)) ||
        webHarnessValueImports.has(imported) ||
        (webBuiltinImportAllowlist.get(relativeFile) ?? []).includes(imported)
      if (!allowed) {
        addError(`${file}: web must use only declared Harness boundaries (${imported})`)
      }
    }
    for (const prefix of webForbiddenImportPrefixes) {
      if (
        imported.startsWith(prefix)
      ) {
        addError(`${file}: web must not reference internal implementation (${imported})`)
      }
    }
    if (imported.startsWith(webPluginImportPrefix)) {
      addError(`${file}: web production must not import plugin implementations (${imported})`)
    }
  }

  const pomPath = 'server/web/pom.xml'
  if (!existsSync(path.join(repositoryRoot, pomPath))) {
    addError(`missing web pom: ${pomPath}`)
  } else {
    const artifacts = new Set(pomDependencies(pomPath).map((dependency) => dependency.artifactId))
    for (const artifact of webForbiddenPomArtifacts) {
      if (artifacts.has(artifact)) {
        addError(`${pomPath}: direct dependency ${artifact} is forbidden in any scope`)
      }
    }
    for (const artifact of webRequiredPomArtifacts) {
      if (!artifacts.has(artifact)) {
        addError(`${pomPath}: composition root must declare direct dependency ${artifact}`)
      }
    }
  }

  const applicationYml = 'server/web/src/main/resources/application.yml'
  if (!existsSync(path.join(repositoryRoot, applicationYml))) {
    addError(`missing web configuration: ${applicationYml}`)
  } else {
    const yml = read(applicationYml)
    for (const line of webRequiredPluginConfigurationLines) {
      if (!yml.includes(line)) {
        addError(`${applicationYml}: must declare exactly '${line}'`)
      }
    }
  }

  for (const file of walkFiles(webMainRoot).filter((file) => file.endsWith('.java'))) {
    const relativePath = relativeFromRoot(file)
    const source = read(relativePath)
    for (const token of dynamicDiscoveryTokens) {
      if (source.includes(token)) {
        addError(`${relativePath}: must not discover plugins dynamically (${token})`)
      }
    }
    if (relativePath.startsWith(webControllerSourcePrefix)) {
      for (const [index, line] of source.split('\n').entries()) {
        if (line.includes(webHarnessProcessorPrefix)) {
          addError(
            `${relativePath}:${index + 1}: controllers must not depend on Harness runtime processors`,
          )
        }
      }
    }
    const sql = source.match(webBusinessSqlPattern)
    if (sql) {
      addError(`${relativePath}: contains direct business SQL query: ${sql[0]}`)
    }
  }
}


/**
 * Harness 的内部实现不是上层契约：平台业务包、apps 与 plugins 只可使用 api/spi 与文档声明的公开包；
 * 存储端口只供平台引擎适配包与 web 组合根使用，Builtin 存储端口只供 platform.harness.builtin 使用。
 */
const mainJavaRoots = ['server/apps', 'server/plugins', 'server/platform', 'server/web']
const harnessPublicPrefixes = [
  'fun.fengwk.kkstudio.harness.api.',
  'fun.fengwk.kkstudio.harness.spi.',
  'fun.fengwk.kkstudio.harness.codec.',
  'fun.fengwk.kkstudio.harness.contributor.api.',
  'fun.fengwk.kkstudio.harness.contributor.builtin.',
  'fun.fengwk.kkstudio.harness.tool.',
  'fun.fengwk.kkstudio.harness.prompt.',
  'fun.fengwk.kkstudio.harness.environment.',
  'fun.fengwk.kkstudio.harness.model.',
  'fun.fengwk.kkstudio.harness.runtime.HarnessRuntime',
]
const harnessPublicValueImports = new Set([
  'fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry',
  'fun.fengwk.kkstudio.harness.spi.store.UuidOrder',
])
const harnessBuiltinPublicPrefixes = [
  'fun.fengwk.kkstudio.harness.builtin.driver.',
  'fun.fengwk.kkstudio.harness.builtin.port.',
]
const platformHarnessRoot =
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/'
const platformHarnessBuiltinRoot = `${platformHarnessRoot}builtin/`
const platformTempRoot =
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/temp/'
const harnessStoreRoots = [
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dispatch/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model/',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/',
]
const harnessStoreFiles = new Set([
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/package-info.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/GroupCooldownRepository.java',
])
const webHarnessStoreCompositionFiles = new Set([
  'server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessEnvironmentConfiguration.java',
  'server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessProcessorConfiguration.java',
  'server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimeConfiguration.java',
])

function isWithin(relativePath, root) {
  const normalized = root.endsWith('/') ? root.slice(0, -1) : root
  return relativePath === normalized || relativePath.startsWith(`${normalized}/`)
}

function mainJavaFiles(roots = mainJavaRoots) {
  return roots.flatMap((root) =>
    walkFiles(path.join(repositoryRoot, root))
      .filter((filePath) => filePath.endsWith('.java'))
      .map((filePath) => relativeFromRoot(filePath))
      .filter((relativePath) => relativePath.includes('/src/main/java/')),
  )
}

function harnessStoreAllowed(relativePath) {
  return (
    harnessStoreRoots.some((root) => isWithin(relativePath, root)) ||
    harnessStoreFiles.has(relativePath) ||
    webHarnessStoreCompositionFiles.has(relativePath)
  )
}

function checkHarnessPackageAccess() {
  for (const relativePath of mainJavaFiles()) {
    if (relativePath.startsWith('server/web/')) {
      continue
    }
    const isPlatform = relativePath.startsWith('server/platform/')
    const isPlatformHarness = isWithin(relativePath, platformHarnessRoot)
    const isBuiltinAdapter = isWithin(relativePath, platformHarnessBuiltinRoot)
    const isLocalAdapter = isWithin(relativePath, `${platformHarnessRoot}local/`)
    for (const { imported, line } of javaImportsForFile(relativePath)) {
      if (!imported.startsWith('fun.fengwk.kkstudio.harness.')) {
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.spi.store.')) {
        if (
          imported === 'fun.fengwk.kkstudio.harness.spi.store.UuidOrder' ||
          harnessStoreAllowed(relativePath)
        ) {
          continue
        }
        addError(
          `${relativePath}:${line}: only platform engine adapters may use harness.spi.store (${imported})`,
        )
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.builtin.port.store.')) {
        if (!isPlatformHarness) {
          addError(
            `${relativePath}:${line}: Builtin storage contracts are limited to platform.harness.* (${imported})`,
          )
        }
        if (
          imported === 'fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore' &&
          !isBuiltinAdapter
        ) {
          addError(
            `${relativePath}:${line}: Builtin storage port is limited to platform.harness.builtin (${imported})`,
          )
        }
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.builtin.')) {
        if (
          isBuiltinAdapter ||
          (isPlatform &&
            harnessBuiltinPublicPrefixes.some((prefix) => imported.startsWith(prefix)))
        ) {
          continue
        }
        addError(
          `${relativePath}:${line}: Builtin Driver internals are limited to platform.harness.builtin (${imported})`,
        )
        continue
      }
      if (isLocalAdapter && imported.startsWith('fun.fengwk.kkstudio.harness.local.')) {
        continue
      }
      if (imported.startsWith('fun.fengwk.kkstudio.harness.runtime.')) {
        if (
          harnessPublicValueImports.has(imported) ||
          harnessPublicPrefixes.some((prefix) => imported.startsWith(prefix)) ||
          isPlatformHarness ||
          isWithin(relativePath, platformTempRoot)
        ) {
          continue
        }
        addError(
          `${relativePath}:${line}: runtime internals are limited to HarnessRuntime and platform engine adapters (${imported})`,
        )
        continue
      }
      if (harnessPublicPrefixes.some((prefix) => imported.startsWith(prefix))) {
        continue
      }
      addError(`${relativePath}:${line}: outside the public Harness boundary (${imported})`)
    }
  }
}

/**
 * 表只由归属包的 SQL 访问；跨职责只读例外必须逐条写明文件、表和理由。
 * 前缀映射只有这一份，schema 中的每张表都必须能命中。Driver 私有表无任何跨包例外。
 */
const platformRoot = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
const tableOwners = [
  ['temp_upload', `${platformRoot}/temp`],
  ['studio_user', `${platformRoot}/account`],
  ['login_session', `${platformRoot}/account`],
  ['agent', `${platformRoot}/catalog/definition`],
  ['skill', `${platformRoot}/catalog/skill`],
  ['builtin_model_', `${platformRoot}/harness/builtin/store`],
  ['canvas_', 'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql'],
  ['chat_space', 'server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace'],
  ['cluster_', `${platformRoot}/cluster`],
  ['durable_work', 'server/work/src/main/java/fun/fengwk/kkstudio/work'],
  ['environment', `${platformRoot}/environment`],
  ['harness_', `${platformRoot}/harness/store`],
  ['local_', `${platformRoot}/harness/local`],
  ['model', `${platformRoot}/catalog/model`],
  ['plugin_', `${platformRoot}/pluginhost/persistence`],
  ['provider', `${platformRoot}/catalog/provider`],
  ['realtime_', `${platformRoot}/harness/realtime`],
  ['session_', `${platformRoot}/storage/persistence`],
  ['storage_', `${platformRoot}/storage/persistence`],
  ['system_setting', `${platformRoot}/settings`],
]
const driverPrivateTablePrefixes = ['builtin_model_', 'local_']
const harnessTableWriteOwner = `${platformRoot}/harness/store`
/** 每条跨包只读例外必须同时写明文件、表与理由。 */
const readOnlyTableAccess = [
  {
    file: 'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasPluginPromptTaskOriginAccess.java',
    table: 'canvas_document',
    reason: '插件提示任务来源校验只读画布文档归属',
  },
  {
    file: 'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasPluginPromptTaskOriginAccess.java',
    table: 'canvas_node',
    reason: '插件提示任务来源校验只读画布节点归属',
  },
  {
    file: 'server/apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasPluginPromptTaskOriginAccess.java',
    table: 'canvas_function_run',
    reason: '插件提示任务来源校验只读函数运行归属',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentAccessQuery.java`,
    table: 'studio_user',
    reason: 'Agent 技能与资产可用性只读账号启用状态',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentAccessQuery.java`,
    table: 'skill',
    reason: 'Agent 技能选择只读技能元数据',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentAccessQuery.java`,
    table: 'provider',
    reason: 'Agent 模型组读取 Provider 类型',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentAccessQuery.java`,
    table: 'model',
    reason: 'Agent 模型组读取模型成员引用',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentAccessQuery.java`,
    table: 'model_group_member',
    reason: 'Agent 模型组按顺序读取成员',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentRepository.java`,
    table: 'environment',
    reason: 'Agent 按环境名称查找与投影',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentRepository.java`,
    table: 'model',
    reason: 'Agent 锁定默认模型引用',
  },
  {
    file: `${platformRoot}/catalog/definition/AgentRepository.java`,
    table: 'skill',
    reason: 'Agent 锁定并读取绑定技能',
  },
  {
    file: `${platformRoot}/catalog/model/BuiltinModelReferences.java`,
    table: 'agent',
    reason: '模型删除前检查 Agent 默认模型与变体引用',
  },
  {
    file: `${platformRoot}/catalog/model/ModelRepository.java`,
    table: 'provider',
    reason: '模型列表只读 Provider 名称',
  },
  {
    file: `${platformRoot}/cluster/JdbcClusterNodeRegistry.java`,
    table: 'environment',
    reason: '节点路由只读环境存在性',
  },
  {
    file: `${platformRoot}/cluster/JdbcClusterNodeRegistry.java`,
    table: 'environment_connection',
    reason: '节点路由只读环境连接归属',
  },
  {
    file: `${platformRoot}/cluster/JdbcClusterNodeRegistry.java`,
    table: 'studio_user',
    reason: '节点路由只读账号启用状态与授权代次',
  },
  {
    file: `${platformRoot}/environment/EnvironmentAccessQuery.java`,
    table: 'studio_user',
    reason: '环境资产可用性只读账号启用状态',
  },
  {
    file: `${platformRoot}/environment/EnvironmentRepository.java`,
    table: 'studio_user',
    reason: '环境凭据准入只读账号启用状态',
  },
  {
    file: `${platformRoot}/environment/registry/EnvironmentRouteOwnerSql.java`,
    table: 'studio_user',
    reason: '路由查询只读归属账号启用状态与授权代次',
  },
  {
    file: `${platformRoot}/harness/access/HarnessPlacementQuery.java`,
    table: 'harness_entry',
    reason: '访问规则批量查询最近活动与头部条目',
  },
  {
    file: `${platformRoot}/harness/access/HarnessPlacementQuery.java`,
    table: 'harness_session',
    reason: '访问规则查询会话标题',
  },
  {
    file: `${platformRoot}/harness/access/HarnessPlacementQuery.java`,
    table: 'harness_thread',
    reason: '访问规则查询执行根、分支标题与线程归属',
  },
  {
    file: `${platformRoot}/harness/access/HarnessPlacementQuery.java`,
    table: 'harness_thread_command',
    reason: '访问规则查询未应用的用户消息命令',
  },
  {
    file: `${platformRoot}/harness/access/HarnessPlacementQuery.java`,
    table: 'harness_tool_invocation',
    reason: '访问规则查询环境工具等待状态',
  },
  {
    file: `${platformRoot}/harness/access/SpaceAccess.java`,
    table: 'studio_user',
    reason: '空间资产准入只读账号启用状态',
  },
  {
    file: `${platformRoot}/harness/builtin/store/BuiltinActiveRoots.java`,
    table: 'harness_thread',
    reason: 'Builtin Driver 活动根映射到执行根',
  },
  {
    file: `${platformRoot}/harness/builtin/store/PostgresqlModelTransaction.java`,
    table: 'harness_tool_invocation',
    reason: 'Builtin 模型事务读取工具调用归属',
  },
  {
    file: `${platformRoot}/harness/http/TurnStartProbe.java`,
    table: 'harness_thread',
    reason: '回合入口探测读取分支头',
  },
  {
    file: `${platformRoot}/harness/http/TurnStartProbe.java`,
    table: 'harness_thread_command',
    reason: '回合入口探测读取重试命令',
  },
  {
    file: `${platformRoot}/harness/local/LocalActiveRoots.java`,
    table: 'harness_thread',
    reason: 'Local Driver 活动根映射到执行根',
  },
  {
    file: `${platformRoot}/harness/local/LocalPendingQuestionQuery.java`,
    table: 'harness_entry',
    reason: 'Local 待处理问卷定位来源条目',
  },
  {
    file: `${platformRoot}/harness/local/LocalPendingQuestionQuery.java`,
    table: 'harness_thread',
    reason: 'Local 待处理问卷定位执行分支',
  },
  {
    file: `${platformRoot}/harness/local/PostgresqlLocalTurnStorage.java`,
    table: 'environment_connection',
    reason: 'Local 回合存储读取环境路由归属',
  },
  {
    file: `${platformRoot}/harness/prompt/PluginPromptTaskOriginResolver.java`,
    table: 'harness_thread',
    reason: '插件提示任务解析来源分支',
  },
  {
    file: `${platformRoot}/harness/realtime/RealtimeSubscriptionService.java`,
    table: 'cluster_node',
    reason: '远端订阅仅在所属节点租约有效时参与投递',
  },
  {
    file: `${platformRoot}/harness/store/HarnessAccountEligibility.java`,
    table: 'environment',
    reason: '账号资格复核读取环境所有者',
  },
  {
    file: `${platformRoot}/harness/store/HarnessRevocationQuery.java`,
    table: 'environment',
    reason: '停用账号撤权查询其环境依赖',
  },
  {
    file: `${platformRoot}/harness/store/HarnessThreadTreeActorQuery.java`,
    table: 'environment',
    reason: '线程树 Actor 投影读取环境归属',
  },
  {
    file: `${platformRoot}/harness/store/PostgresqlEnvOperationLedger.java`,
    table: 'environment_connection',
    reason: '环境操作台账校验当前连接路由',
  },
  {
    file: `${platformRoot}/harness/task/SubagentTurnAdmission.java`,
    table: 'harness_thread',
    reason: '子任务准入读取父分支头',
  },
  {
    file: `${platformRoot}/orchestration/RelayGrants.java`,
    table: 'environment_connection',
    reason: '中继授权核验当前 READY 环境连接',
  },
  {
    file: `${platformRoot}/orchestration/SpaceDirectoryInputs.java`,
    table: 'studio_user',
    reason: '空间目录只读账号名称与启用状态',
  },
  {
    file: `${platformRoot}/orchestration/SpaceDirectoryInputs.java`,
    table: 'agent',
    reason: '空间目录只读 Agent 归属与名称',
  },
  {
    file: `${platformRoot}/orchestration/SpaceDirectoryInputs.java`,
    table: 'environment',
    reason: '空间目录只读环境归属与名称',
  },
  {
    file: `${platformRoot}/pluginhost/persistence/PluginCredentialRepository.java`,
    table: 'studio_user',
    reason: '插件凭据刷新只读账号启用状态',
  },
]
const readOnlyTableAccessIndex = new Set(
  readOnlyTableAccess.map((entry) => `${entry.file}\0${entry.table}`),
)
const sqlTableReference =
  /\b(from|join|update|insert\s+into|delete\s+from)\s+([a-z_][a-z0-9_]*)\b/gi

function tableOwner(table) {
  return tableOwners.find(([rule]) =>
    typeof rule === 'string' ? table.startsWith(rule) : rule.test(table),
  )?.[1]
}

function javaStringLiterals(source) {
  const literals = []
  let index = 0
  while (index < source.length) {
    if (source.startsWith('"""', index)) {
      const end = source.indexOf('"""', index + 3)
      if (end < 0) {
        break
      }
      let contentStart = index + 3
      if (source[contentStart] === '\r') {
        contentStart++
      }
      if (source[contentStart] === '\n') {
        contentStart++
      }
      literals.push({
        text: source.slice(contentStart, end),
        line: lineNumberAt(source, contentStart),
        start: index,
        end: end + 3,
      })
      index = end + 3
    } else if (source[index] === '"') {
      let cursor = index + 1
      while (cursor < source.length && source[cursor] !== '"') {
        if (source[cursor] === '\\') {
          cursor++
        }
        cursor++
      }
      literals.push({
        text: source.slice(index + 1, cursor),
        line: lineNumberAt(source, index),
        start: index,
        end: cursor + 1,
      })
      index = cursor + 1
    } else {
      index++
    }
  }
  return literals
}

function modulePathFor(relativePath) {
  let match = null
  for (const modulePath of Object.keys(moduleDependencies)) {
    if (isWithin(relativePath, modulePath) && (!match || modulePath.length > match.length)) {
      match = modulePath
    }
  }
  return match
}

function checkHarnessPlatformLayering() {
  const httpRoot = `${platformHarnessRoot}http/`
  const accessRoot = `${platformHarnessRoot}access/`
  const storePrefix = 'fun.fengwk.kkstudio.platform.harness.store.'
  const restrictedPrefixes = [
    'fun.fengwk.kkstudio.platform.orchestration.',
    'fun.fengwk.kkstudio.platform.interaction.',
  ]
  for (const relativePath of mainJavaFiles()) {
    if (!isWithin(relativePath, platformHarnessRoot)) {
      continue
    }
    const isHttp = isWithin(relativePath, httpRoot)
    const isAccess = isWithin(relativePath, accessRoot)
    for (const { imported, line } of javaImportsForFile(relativePath)) {
      if (!isHttp && restrictedPrefixes.some((prefix) => imported.startsWith(prefix))) {
        addError(
          `${relativePath}:${line}: platform.harness.* except platform.harness.http must not import ${imported}`,
        )
      }
      if (isAccess && imported.startsWith(storePrefix)) {
        addError(`${relativePath}:${line}: platform.harness.access must not import ${imported}`)
      }
    }
  }
}

function checkTableOwnership() {
  const schemaPath = 'server/schema/src/main/resources/db/migration/V1__schema.sql'
  const schema = read(schemaPath)
  if (!schema) {
    addError(`missing schema: ${schemaPath}`)
  }
  for (const match of schema.matchAll(
    /create\s+table\s+(?:if\s+not\s+exists\s+)?([a-z_][a-z0-9_]*)/giu,
  )) {
    const table = match[1].toLowerCase()
    if (!tableOwner(table)) {
      addError(`schema table has no owner in tableOwners: ${table}`)
    }
  }

  for (const relativePath of mainJavaFiles([...mainJavaRoots, 'server/work'])) {
    const source = read(relativePath)
    const modulePath = modulePathFor(relativePath)
    const dependsOnWork =
      Array.isArray(moduleDependencies[modulePath]) && moduleDependencies[modulePath].includes('work')
    for (const literal of javaStringLiterals(source)) {
      for (const match of literal.text.matchAll(sqlTableReference)) {
        const operation = match[1].toLowerCase().replace(/\s+/gu, ' ')
        const table = match[2].toLowerCase()
        const owner = tableOwner(table)
        if (!owner || isWithin(relativePath, owner)) {
          continue
        }
        const line = literal.line + literal.text.slice(0, match.index).split('\n').length - 1
        const readOnly = operation === 'from' || operation === 'join'
        if (driverPrivateTablePrefixes.some((prefix) => table.startsWith(prefix))) {
          addError(
            `${relativePath}:${line}: Driver private table ${table} is only accessible from ${owner} (${operation})`,
          )
          continue
        }
        if (table.startsWith('harness_') && !readOnly) {
          addError(
            `${relativePath}:${line}: ${table} may only be written by ${harnessTableWriteOwner} (${operation})`,
          )
          continue
        }
        // Work-dependent modules may only read durable_work for environment affinity filtering.
        if (table === 'durable_work' && readOnly && dependsOnWork) {
          continue
        }
        if (readOnly && readOnlyTableAccessIndex.has(`${relativePath}\0${table}`)) {
          continue
        }
        addError(
          `${relativePath}:${line}: ${table} is owned by ${owner} and cannot be used here (${operation})`,
        )
      }
    }
  }
}


/** 手动压缩控制不穿透到 processor 实现。 */
function checkManualCompactionBoundary() {
  const manualCompaction =
    'server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/ManualCompactionControl.java'
  if (!existsSync(path.join(repositoryRoot, manualCompaction))) {
    addError(`missing manual compaction control: ${manualCompaction}`)
  }
  for (const { line, text } of fileLines(manualCompaction)) {
    if (text.includes('fun.fengwk.kkstudio.harness.runtime.processor.')) {
      addError(
        `${manualCompaction}:${line}: ManualCompactionControl must not depend on processor internals`,
      )
    }
  }
}

const platformDomainRoots = [
  'account',
  'agenttask',
  'catalog',
  'cluster',
  'configsync',
  'environment',
  'events',
  'harness',
  'i18n',
  'interaction',
  'notification',
  'orchestration',
  'persistence',
  'pluginhost',
  'secret',
  'settings',
  'storage',
  'temp',
]
/** 平台契约的子域根保持精确，新增子域必须显式更新这里。 */
function checkPackageRoots() {
  for (const [relativePath, expected] of [
    ['server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform', platformDomainRoots],
  ]) {
    const absolutePath = path.join(repositoryRoot, relativePath)
    if (!existsSync(absolutePath)) {
      addError(`missing package root: ${relativePath}`)
      continue
    }
    const actual = readdirSync(absolutePath, { withFileTypes: true })
      .filter((entry) => entry.isDirectory())
      .map((entry) => entry.name)
      .sort()
    if (JSON.stringify(actual) !== JSON.stringify([...expected].sort())) {
      addError(
        `${relativePath}: unexpected domain roots; expected [${[...expected].sort().join(', ')}], found [${actual.join(', ')}]`,
      )
    }
  }
}

const platformLayerByRoot = {
  cluster: 1,
  events: 1,
  i18n: 1,
  notification: 1,
  persistence: 1,
  secret: 1,
  account: 2,
  catalog: 2,
  configsync: 2,
  environment: 2,
  pluginhost: 2,
  settings: 2,
  storage: 2,
  temp: 2,
  agenttask: 3,
  harness: 3,
  interaction: 3,
  orchestration: 3,
}

/** Platform 内部三层单向依赖：L3 (Harness 适配/编排) → L2 (核心业务域) → L1 (基础设施)，禁止向上倒挂；同层无环由生产代码包循环检查覆盖。 */
function checkPlatformLayering() {
  const platformRoot = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
  for (const root of platformDomainRoots) {
    if (!(root in platformLayerByRoot)) {
      addError(`platformDomainRoots entry missing layer classification: ${root}`)
    }
  }
  const importPrefix = 'fun.fengwk.kkstudio.platform.'
  for (const { file, imported, line } of javaImports(path.join(repositoryRoot, platformRoot))) {
    if (!imported.startsWith(importPrefix)) {
      continue
    }
    const relative = path.posix.relative(platformRoot, file)
    if (!relative.includes('/')) {
      continue
    }
    const sourceRoot = relative.split('/', 1)[0]
    const targetRoot = imported.slice(importPrefix.length).split('.', 1)[0]
    const sourceLayer = platformLayerByRoot[sourceRoot]
    const targetLayer = platformLayerByRoot[targetRoot]
    if (sourceLayer && targetLayer && targetLayer > sourceLayer) {
      addError(
        `${file}:${line}: platform layer violation L${sourceLayer} (${sourceRoot}) must not import L${targetLayer} (${targetRoot}): ${imported}`,
      )
    }
  }
}

const kkStudioPackagePrefix = 'fun.fengwk.kkstudio.'

/** 从 import 中取出包名与类引用：内部类、静态成员与通配导入都归入定义该名称的包。 */
function importedPackageAndClass(imported) {
  const segments = imported.split('.')
  const packageSegments = []
  let index = 0
  while (index < segments.length && !/^[A-Z]/.test(segments[index]) && segments[index] !== '*') {
    packageSegments.push(segments[index])
    index++
  }
  return {
    packageName: packageSegments.join('.'),
    className: index < segments.length ? segments.slice(index).join('.') : '',
  }
}

/** 生产代码包循环：覆盖 server 下所有模块的 src/main/java，按 import 建包图并用强连通分量判断。 */
function checkProductionPackageCycles() {
  const edges = new Map()
  const addEdge = (from, to, reference) => {
    if (!edges.has(from)) {
      edges.set(from, new Map())
    }
    const targets = edges.get(from)
    if (!targets.has(to)) {
      targets.set(to, new Set())
    }
    targets.get(to).add(reference)
  }
  const javaFiles = walkFiles(path.join(repositoryRoot, 'server'))
    .filter((filePath) => filePath.endsWith('.java'))
    .map((filePath) => relativeFromRoot(filePath))
    .filter((relativePath) => relativePath.includes('/src/main/java/'))
    .filter((relativePath) => path.posix.basename(relativePath) !== 'package-info.java')
  for (const relativePath of javaFiles) {
    const source = read(relativePath)
    const packageMatch = source.match(/^\s*package\s+([\w.]+)\s*;/mu)
    if (!packageMatch) {
      continue
    }
    const sourcePackage = packageMatch[1]
    const sourceClass = path.posix.basename(relativePath, '.java')
    for (const match of source.matchAll(/^\s*import\s+(?:static\s+)?([\w.*]+)\s*;/gmu)) {
      const imported = match[1]
      if (!imported.startsWith(kkStudioPackagePrefix)) {
        continue
      }
      const { packageName, className } = importedPackageAndClass(imported)
      if (!packageName || packageName === sourcePackage) {
        continue
      }
      addEdge(sourcePackage, packageName, `${sourceClass} -> ${className || '*'}`)
    }
  }

  const nodes = new Set(edges.keys())
  for (const targets of edges.values()) {
    for (const target of targets.keys()) {
      nodes.add(target)
    }
  }
  const indexByNode = new Map()
  const lowLink = new Map()
  const onStack = new Set()
  const stack = []
  const components = []
  let counter = 0
  const strongConnect = (node) => {
    indexByNode.set(node, counter)
    lowLink.set(node, counter)
    counter++
    stack.push(node)
    onStack.add(node)
    for (const next of [...(edges.get(node)?.keys() ?? [])].sort()) {
      if (!indexByNode.has(next)) {
        strongConnect(next)
        lowLink.set(node, Math.min(lowLink.get(node), lowLink.get(next)))
      } else if (onStack.has(next)) {
        lowLink.set(node, Math.min(lowLink.get(node), indexByNode.get(next)))
      }
    }
    if (lowLink.get(node) === indexByNode.get(node)) {
      const component = []
      while (true) {
        const member = stack.pop()
        onStack.delete(member)
        component.push(member)
        if (member === node) {
          break
        }
      }
      if (component.length > 1) {
        components.push(component)
      }
    }
  }
  for (const node of [...nodes].sort()) {
    if (!indexByNode.has(node)) {
      strongConnect(node)
    }
  }
  for (const component of components.sort((left, right) => right.length - left.length)) {
    const members = new Set(component)
    const sorted = [...component].sort()
    const references = []
    for (const from of sorted) {
      for (const [to, targets] of [...edges.get(from).entries()].sort()) {
        if (!members.has(to)) {
          continue
        }
        for (const reference of [...targets].sort()) {
          references.push(`${from}: ${reference} (-> ${to})`)
        }
      }
    }
    addError(
      `production package cycle detected (${sorted.length} packages): ${sorted.join(' <-> ')}; references: ${references.join('; ')}`,
    )
  }
}

function* goImports(source) {
  // Blank comments to keep import offsets aligned with the original file.
  const uncommented = source.replace(/\/\/[^\r\n]*|\/\*[\s\S]*?\*\//g, (comment) => comment.replace(/[^\r\n]/g, ' '))
  const declaration = uncommented.search(/(?:^|;)[ \t]*(?:func|type|var|const)\b/m)
  const preamble = declaration < 0 ? uncommented : uncommented.slice(0, declaration)
  const imports = /(?:^|;)[ \t]*import\b[ \t]*(?:\([^)]*\)|(?:(?:[\p{L}_][\p{L}\p{Nd}_]*|\.)[ \t]*)?"[^"\r\n]+")/gmu
  for (const statement of preamble.matchAll(imports)) {
    for (const literal of statement[0].matchAll(/"([^"\r\n]+)"/g)) {
      yield { imported: literal[1], line: lineNumberAt(source, statement.index + literal.index) }
    }
  }
}

function checkEnvironmentLayering() {
  const layerByPackage = new Map([
    [1, ['mux', 'native', 'executionipc', 'toolcli', 'textcodec', 'uuid', 'skillset']],
    [2, ['capability', 'runtime', 'localagent', 'temp', 'update', 'card', 'config', 'protocol', 'skillstore']],
    [3, ['transport', 'ide', 'coding', 'lsp', 'hostmcp']],
  ].flatMap(([layer, packages]) => packages.map((name) => [name, layer])))
  const files = walkRepositoryFiles(path.join(repositoryRoot, 'environment'))
    .filter((file) => file.endsWith('.go') && !file.endsWith('_test.go'))
  if (files.length === 0) {
    return
  }
  const modulePath = read('environment/go.mod').match(/^\s*module[ \t]+(?:"([^"\n]+)"|([^\s"]+))/m)
  if (!modulePath) {
    addError('environment/go.mod: Environment Go layering requires a module path')
    return
  }
  const importPrefix = `${modulePath[1] ?? modulePath[2]}/internal/`
  for (const absolutePath of files) {
    const file = relativeFromRoot(absolutePath)
    const sourcePackage = file.match(/^environment\/internal\/([^/]+)\//)?.[1]
    const sourceLayer = file.startsWith('environment/cmd/kk-cli/') ? 4 : layerByPackage.get(sourcePackage)
    if (sourcePackage && !sourceLayer) {
      addError(`${file}: Environment Go layering: unregistered internal package ${sourcePackage}; update the layer map and docs/environment/README.md`)
    }
    for (const { imported, line } of goImports(read(file))) {
      if (!imported.startsWith(importPrefix)) {
        continue
      }
      const targetPackage = imported.slice(importPrefix.length).split('/', 1)[0]
      const targetLayer = layerByPackage.get(targetPackage)
      const location = `${file}:${line}: Environment Go layering`
      if (!targetLayer) {
        addError(`${location}: unregistered internal import ${imported}; update the layer map and docs/environment/README.md`)
      } else if (!sourceLayer && !sourcePackage) {
        addError(`${location}: unregistered source package must not import ${imported}`)
      } else if (sourceLayer === 1) {
        // The standalone interoperability test peer is not part of the Mux library.
        if (path.posix.dirname(file) !== 'environment/internal/mux/cmd/mux-interop' || imported !== `${importPrefix}mux`) {
          addError(`${location}: L1 (${sourcePackage}) must not import internal package ${imported}`)
        }
      } else if (targetLayer > sourceLayer) {
        addError(`${location}: L${sourceLayer} (${sourcePackage}) must not import L${targetLayer} (${targetPackage}): ${imported}`)
      }
    }
  }
}

const harnessCatalogImport = 'fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog'
const harnessCatalogImporters = new Set([
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/FrozenRuntimeToolCatalog.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/RuntimeToolCatalogSource.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/GatewayRun.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginCatalogSnapshot.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginRuntimeToolCatalogSource.java',
])
const harnessCatalogConsumers = [
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/thread/command/DatabaseAgentTurnContextResolver.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/ToolExecutionGateway.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentConfigValidator.java',
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/ToolCatalogQueryService.java',
]
const harnessCatalogGatewayRun =
  'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/GatewayRun.java'

/** HarnessCatalog 只用于目录构建、装配与元数据校验，工具查找统一走 RuntimeToolCatalog。 */
function checkHarnessCatalogBoundary() {
  const platformMain = 'server/platform/runtime/src/main/java'
  for (const { file, imported, line } of javaImports(path.join(repositoryRoot, platformMain))) {
    if (imported === harnessCatalogImport && !harnessCatalogImporters.has(file)) {
      addError(`${file}:${line}: HarnessCatalog imports are limited to catalog builders and wiring`)
    }
  }
  for (const relativePath of harnessCatalogConsumers) {
    if (!existsSync(path.join(repositoryRoot, relativePath))) {
      addError(`missing HarnessCatalog consumer: ${relativePath}`)
      continue
    }
    const source = read(relativePath)
    if (!source.includes('RuntimeToolCatalog')) {
      addError(`${relativePath}: HarnessCatalog consumer must use RuntimeToolCatalog`)
    }
    if (
      relativePath.endsWith('DatabaseAgentTurnContextResolver.java') ||
      relativePath.endsWith('ToolExecutionGateway.java') ||
      relativePath.endsWith('AgentConfigValidator.java')
    ) {
      if (!source.includes('import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;')) {
        addError(`${relativePath}: must import RuntimeToolCatalogSource`)
      }
    }
    if (
      !relativePath.endsWith('ToolExecutionGateway.java') &&
      source.includes('HarnessCatalog')
    ) {
      addError(`${relativePath}: must not reference HarnessCatalog`)
    }
  }
  const gatewayRun = read(harnessCatalogGatewayRun)
  if (!gatewayRun.includes(`import ${harnessCatalogImport};`)) {
    addError(`${harnessCatalogGatewayRun}: must import HarnessCatalog for metadata`)
  }
  for (const token of [
    'harnessCatalog.findTool',
    'harnessCatalog.selectableTools',
    'harnessCatalog.tools()',
  ]) {
    if (gatewayRun.includes(token)) {
      addError(`${harnessCatalogGatewayRun}: must not look up tools via ${token}`)
    }
  }
  const gateway = read(harnessCatalogConsumers[1])
  if (!gateway.includes('toolCatalogSource.acquire')) {
    addError(`${harnessCatalogConsumers[1]}: must acquire the catalog epoch before tool access`)
  }
}

/** 用等长空白替换 Java 注释与字面量，保留换行以维持行号。 */
function stripJavaCommentsAndLiterals(source) {
  return source.replace(
    /"""(?:\\.|[^\\])*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\/\/[^\n]*|\/\*[\s\S]*?\*\//gsu,
    (token) => token.replace(/[^\n]/gu, ' '),
  )
}

/** 服务端生产代码禁止 Object.wait/notify/notifyAll；虚拟线程等待统一使用 Condition。 */
function checkVirtualThreadWaitNotifyBoundary() {
  const forbidden = /\b(wait|notifyAll|notify)\s*\(/gu
  const productionJava = walkFiles(path.join(repositoryRoot, 'server'))
    .filter((filePath) => filePath.endsWith('.java'))
    .map((filePath) => relativeFromRoot(filePath))
    .filter((relativePath) => relativePath.includes('/src/main/java/') && !relativePath.includes('/target/'))
  for (const relativePath of productionJava) {
    const lines = stripJavaCommentsAndLiterals(read(relativePath)).split(/\r?\n/u)
    for (let index = 0; index < lines.length; index++) {
      for (const match of lines[index].matchAll(forbidden)) {
        addError(
          `${relativePath}:${index + 1}: Object.${match[1]} is forbidden in server production code; use ReentrantLock/Condition`,
        )
      }
    }
  }
}

/** 阻塞执行必须经过显式准入；无界 per-task executor 只属于 Model 网关。 */
function checkExecutionAdmissionBoundary() {
  const platformMain = path.join(repositoryRoot, 'server/platform/runtime/src/main/java')
  for (const filePath of walkFiles(platformMain).filter((file) => file.endsWith('.java'))) {
    const relativePath = relativeFromRoot(filePath)
    for (const { line, text } of fileLines(relativePath)) {
      if (
        (text.includes('newVirtualThreadPerTaskExecutor') ||
          text.includes('newThreadPerTaskExecutor')) &&
        path.basename(relativePath) !== 'ModelExecutionConfiguration.java'
      ) {
        addError(`${relativePath}:${line}: unbounded per-task executor bypasses admission`)
      }
    }
  }
  for (const [relativePath, tokens] of [
    [
      'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model/ModelExecutionConfiguration.java',
      ['ConcurrencyAdmission', 'modelExecutionAdmission'],
    ],
    [
      'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/HarnessToolGatewayConfiguration.java',
      ['ConcurrencyAdmission', 'toolExecutionAdmission'],
    ],
  ]) {
    const source = read(relativePath)
    for (const token of tokens) {
      if (!source.includes(token)) {
        addError(`${relativePath}: missing explicit admission token '${token}'`)
      }
    }
  }
}

/** platform 不是组合根，且全仓不接受 LangChain4j；环境网关只实现能力传输。 */
function checkPlatformCompositionBoundary() {
  const platformMain = path.join(repositoryRoot, 'server/platform/runtime/src/main/java')
  for (const filePath of walkFiles(platformMain).filter((file) => file.endsWith('.java'))) {
    const relativePath = relativeFromRoot(filePath)
    for (const { line, text } of fileLines(relativePath)) {
      const trimmed = text.trim()
      if (trimmed.startsWith('@SpringBootApplication') || trimmed.startsWith('SpringApplication.run(')) {
        addError(`${relativePath}:${line}: platform must not be the Spring Boot entry point`)
      }
      for (const token of dynamicDiscoveryTokens) {
        if (text.includes(token)) {
          addError(`${relativePath}:${line}: platform must not discover plugins dynamically (${token})`)
        }
      }
    }
  }

  const environmentGateway =
    'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/gateway/EnvironmentDaemonGateway.java'
  if (!existsSync(path.join(repositoryRoot, environmentGateway))) {
    addError(`missing environment gateway: ${environmentGateway}`)
  } else {
    const source = read(environmentGateway)
    for (const token of ['fun.fengwk.kkstudio.harness.tool.', 'RemoteTool']) {
      if (source.includes(token)) {
        addError(`${environmentGateway}: environment gateway must use capability terminology, found ${token}`)
      }
    }
  }

  for (const filePath of walkRepositoryFiles(repositoryRoot)) {
    const relativePath = relativeFromRoot(filePath)
    if (path.basename(relativePath) === 'pom.xml') {
      for (const { line, text } of fileLines(relativePath)) {
        if (text.toLowerCase().includes('langchain4j')) {
          addError(`${relativePath}:${line}: LangChain4j dependency must be absent`)
        }
      }
    }
  }
  for (const relativePath of mainJavaFiles()) {
    for (const { line, text } of fileLines(relativePath)) {
      if (
        text.trim().startsWith('import dev.langchain4j.') ||
        text.trim().startsWith('import io.github.langchain4j.')
      ) {
        addError(`${relativePath}:${line}: production sources must not import LangChain4j`)
      }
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

function productionPackages(modulePath) {
  const srcMainJava = path.join(repositoryRoot, modulePath, 'src/main/java')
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
function packageOwners() {
  const owners = new Map()
  function visitModule(modulePath) {
    const pomPath = path.join(modulePath, 'pom.xml')
    if (!existsSync(path.join(repositoryRoot, pomPath))) {
      return
    }
    for (const sourceSet of ['main', 'test']) {
      const sourceRoot = path.join(repositoryRoot, modulePath, 'src', sourceSet, 'java')
      for (const file of walkFiles(sourceRoot).filter((file) => file.endsWith('.java'))) {
        const match = readFileSync(file, 'utf8').match(/^\s*package\s+([\w.]+)\s*;/mu)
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
    for (const match of read(pomPath).matchAll(/<module>\s*([^<]+?)\s*<\/module>/gu)) {
      visitModule(path.posix.join(modulePath, match[1]))
    }
  }
  visitModule(mavenRoot)
  return owners
}

function checkUniquePackages() {
  for (const [name, modules] of packageOwners()) {
    if (modules.size < 2) {
      continue
    }
    addError(
      `Java package shared across Maven modules: ${name} (${[...modules].sort().join(', ')})`,
    )
  }
}

function checkPackageInfo() {
  for (const modulePath of packageDocumentedModules) {
    for (const { dir, name: expectedPackageName } of productionPackages(modulePath)) {
      const packageInfoPath = path.join(dir, 'package-info.java')
      const relativePackageInfoPath = relativeFromRoot(packageInfoPath)

      if (!existsSync(packageInfoPath)) {
        addError(`missing package-info.java: ${relativePackageInfoPath}`)
        continue
      }

      const content = read(relativePackageInfoPath)
      const packageMatch = content.match(/\bpackage\s+([a-zA-Z0-9_.]+)\s*;/u)
      if (!packageMatch) {
        addError(`missing package declaration in ${relativePackageInfoPath}`)
        continue
      }
      const declaredPackage = packageMatch[1]
      if (declaredPackage !== expectedPackageName) {
        addError(
          `package declaration mismatch in ${relativePackageInfoPath}: expected '${expectedPackageName}', found '${declaredPackage}'`,
        )
        continue
      }

      const beforePackage = content.slice(0, packageMatch.index)
      const javadocMatch = beforePackage.match(/\/\*\*([\s\S]*?)\*\//u)
      if (!javadocMatch) {
        addError(`missing package Javadoc in ${relativePackageInfoPath}`)
        continue
      }
      const javadocText = javadocMatch[1].replace(/^\s*\* ?/gm, '').trim()
      if (javadocText.length === 0) {
        addError(`empty package Javadoc in ${relativePackageInfoPath}`)
      }
    }
  }
}

/** 源码、配置与文档中不得出现会话过程用语；AGENTS.md 是 Agent 工作规则，不在此列。 */
const sessionArtifactTerms = ['本切片', '独立切片', 'this slice', 'Branch B', '/.workspace/']
const sessionArtifactExcludedPaths = new Set(['scripts/dev/verify/repository/check.mjs'])
const sessionArtifactExcludedPrefixes = ['scripts/dev/verify/repository/tests/']
const sessionArtifactExtensions = new Set([
  '.java', '.ts', '.tsx', '.js', '.mjs', '.cjs', '.yml', '.yaml', '.properties', '.sql', '.sh', '.ps1', '.txt',
])
const generatedDirectories = new Set(['.git', '.workspace', 'node_modules', 'target', 'dist', 'coverage', 'reports'])

function sourceFiles(directory) {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    if (generatedDirectories.has(entry.name)) {
      return []
    }
    const absolutePath = path.join(directory, entry.name)
    if (entry.isDirectory()) {
      return sourceFiles(absolutePath)
    }
    return sessionArtifactExtensions.has(path.extname(entry.name)) ? [absolutePath] : []
  })
}

function checkNoSessionArtifacts() {
  for (const relativePath of markdownSurfaces) {
    const source = outsideFencedCode(read(relativePath))
    for (const term of sessionArtifactTerms) {
      if (source.includes(term)) {
        addError(`${relativePath}: contains prohibited session artifact '${term}'`)
      }
    }
    if (/workspace\s+notes/iu.test(source)) {
      addError(`${relativePath}: contains prohibited session artifact 'Workspace NOTES'`)
    }
  }
  for (const file of sourceFiles(repositoryRoot)) {
    const relativePath = relativeFromRoot(file)
    if (
      sessionArtifactExcludedPaths.has(relativePath) ||
      sessionArtifactExcludedPrefixes.some((prefix) => relativePath.startsWith(prefix))
    ) {
      continue
    }
    read(relativePath)
      .split('\n')
      .forEach((line, index) => {
        for (const term of sessionArtifactTerms) {
          if (line.includes(term)) {
            addError(`${relativePath}:${index + 1}: contains prohibited session artifact '${term}'`)
          }
        }
      })
  }
}

function checkDocsDag() {
  const dagNodes = documentPaths.filter((relativePath) => relativePath !== 'docs/README.md')
  const dagSet = new Set(dagNodes)
  const adjacency = new Map(dagNodes.map((node) => [node, new Set()]))

  const validRoles = new Set(['arch', 'design', 'spec'])
  const rootArchNodes = []
  for (const node of dagNodes) {
    const meta = documentNodes[node]
    if (!meta || !validRoles.has(meta.role)) {
      addError(`${node}: missing valid role declaration in documentNodes`)
      continue
    }
    if (meta.parent === null) {
      if (meta.role !== 'arch') {
        addError(`${node}: root document must have role 'arch'`)
      } else {
        rootArchNodes.push(node)
      }
      continue
    }
    const parentMeta = documentNodes[meta.parent]
    if (!parentMeta) {
      addError(`${node}: parent '${meta.parent}' is missing from documentNodes`)
    } else if (parentMeta.role !== 'arch') {
      addError(`${node}: parent '${meta.parent}' must have role 'arch', found '${parentMeta.role}'`)
    }
  }
  if (rootArchNodes.length !== 1 || rootArchNodes[0] !== 'docs/system-design.md') {
    addError(`docs ownership tree must have docs/system-design.md as sole root arch`)
  }
  for (const node of dagNodes) {
    const seen = new Set()
    let cursor = node
    while (cursor && documentNodes[cursor]?.parent) {
      if (seen.has(cursor)) {
        addError(`${node}: ownership parent cycle detected`)
        break
      }
      seen.add(cursor)
      cursor = documentNodes[cursor].parent
    }
  }

  for (const relativePath of dagNodes) {
    const source = read(relativePath)
    let inFence = false
    for (const line of source.split('\n')) {
      const trimmed = line.trim()
      if (trimmed.startsWith('```') || trimmed.startsWith('~~~')) {
        inFence = !inFence
        continue
      }
      if (inFence) {
        continue
      }
      const isBreadcrumb = trimmed.startsWith('上级：')
      const relatedOffset = isBreadcrumb ? line.indexOf('相关文档：') : -1
      const scanText = isBreadcrumb ? (relatedOffset === -1 ? '' : line.slice(relatedOffset)) : line
      for (const destination of markdownLinks(scanText)) {
        const resolved = localLinkPath(relativePath, destination)
        if (resolved === null || resolved === false) {
          continue
        }
        const target = relativeFromRoot(resolved)
        if (dagSet.has(target) && target !== relativePath) {
          adjacency.get(relativePath).add(target)
        }
      }
    }
  }

  // 1. Recursive 3-role DAG rules:
  //    - arch -> direct children only (target.parent === from; prevents sibling cross-links and leaf skips)
  //    - design -> spec only (prevents design lateral jumps and upward body links)
  //    - spec -> spec only (allows lower-layer spec dependencies; cycles caught by Tarjan SCC below)
  for (const [from, targets] of adjacency.entries()) {
    const fromMeta = documentNodes[from]
    if (!fromMeta) {
      continue
    }
    for (const to of [...targets].sort()) {
      const toMeta = documentNodes[to]
      if (!toMeta) {
        continue
      }
      if (fromMeta.role === 'arch') {
        if (toMeta.parent !== from) {
          addError(
            `docs DAG violation: arch ${from} -> ${to} (parent: ${toMeta.parent ?? 'null'}) must only link to direct children`,
          )
        }
      } else if (fromMeta.role === 'design') {
        if (toMeta.role !== 'spec') {
          addError(
            `docs DAG violation: design ${from} -> ${toMeta.role} ${to} may only target spec documents`,
          )
        }
      } else if (fromMeta.role === 'spec') {
        if (toMeta.role !== 'spec') {
          addError(
            `docs DAG violation: spec ${from} -> ${toMeta.role} ${to} may only target lower-layer spec documents`,
          )
        }
      }
    }
  }

  // 2. Check 100% reachability from docs/system-design.md.
  const reachable = new Set()
  const queue = ['docs/system-design.md']
  while (queue.length > 0) {
    const current = queue.shift()
    if (reachable.has(current)) {
      continue
    }
    reachable.add(current)
    for (const next of adjacency.get(current) ?? []) {
      if (!reachable.has(next)) {
        queue.push(next)
      }
    }
  }
  for (const node of dagNodes) {
    if (!reachable.has(node)) {
      addError(`${node}: unreachable from docs/system-design.md in docs DAG`)
    }
  }

  // 4. Check zero cycles (Tarjan SCC > 1).
  let nextIndex = 0
  const stack = []
  const onStack = new Set()
  const indices = new Map()
  const lowlink = new Map()
  const strongConnect = (node) => {
    indices.set(node, nextIndex)
    lowlink.set(node, nextIndex)
    nextIndex += 1
    stack.push(node)
    onStack.add(node)
    for (const next of [...(adjacency.get(node) ?? [])].sort()) {
      if (!indices.has(next)) {
        strongConnect(next)
        lowlink.set(node, Math.min(lowlink.get(node), lowlink.get(next)))
      } else if (onStack.has(next)) {
        lowlink.set(node, Math.min(lowlink.get(node), indices.get(next)))
      }
    }
    if (lowlink.get(node) === indices.get(node)) {
      const component = []
      while (true) {
        const member = stack.pop()
        onStack.delete(member)
        component.push(member)
        if (member === node) {
          break
        }
      }
      if (component.length > 1) {
        addError(`docs DAG cycle detected: ${component.sort().join(' <-> ')}`)
      }
    }
  }
  for (const node of dagNodes) {
    if (!indices.has(node)) {
      strongConnect(node)
    }
  }
}

function checkReferenceDescriptions() {
  for (const relativePath of documentPaths) {
    const lines = read(relativePath).split(/\r?\n/u)
    let inFence = false
    let inRefSection = false
    for (let index = 0; index < lines.length; index++) {
      const trimmed = lines[index].trim()
      if (trimmed.startsWith('```') || trimmed.startsWith('~~~')) {
        inFence = !inFence
        continue
      }
      if (inFence) {
        continue
      }
      if (/^##\s+参考文档\s*$/u.test(trimmed)) {
        inRefSection = true
        continue
      }
      if (inRefSection && (/^##\s+/u.test(trimmed) || trimmed === '---')) {
        inRefSection = false
        continue
      }
      if (inRefSection && trimmed.startsWith('- ')) {
        if (!/^-\s+\[[^\]]+\]\([^)]+\)(?:：\S+| — \S+)/u.test(trimmed)) {
          addError(
            `${relativePath}:${index + 1}: reference entry must include a purpose description after '：'`,
          )
        }
      }
    }
  }
}

const schemaSqlPath = 'server/schema/src/main/resources/db/migration/V1__schema.sql'

/**
 * 拥有表的模块：外键只能指向本模块或其 moduleDependencies 依赖的模块拥有的表，字段说明写在模块文档中。
 */
const schemaModules = [
  { root: 'server/work', module: 'server/work', artifact: 'work', doc: 'docs/server/work.md' },
  {
    root: 'server/platform/runtime',
    module: 'server/platform/runtime',
    artifact: 'platform-runtime',
    doc: 'docs/server/platform/data-model.md',
  },
  {
    root: 'server/apps/canvas',
    module: 'server/apps/canvas/runtime',
    artifact: 'canvas-runtime',
    doc: 'docs/server/canvas/spec.md',
  },
  {
    root: 'server/apps/chat-space',
    module: 'server/apps/chat-space',
    artifact: 'chat-space',
    doc: 'docs/server/chat-space/data-model.md',
  },
]

function schemaModuleForTable(table) {
  const owner = tableOwner(table)
  return owner ? (schemaModules.find((candidate) => isWithin(owner, candidate.root)) ?? null) : null
}

function schemaModuleMayReference(from, to) {
  return from === to || moduleDependencies[from.module].includes(to.artifact)
}

function normalizeSqlType(type) {
  return type
    .replace(/\s+/gu, ' ')
    .replace(/\s*([(),])\s*/gu, '$1')
    .trim()
    .toLowerCase()
}

const sqlColumnTypeEnd =
  /\s(?:not null|null|default|primary key|references|generated|check|unique|constraint|collate)\b/u
const sqlForeignKeyClause =
  /^(?:constraint [a-z_][a-z0-9_]* )?foreign key ?\(([^)]*)\) ?references ([a-z_][a-z0-9_]*) ?(?:\(([^)]*)\))?(.*)$/u
const sqlInlineReference = /\breferences ([a-z_][a-z0-9_]*) ?(?:\(([^)]*)\))?(.*)$/u
const sqlOnDelete = /\bon delete (restrict|cascade|set null|set default|no action)\b/u

/** 拆分 `create table` / `alter table` 主体中的顶层条目，去掉行注释并保留起始行号。 */
function splitSqlItems(source, bodyStart, bodyEnd) {
  const items = []
  let text = ''
  let itemStart = bodyStart
  let depth = 0
  const flush = () => {
    const normalized = text.replace(/\s+/gu, ' ').trim().toLowerCase()
    if (normalized) {
      const leading = source.slice(itemStart).search(/[^\s,]/u)
      items.push({ text: normalized, line: lineNumberAt(source, itemStart + Math.max(leading, 0)) })
    }
    text = ''
  }
  for (let index = bodyStart; index < bodyEnd; index++) {
    if (source.startsWith('--', index)) {
      const lineEnd = source.indexOf('\n', index)
      index = (lineEnd < 0 || lineEnd > bodyEnd ? bodyEnd : lineEnd) - 1
      continue
    }
    const ch = source[index]
    if (ch === '(') {
      depth += 1
    } else if (ch === ')') {
      depth -= 1
    }
    if (ch === ',' && depth === 0) {
      flush()
      itemStart = index + 1
    } else {
      text += ch
    }
  }
  flush()
  return items
}

function sqlForeignKey(table, columns, refTable, refColumns, tail, line) {
  return {
    table,
    columns: columns.split(',').map((column) => column.trim()),
    refTable,
    refColumns: refColumns ? refColumns.split(',').map((column) => column.trim()) : [],
    onDelete: tail.match(sqlOnDelete)?.[1] ?? null,
    line,
  }
}

function unescapeSqlString(text) {
  return text.replace(/''/gu, "'")
}

let schemaModelCache = null

/** V1 基线的表、列（声明顺序）、外键与注释。 */
function schemaModel() {
  if (schemaModelCache) {
    return schemaModelCache
  }
  const source = read(schemaSqlPath)
  const tables = new Map()
  const foreignKeys = []
  for (const match of source.matchAll(/create\s+table\s+([a-z_][a-z0-9_]*)\s*\(([\s\S]*?)\n\);/giu)) {
    const table = match[1].toLowerCase()
    const columns = new Map()
    const bodyStart = match.index + match[0].indexOf('(') + 1
    for (const item of splitSqlItems(source, bodyStart, bodyStart + match[2].length + 1)) {
      const foreignKey = item.text.match(sqlForeignKeyClause)
      if (foreignKey) {
        foreignKeys.push(sqlForeignKey(table, foreignKey[1], foreignKey[2], foreignKey[3], foreignKey[4], item.line))
        continue
      }
      const head = item.text.match(/^"?([a-z_][a-z0-9_]*)"? (.*)$/u)
      if (!head || ['constraint', 'primary', 'unique', 'check', 'foreign', 'exclude'].includes(head[1])) {
        continue
      }
      const typeEnd = head[2].search(sqlColumnTypeEnd)
      columns.set(head[1], {
        type: normalizeSqlType(typeEnd < 0 ? head[2] : head[2].slice(0, typeEnd)),
        definition: head[2],
        line: item.line,
      })
      const inline = head[2].match(sqlInlineReference)
      if (inline) {
        foreignKeys.push(sqlForeignKey(table, head[1], inline[1], inline[2], inline[3], item.line))
      }
    }
    tables.set(table, { columns, line: lineNumberAt(source, match.index) })
  }
  for (const match of source.matchAll(/alter\s+table\s+([a-z_][a-z0-9_]*)\s([\s\S]*?);/giu)) {
    const bodyStart = match.index + match[0].length - match[2].length - 1
    for (const item of splitSqlItems(source, bodyStart, bodyStart + match[2].length)) {
      const foreignKey = item.text.replace(/^add /u, '').match(sqlForeignKeyClause)
      if (foreignKey) {
        foreignKeys.push(
          sqlForeignKey(match[1].toLowerCase(), foreignKey[1], foreignKey[2], foreignKey[3], foreignKey[4], item.line),
        )
      }
    }
  }
  const tableComments = new Map()
  for (const match of source.matchAll(/comment\s+on\s+table\s+([a-z_][a-z0-9_]*)\s+is\s+'((?:[^']|'')*)'/giu)) {
    tableComments.set(match[1].toLowerCase(), unescapeSqlString(match[2]))
  }
  const columnComments = new Map()
  for (const match of source.matchAll(
    /comment\s+on\s+column\s+([a-z_][a-z0-9_]*)\.([a-z_][a-z0-9_]*)\s+is\s+'((?:[^']|'')*)'/giu,
  )) {
    columnComments.set(`${match[1].toLowerCase()}.${match[2].toLowerCase()}`, unescapeSqlString(match[3]))
  }
  schemaModelCache = { source, tables, foreignKeys, tableComments, columnComments }
  return schemaModelCache
}

function markdownTableCells(row) {
  const cells = []
  let current = ''
  const body = row.slice(1, row.endsWith('|') ? -1 : undefined)
  for (let index = 0; index < body.length; index++) {
    if (body[index] === '\\' && body[index + 1] === '|') {
      current += '|'
      index++
    } else if (body[index] === '|') {
      cells.push(current.trim())
      current = ''
    } else {
      current += body[index]
    }
  }
  cells.push(current.trim())
  return cells
}

/** 文档中 `### \`table\`` 标题下字段表的列名、类型与说明。 */
function parseDocumentedTableColumns(markdownSource) {
  const tables = new Map()
  let currentTable = null
  let seenHeaderSep = false
  let tableFinished = false
  outsideFencedCode(markdownSource)
    .split(/\r?\n/u)
    .forEach((line, index) => {
      const trimmed = line.trim()
      const headingMatch = trimmed.match(/^#{3,4}\s+`([a-z_][a-z0-9_]*)`\s*$/u)
      if (headingMatch) {
        currentTable = headingMatch[1].toLowerCase()
        if (!tables.has(currentTable)) {
          tables.set(currentTable, [])
        }
        seenHeaderSep = false
        tableFinished = false
        return
      }
      if (/^#{1,6}\s+/u.test(trimmed)) {
        currentTable = null
        seenHeaderSep = false
        tableFinished = false
        return
      }
      if (!currentTable || tableFinished) {
        return
      }
      if (/^\|\s*---/u.test(trimmed)) {
        seenHeaderSep = true
        return
      }
      if (!seenHeaderSep) {
        return
      }
      if (!trimmed.startsWith('|')) {
        if (tables.get(currentTable).length > 0) {
          tableFinished = true
        }
        return
      }
      const cells = markdownTableCells(trimmed)
      const name = cells[0]?.match(/^`([a-z_][a-z0-9_]*)`$/u)
      if (name) {
        tables.get(currentTable).push({
          name: name[1].toLowerCase(),
          type: cells[1] ?? '',
          description: cells[3] ?? '',
          line: index + 1,
        })
      }
    })
  return tables
}

/** 字段文档与 V1 基线逐列一致：列集合、类型和说明（= SQL 列注释）。 */
function checkSchemaDocumentColumns() {
  const { source, tables, columnComments } = schemaModel()
  if (!source) {
    return
  }
  const expectedByDoc = new Map(schemaModules.map((candidate) => [candidate.doc, new Map()]))
  for (const [table, { columns }] of tables.entries()) {
    const docPath = schemaModuleForTable(table)?.doc
    if (!docPath) {
      addError(`schema table has no mapped documentation file: ${table}`)
      continue
    }
    expectedByDoc.get(docPath).set(table, columns)
  }

  for (const [docPath, expectedTables] of expectedByDoc.entries()) {
    const documentedTables = parseDocumentedTableColumns(read(docPath))
    for (const [table, expectedColumns] of expectedTables.entries()) {
      if (!documentedTables.has(table)) {
        addError(`${docPath}: missing table column spec for '${table}'`)
        continue
      }
      const documentedColumns = documentedTables.get(table)
      const documentedNames = new Set(documentedColumns.map((column) => column.name))
      const missingColumns = [...expectedColumns.keys()].filter((column) => !documentedNames.has(column))
      const extraColumns = documentedColumns
        .map((column) => column.name)
        .filter((column) => !expectedColumns.has(column))
      if (missingColumns.length > 0) {
        addError(
          `${docPath}: table '${table}' missing columns from V1__schema.sql: ${missingColumns.join(', ')}`,
        )
      }
      if (extraColumns.length > 0) {
        addError(
          `${docPath}: table '${table}' lists unknown columns not in V1__schema.sql: ${extraColumns.join(', ')}`,
        )
      }
      for (const documented of documentedColumns) {
        const expected = expectedColumns.get(documented.name)
        if (!expected) {
          continue
        }
        const documentedType = normalizeSqlType(documented.type.replace(/^`|`$/gu, ''))
        if (documentedType !== expected.type) {
          addError(
            `${docPath}:${documented.line}: ${table}.${documented.name} 类型 must be the SQL type \`${expected.type}\``,
          )
        }
        const comment = columnComments.get(`${table}.${documented.name}`)
        if (comment !== undefined && documented.description !== comment) {
          addError(`${docPath}:${documented.line}: ${table}.${documented.name} 说明 must equal the SQL column comment`)
        }
      }
    }
    for (const documentedTable of documentedTables.keys()) {
      if (!expectedTables.has(documentedTable)) {
        addError(`${docPath}: documents unowned or unknown SQL table '${documentedTable}'`)
      }
    }
  }
}

const cjkText = /[\u3400-\u9fff]/u
const sqlTimestampColumn = /^timestamptz\(3\) not null default current_timestamp$/u
const sqlStatementHead =
  /;|\b(?:update\s+([a-z_][a-z0-9_]*)\s+(?:(?:as\s+)?(?!set\b)[a-z_][a-z0-9_]*\s+)?set|insert\s+into\s+([a-z_][a-z0-9_]*)|delete\s+from)\b/giu

/**
 * 生产代码中原地更新表的语句：UPDATE 的全文与 upsert 的 do update 部分，各自截止到下一条语句开头。
 * 以 `+` 拼接的相邻字面量合并为一条。
 */
function productionSqlUpdates() {
  const updates = []
  for (const relativePath of mainJavaFiles([...mainJavaRoots, 'server/work'])) {
    const source = read(relativePath)
    const statements = []
    for (const literal of javaStringLiterals(source)) {
      const previous = statements.at(-1)
      if (previous && /^\s*\+\s*$/u.test(source.slice(previous.end, literal.start))) {
        previous.text += literal.text
        previous.end = literal.end
      } else {
        statements.push({ ...literal })
      }
    }
    for (const statement of statements) {
      const heads = [...statement.text.matchAll(sqlStatementHead)]
      heads.forEach((head, index) => {
        const text = statement.text.slice(head.index, heads[index + 1]?.index ?? statement.text.length)
        const location = `${relativePath}:${statement.line + statement.text.slice(0, head.index).split('\n').length - 1}`
        if (head[1]) {
          updates.push({ table: head[1].toLowerCase(), text, location })
          return
        }
        const upsert = head[2] ? text.search(/\bdo\s+update\s+set\b/iu) : -1
        if (upsert >= 0) {
          updates.push({ table: head[2].toLowerCase(), text: text.slice(upsert), location })
        }
      })
    }
  }
  return updates
}

/**
 * 基线约定：外键沿模块依赖方向并显式声明删除规则；无外键的引用列说明理由；
 * 每张表有 created_at，原地更新的表有 updated_at 且生产 UPDATE 都维护它；表与列都有中文注释。
 */
function checkSchemaConventions() {
  const { source, tables, foreignKeys, tableComments, columnComments } = schemaModel()
  if (!source) {
    return
  }
  const foreignKeyColumns = new Set()
  for (const foreignKey of foreignKeys) {
    const label = `${foreignKey.table}(${foreignKey.columns.join(', ')}) -> ${foreignKey.refTable}`
    const location = `${schemaSqlPath}:${foreignKey.line}`
    foreignKey.columns.forEach((column) => foreignKeyColumns.add(`${foreignKey.table}.${column}`))
    const from = schemaModuleForTable(foreignKey.table)
    const to = schemaModuleForTable(foreignKey.refTable)
    if (from && to && !schemaModuleMayReference(from, to)) {
      addError(`${location}: foreign key ${label} points from ${from.root} to ${to.root} against module dependencies`)
    }
    if (!foreignKey.onDelete) {
      addError(`${location}: foreign key ${label} must declare on delete`)
    } else if (foreignKey.onDelete === 'set default') {
      addError(`${location}: foreign key ${label} must not use on delete set default`)
    }
  }
  source.split('\n').forEach((line, index, lines) => {
    if (/on\s+delete\s+no\s+action/iu.test(line.replace(/--.*$/u, ''))) {
      if (!lines.slice(Math.max(0, index - 3), index + 1).some((text) => text.includes('-- 语句末检查'))) {
        addError(`${schemaSqlPath}:${index + 1}: on delete no action needs a preceding '-- 语句末检查：' reason`)
      }
    }
  })

  const updatesByTable = new Map()
  for (const update of productionSqlUpdates()) {
    if (tables.has(update.table)) {
      updatesByTable.set(update.table, [...(updatesByTable.get(update.table) ?? []), update])
    }
  }
  for (const [table, { columns, line }] of tables.entries()) {
    const location = `${schemaSqlPath}:${line}`
    for (const timestamp of ['created_at', 'updated_at']) {
      const column = columns.get(timestamp)
      if (column && !sqlTimestampColumn.test(column.definition)) {
        addError(`${schemaSqlPath}:${column.line}: ${table}.${timestamp} must be timestamptz(3) not null default current_timestamp`)
      }
    }
    if (!columns.has('created_at')) {
      addError(`${location}: table ${table} must have created_at`)
    }
    const updates = updatesByTable.get(table) ?? []
    if (columns.has('updated_at') && updates.length === 0) {
      addError(`${location}: table ${table} is never updated in place, so it must not have updated_at`)
    }
    for (const update of updates) {
      if (!columns.has('updated_at')) {
        addError(`${update.location}: updates ${table} in place, so ${table} must have updated_at`)
      } else if (!/\bupdated_at\b/u.test(update.text)) {
        addError(`${update.location}: update of ${table} must set updated_at`)
      }
    }

    if (!cjkText.test(tableComments.get(table) ?? '')) {
      addError(`${location}: table ${table} needs a Chinese comment`)
    }
    for (const [name, column] of columns.entries()) {
      const comment = columnComments.get(`${table}.${name}`) ?? ''
      if (!cjkText.test(comment)) {
        addError(`${schemaSqlPath}:${column.line}: column ${table}.${name} needs a Chinese comment`)
      }
      const withoutForeignKey = comment.startsWith('无外键：')
      if (name.endsWith('_id') && !foreignKeyColumns.has(`${table}.${name}`) && !withoutForeignKey) {
        addError(`${schemaSqlPath}:${column.line}: reference ${table}.${name} needs a foreign key or a '无外键：' reason`)
      }
      if (withoutForeignKey && foreignKeyColumns.has(`${table}.${name}`)) {
        addError(`${schemaSqlPath}:${column.line}: ${table}.${name} has a foreign key but its comment says 无外键`)
      }
    }
  }
}

// Paid live probes are manual; exact commands live in testing-and-ci.md.
const manualTestGates = {
  KK_STUDIO_REAL_CACHE_PROBE: 'Paid Anthropic cache probe',
  KK_STUDIO_REAL_BETA_PROBE: 'Paid Anthropic beta probe',
}
for (const error of releaseGuards(repositoryRoot, manualTestGates)) addError(error)

checkFixedLayout()
checkHeadings()
checkLinks()
checkDocsDag()
checkReferenceDescriptions()
checkInlineSourcePaths()
checkModuleBoundaries()
checkWebArchitecture()
checkHarnessPackageAccess()
checkHarnessPlatformLayering()
checkTableOwnership()
checkSchemaDocumentColumns()
checkSchemaConventions()
checkManualCompactionBoundary()
checkPackageRoots()
checkPlatformLayering()
checkProductionPackageCycles()
checkEnvironmentLayering()
checkHarnessCatalogBoundary()
checkVirtualThreadWaitNotifyBoundary()
checkExecutionAdmissionBoundary()
checkPlatformCompositionBoundary()
checkUniquePackages()
checkPackageInfo()
checkNoSessionArtifacts()

if (errors.length > 0) {
  console.error(`FAIL docs (${errors.length} error${errors.length === 1 ? '' : 's'})`)
  for (const error of errors) {
    console.error(`- ${error}`)
  }
  process.exitCode = 1
} else {
  console.log(`PASS docs (${documentPaths.length} fixed documents)`)
}
