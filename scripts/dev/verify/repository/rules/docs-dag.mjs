import { documentNodes, documentPaths, guideRoots } from './docs.mjs'
import { localLinkPath, markdownLinks } from './support/markdown.mjs'
import { relativeFromRoot } from './support/repository.mjs'

export function checkDocsDag(context) {
  const pages = documentPaths.filter((page) => page !== 'docs/README.md')
  const rootOf = (page) => guideRoots.find((root) => page.startsWith(root))
  const dagNodes = pages.filter((page) => !rootOf(page))
  const adjacency = new Map(pages.map((node) => [node, new Set()]))

  const validRoles = new Set(['arch', 'design', 'spec'])
  const rootArchNodes = []
  for (const node of dagNodes) {
    const meta = documentNodes[node]
    if (!meta || !validRoles.has(meta.role)) {
      context.addError(`${node}: missing valid role declaration in documentNodes`)
      continue
    }
    if (meta.parent === null) {
      if (meta.role !== 'arch') {
        context.addError(`${node}: root document must have role 'arch'`)
      } else {
        rootArchNodes.push(node)
      }
      continue
    }
    const parentMeta = documentNodes[meta.parent]
    if (!parentMeta) {
      context.addError(`${node}: parent '${meta.parent}' is missing from documentNodes`)
    } else if (parentMeta.role !== 'arch') {
      context.addError(`${node}: parent '${meta.parent}' must have role 'arch', found '${parentMeta.role}'`)
    }
  }
  if (rootArchNodes.length !== 1 || rootArchNodes[0] !== 'docs/system-design.md') {
    context.addError(`docs ownership tree must have docs/system-design.md as sole root arch`)
  }
  for (const node of dagNodes) {
    const seen = new Set()
    let cursor = node
    while (cursor && documentNodes[cursor]?.parent) {
      if (seen.has(cursor)) {
        context.addError(`${node}: ownership parent cycle detected`)
        break
      }
      seen.add(cursor)
      cursor = documentNodes[cursor].parent
    }
  }

  for (const relativePath of pages) {
    const source = context.read(relativePath)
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
        const resolved = localLinkPath(context, relativePath, destination)
        if (resolved === null || resolved === false) {
          continue
        }
        const target = relativeFromRoot(context, resolved)
        if (adjacency.has(target) && target !== relativePath && rootOf(target) === rootOf(relativePath)) {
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
          context.addError(
            `docs DAG violation: arch ${from} -> ${to} (parent: ${toMeta.parent ?? 'null'}) must only link to direct children`,
          )
        }
      } else if (fromMeta.role === 'design') {
        if (toMeta.role !== 'spec') {
          context.addError(
            `docs DAG violation: design ${from} -> ${toMeta.role} ${to} may only target spec documents`,
          )
        }
      } else if (fromMeta.role === 'spec') {
        if (toMeta.role !== 'spec') {
          context.addError(
            `docs DAG violation: spec ${from} -> ${toMeta.role} ${to} may only target lower-layer spec documents`,
          )
        }
      }
    }
  }

  // 每个分区从自己的入口可达，不能借道其他分区或页脚。产品和运维页允许相互引用。
  const reachable = new Set(['docs/system-design.md', ...guideRoots.map((root) => `${root}README.md`)])
  for (const page of reachable) {
    for (const target of adjacency.get(page) ?? []) {
      reachable.add(target)
    }
  }
  for (const page of pages) {
    if (!reachable.has(page)) {
      const root = rootOf(page)
      context.addError(`${page}: unreachable from ${root ? `${root}README.md` : 'docs/system-design.md'}`)
    }
  }

  // Only technical documents must be acyclic (Tarjan SCC > 1).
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
        context.addError(`docs DAG cycle detected: ${component.sort().join(' <-> ')}`)
      }
    }
  }
  for (const node of dagNodes) {
    if (!indices.has(node)) {
      strongConnect(node)
    }
  }
}
