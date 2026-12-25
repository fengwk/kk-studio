import { existsSync, readdirSync } from 'node:fs'
import path from 'node:path'
import { javaImports } from './support/java.mjs'
import { relativeFromRoot, walkFiles } from './support/repository.mjs'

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
export function checkPackageRoots(context) {
  for (const [relativePath, expected] of [
    ['server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform', platformDomainRoots],
  ]) {
    const absolutePath = path.join(context.root, relativePath)
    if (!existsSync(absolutePath)) {
      context.addError(`missing package root: ${relativePath}`)
      continue
    }
    const actual = readdirSync(absolutePath, { withFileTypes: true })
      .filter((entry) => entry.isDirectory())
      .map((entry) => entry.name)
      .sort()
    if (JSON.stringify(actual) !== JSON.stringify([...expected].sort())) {
      context.addError(
        `${relativePath}: unexpected domain roots; expected [${[...expected].sort().join(', ')}], found [${actual.join(', ')}]`,
      )
    }
  }
}

export const platformRoot = 'server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform'
export const platformLayerByRoot = {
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
export function checkPlatformLayering(context) {
  for (const root of platformDomainRoots) {
    if (!(root in platformLayerByRoot)) {
      context.addError(`platformDomainRoots entry missing layer classification: ${root}`)
    }
  }
  const importPrefix = 'fun.fengwk.kkstudio.platform.'
  for (const { file, imported, line } of javaImports(context, path.join(context.root, platformRoot))) {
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
      context.addError(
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
export function checkProductionPackageCycles(context) {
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
  const javaFiles = walkFiles(path.join(context.root, 'server'))
    .filter((filePath) => filePath.endsWith('.java'))
    .map((filePath) => relativeFromRoot(context, filePath))
    .filter((relativePath) => relativePath.includes('/src/main/java/'))
    .filter((relativePath) => path.posix.basename(relativePath) !== 'package-info.java')
  for (const relativePath of javaFiles) {
    const source = context.read(relativePath)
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
    context.addError(
      `production package cycle detected (${sorted.length} packages): ${sorted.join(' <-> ')}; references: ${references.join('; ')}`,
    )
  }
}
