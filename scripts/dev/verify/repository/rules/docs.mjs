import { existsSync, statSync } from 'node:fs'
import path from 'node:path'
import { localLinkPath, markdownLinks, outsideFencedCode } from './support/markdown.mjs'
import { relativeFromRoot, walkDirectories, walkFiles } from './support/repository.mjs'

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

export const documentPaths = [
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
export const documentNodes = {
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
export const markdownSurfaces = [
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

export function checkFixedLayout(context) {
  const docsRoot = path.join(context.root, 'docs')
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
    walkFiles(docsRoot).map((absolutePath) => relativeFromRoot(context, absolutePath)),
  )
  const actualDirectories = new Set(
    [docsRoot, ...walkDirectories(docsRoot)].map((absolutePath) =>
      relativeFromRoot(context, absolutePath),
    ),
  )
  for (const relativePath of expected) {
    if (!existsSync(path.join(context.root, relativePath))) {
      context.addError(`missing fixed document: ${relativePath}`)
    }
  }
  for (const relativePath of actual) {
    if (!expected.has(relativePath)) {
      context.addError(`unexpected docs file: ${relativePath}`)
    }
  }
  for (const relativePath of actualDirectories) {
    if (!expectedDirectories.has(relativePath)) {
      context.addError(`unexpected docs directory: ${relativePath}`)
    }
  }
}

export function checkHeadings(context) {
  for (const relativePath of markdownSurfaces) {
    const absolutePath = path.join(context.root, relativePath)
    if (!existsSync(absolutePath)) {
      context.addError(`missing markdown surface: ${relativePath}`)
      continue
    }
    const headings = fenceAndHeadingCount(context.read(relativePath))
    if (headings !== 1) {
      context.addError(`${relativePath}: expected exactly one H1 outside fenced code, found ${headings}`)
    }
  }
}

export function checkLinks(context) {
  for (const relativePath of markdownSurfaces.filter((candidate) => candidate.startsWith('docs/'))) {
    const source = context.read(relativePath)
    for (const destination of markdownLinks(source)) {
      const absoluteTarget = localLinkPath(context, relativePath, destination)
      if (absoluteTarget === false) {
        context.addError(`${relativePath}: invalid relative link ${destination}`)
      } else if (absoluteTarget !== null && !existsSync(absoluteTarget)) {
        context.addError(`${relativePath}: broken relative link ${destination}`)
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
    const source = context.read(relativePath)
    for (const destination of markdownLinks(source)) {
      const absoluteTarget = localLinkPath(context, relativePath, destination)
      if (absoluteTarget === false) {
        context.addError(`${relativePath}: invalid relative link ${destination}`)
      } else if (absoluteTarget !== null && !existsSync(absoluteTarget)) {
        context.addError(`${relativePath}: broken relative link ${destination}`)
      }
    }
  }

  const indexLinks = markdownLinks(context.read('docs/README.md'))
  const resolvedIndexTargets = new Set(
    indexLinks
      .map((destination) => localLinkPath(context, 'docs/README.md', destination))
      .filter((resolved) => resolved !== null && resolved !== false)
      .map((resolved) => relativeFromRoot(context, resolved)),
  )
  for (const target of topLevelEntryTargets) {
    if (!resolvedIndexTargets.has(target)) {
      context.addError(`docs/README.md does not link to top-level entry ${target}`)
    }
  }
  for (const target of resolvedIndexTargets) {
    if (multiDocRoots.some((prefix) => target.startsWith(prefix) && !target.endsWith('/README.md'))) {
      context.addError(`docs/README.md must stay thin and not link directly to leaf ${target}`)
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
    const hasSystemLink = markdownLinks(context.read(relativePath)).some((destination) => {
      const resolved = localLinkPath(context, relativePath, destination)
      return resolved !== null && resolved !== false && relativeFromRoot(context, resolved) === 'docs/system-design.md'
    })
    if (!hasSystemLink) {
      context.addError(`${relativePath}: missing parent System link`)
    }
  }
}

export function checkInlineSourcePaths(context) {
  for (const relativePath of markdownSurfaces) {
    const source = context.read(relativePath)
    const linkedTargets = new Set(
      markdownLinks(source)
        .map((destination) => localLinkPath(context, relativePath, destination))
        .filter((target) => target !== null && target !== false)
        .map((target) => path.resolve(target)),
    )
    const reportedUnlinkedPaths = new Set()
    for (const value of inlineCodeValues(source)) {
      if (!looksLikeCheckablePath(value)) {
        continue
      }
      const absolutePath = path.join(context.root, value)
      if (!existsSync(absolutePath)) {
        context.addError(`${relativePath}: missing inline repository path ${value}`)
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
        context.addError(`${relativePath}: inline repository path must also be linked ${value}`)
        reportedUnlinkedPaths.add(value)
      }
    }
  }
}

export function checkReferenceDescriptions(context) {
  for (const relativePath of documentPaths) {
    const lines = context.read(relativePath).split(/\r?\n/u)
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
          context.addError(
            `${relativePath}:${index + 1}: reference entry must include a purpose description after '：'`,
          )
        }
      }
    }
  }
}
